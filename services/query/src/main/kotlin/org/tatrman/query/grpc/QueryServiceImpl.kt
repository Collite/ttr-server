// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.google.protobuf.kotlin.toByteString
import com.google.protobuf.InvalidProtocolBufferException
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.meta.v1.GetQueryRequest
import org.tatrman.meta.v1.OverallStatus
import org.tatrman.meta.v1.ParseStatus as MetadataParseStatus
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.LimitOffsetNode
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.Warning
import org.tatrman.query.v1.CacheStatus
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.GetStatusRequest
import org.tatrman.query.v1.GetStatusResponse
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RowWindow
import org.tatrman.query.v1.RunRequest
import org.tatrman.query.v1.RunSavedQueryRequest
import org.tatrman.query.world.Worlds
import org.tatrman.translate.v1.DetectSchemaRequest
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.schemaCodeToToken
import org.tatrman.translate.v1.SchemaDecision
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translate.v1.TranslateResponse
import org.tatrman.validate.v1.SecurityRuleApplied
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidationOptions
import org.tatrman.worker.receipt.ExecutionReceiptBuilder
import org.tatrman.worker.v1.ExecutionReceipt
import org.tatrman.worker.v1.Notice
import org.tatrman.worker.v1.ResultBatch
import io.grpc.Status
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.slf4j.LoggerFactory
import shared.otel.tracedFlow
import shared.otel.withSpan
import org.tatrman.query.cache.CacheKey
import org.tatrman.query.cache.CachedPlan
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.SavedQueryClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.fingerprint.PredictedFingerprintComputer
import org.tatrman.query.retry.RetryOutcome
import org.tatrman.query.retry.RetryPolicy
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Agent-facing entry point. Chains
 *   Translator.ParseToRelNode → Validator.Validate → Dispatcher.Dispatch
 * for `Run`, stops after Validator for `Compile`, passes through to
 * `Translator.Translate` for `Translate`.
 *
 * Cache (Section B) sits in front of Translator's parse only: the schema
 * step runs on every SQL question and names the model a kept plan must be
 * from ([QuestionModel]). Validator runs every call because security
 * depends on `user_id`. Retries (Section C)
 * apply to the unary front-of-pipeline RPCs; once a `ResultBatch` reaches
 * the caller, retries are no longer safe.
 *
 * Errors travel as a single-element error stream
 * (`is_first = is_last = true` + empty `arrow_ipc` + populated `messages`)
 * so callers handle every failure mode uniformly. This matches the shape
 * the Dispatcher and Worker also use.
 */
class QueryServiceImpl(
    rawTranslator: TranslatorClient,
    rawTranslatorDetect: TranslatorDetectClient,
    rawTranslatorTranslate: TranslatorTranslateClient,
    rawValidator: ValidatorClient,
    rawDispatcher: DispatcherClient,
    private val cache: CompiledPlanCache,
    private val retry: RetryPolicy,
    openTelemetry: OpenTelemetry = GlobalOpenTelemetry.get(),
    rawSavedQueries: SavedQueryClient? = null,
    /** BI (C-9) — `QUERY_WORLDS`: the connection each `RunRequest.world` runs on. */
    private val worlds: Worlds = Worlds.NONE,
    private val rowWritesPrincipals: Set<String> = emptySet(),
    private val scopedReadAccess: ScopedReadAccess? = null,
    private val protectedIngress: Boolean = false,
) : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
    private val tracer = openTelemetry.getTracer("query")
    private val modelChanges =
        openTelemetry
            .getMeter("query")
            .counterBuilder("query_model_changed_total")
            .setDescription("Questions whose model changed while they were translated, by outcome")
            .build()

    // Tracing decorators (Stage 4.1 T3) — every downstream RPC opens a child span
    // on the active trace, on whichever run/compile branch reaches it, so the
    // orchestration breakdown (parse/detect/translate/validate/dispatch) is visible
    // under `query.run`. Cross-pod span nesting is delivered by gRPC
    // auto-instrumentation; these decorators cover the in-process seam exercised by
    // the component test. The branchy run/compile bodies stay untouched.
    private val translator =
        TranslatorClient { req -> tracer.withSpan("query.parse") { rawTranslator.parse(req) } }
    private val translatorDetect =
        TranslatorDetectClient { req -> tracer.withSpan("query.detect_schema") { rawTranslatorDetect.detect(req) } }
    private val translatorTranslate =
        TranslatorTranslateClient { req ->
            tracer.withSpan("query.translate") { rawTranslatorTranslate.translate(req) }
        }
    private val validator =
        ValidatorClient { req -> tracer.withSpan("query.validate") { rawValidator.validate(req) } }
    private val dispatcher =
        DispatcherClient { req -> rawDispatcher.dispatch(req).tracedFlow(tracer, "query.dispatch") }
    private val savedQueries =
        rawSavedQueries?.let { raw ->
            SavedQueryClient { req -> tracer.withSpan("query.get_saved_query") { raw.getQuery(req) } }
        }

    private val activeRuns = AtomicInteger(0)

    val activeRunCount: Int
        get() = activeRuns.get()

    override fun run(request: RunRequest): Flow<ResultBatch> =
        flow {
            if (LargeRequests.refused) {
                emit(errorBatch(QUERY_UNAVAILABLE, NO_ROOM, ensureCorrelationId(request.context)))
            } else {
                LargeRequests.during { emitAll(answerTo(request.withoutMarks())) }
            }
        }

    private fun answerTo(request: RunRequest): Flow<ResultBatch> {
        if (isRowWrites(request)) {
            if (protectedIngress) return single(scopedReadRefusal(ensureCorrelationId(request.context)))
            return runRowWrites(request)
        }
        procedureCall(request)?.let { return runProcedure(request, it) }
        val context = ensureCorrelationId(request.context)
        val bearer = QueryBearer.current()

        // The body is collected inside a `query.run` span so the per-stage decorator spans nest under it
        // (Stage 4.1 T3).
        val inner =
            flow {
                activeRuns.incrementAndGet()
                val started = System.currentTimeMillis()
                val dispatched = AtomicBoolean()
                try {
                    withOneModel(context) { model ->
                        emitAll(answer(request, context, bearer, started, model, dispatched))
                    }
                        ?: emit(errorBatch(TRANSLATOR_UNAVAILABLE, MODEL_CHANGED, context))
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    log.warn("Query Run failed: {}", t.message, t)
                    emit(failed(t, dispatched, "Unhandled Query error.", context))
                } finally {
                    activeRuns.decrementAndGet()
                }
            }
        return inner.tracedFlow(tracer, "query.run")
    }

    /**
     * Runs [block], one try at a question, and once more from the start when the model changed in it. Null when it
     * changed in the second try too. No call to Translate comes after Dispatch, so a dispatched question is never
     * tried again.
     */
    private suspend fun <T : Any> withOneModel(
        context: PipelineContext,
        block: suspend (QuestionModel) -> T,
    ): T? {
        for (last in listOf(false, true)) {
            try {
                return block(QuestionModel())
            } catch (e: ModelChangedException) {
                modelChanges.add(1, Attributes.of(OUTCOME, if (last) "refused" else "asked_again"))
                log.info(
                    "The model changed while the question was translated ('{}' to '{}'); {} (correlation_id={})",
                    e.first,
                    e.next,
                    if (last) "refused" else "asking again",
                    context.correlationId,
                )
            }
        }
        return null
    }

    /** One try at [run]: all its calls to Translate must be answered from one [model]. */
    private fun answer(
        request: RunRequest,
        context: PipelineContext,
        bearer: String?,
        started: Long,
        model: QuestionModel,
        dispatched: AtomicBoolean,
    ): Flow<ResultBatch> {
        val window = request.rowWindow
        val signedReadContext by lazy { scopedReadAccess?.identity(bearer, context) }
        return flow {
            // #261 / BI (C-9) — choose the execution world before compilation or cache lookup.
            worldRefusal(request.world, context)?.let {
                emit(it)
                return@flow
            }
            windowRefusal(window)?.let { reason ->
                emit(errorBatch("invalid_row_window", reason, context))
                return@flow
            }
            val ordinaryConnection = worlds.connectionOf(request.world).orEmpty()
            var protectedContext: PipelineContext? = null

            suspend fun refuseScopedRead() {
                emit(scopedReadRefusal(context))
            }

            suspend fun validatePhysical(plan: PlanNode): ValidateResponse? {
                val scope = scopedReadAccess?.classify(plan, ordinaryConnection) ?: ScopedAccess.UNRELATED
                val trustedContext =
                    when (scope) {
                        ScopedAccess.UNRELATED ->
                            context.takeUnless {
                                protectedIngress ||
                                    ordinaryConnection ==
                                    scopedReadAccess?.connection
                            }
                        ScopedAccess.DENIED -> null
                        ScopedAccess.READ ->
                            if (request.world ==
                                scopedReadAccess?.world
                            ) {
                                signedReadContext
                            } else {
                                null
                            }
                    }
                if (trustedContext == null) {
                    refuseScopedRead()
                    return null
                }
                if (scope == ScopedAccess.READ) protectedContext = trustedContext
                return validateDbPlanCompile(plan, trustedContext, window)
            }

            // The validator's `top_n_applied` warnings, from whichever pass raised one.
            val capNotices = mutableListOf<ResponseMessage>()
            // ES-P0·S0.3 — the receipt's plan half. `security_applied` accumulates across
            // every validate pass this run makes (ER, then DB), de-duplicated: a rule both
            // passes report is one rule, and this set IS the document's Security section
            // (the one A-1 called structurally unreachable from kantheon). It is derived
            // fresh on every run — including a cache hit, because the query service re-validates
            // every call (security depends on `user_id`), so the cache never holds it.
            val securityApplied = linkedSetOf<SecurityRuleApplied>()
            // AU D-92 consumes the validator's warning, independently of the best-effort receipt.
            // Validation contexts do not otherwise flow into dispatch's context. Preserve both
            // passes' predicate notices, including cache hits, and derive them afresh for this caller.
            val securityWarnings = linkedSetOf<Warning>()
            // ttr-server#232 — the translator's WARNINGs on the plan that runs (a join it left a Cartesian
            // product), from the DB parse: on the ER path the DB re-entry, which runs on every call.
            val joinWarnings = mutableListOf<ResponseMessage>()
            var effectiveSchemaLabel = ""
            // The schema step comes first for every SQL question, also for one whose plan is kept: its answer
            // names the model, and a kept plan is used with that model only.
            val resolution = resolveSchema(request, context, model)
            if (resolution.isError) {
                val code = if (resolution.unavailable) DETECTOR_UNAVAILABLE else "detection_failed"
                emit(
                    resolution.detectionMessages.firstOrNull()?.let { first ->
                        errorBatch(code, first, context)
                    } ?: errorBatch(code, "Detection failed", context),
                )
                return@flow
            }
            val detectionMessages = resolution.detectionMessages
            val key = cacheKeyFor(request, model)
            val kept = if (request.bypassCache || key == null) null else cache.lookup(key)
            val (erPlan, dbPlan) =
                when (resolution.effectiveSchema) {
                    SchemaCode.DB -> {
                        val compiled =
                            if (kept != null) {
                                kept
                            } else {
                                val dbParsed =
                                    parseSingle(
                                        request.source,
                                        request.sourceLanguage,
                                        SchemaCode.DB,
                                        SchemaCode.DB,
                                        context,
                                        model,
                                    ).orElse {
                                        emit(
                                            errorBatch(
                                                TRANSLATOR_UNAVAILABLE,
                                                it.said("Failed to parse DB path"),
                                                context,
                                            ),
                                        )
                                        return@flow
                                    }
                                dbParsed.messagesList
                                    .firstOrNull { it.severity == Severity.ERROR }
                                    ?.let { first ->
                                        emit(translatorRefusal(first, context))
                                        return@flow
                                    }
                                compiledPlan(dbParsed)
                            }
                        // The extension has already emitted the failure or the refusal.
                        val dbValidated =
                            validatePhysical(windowed(compiled.physicalPlan, window))
                                ?: run { return@flow }
                        model.checked = dbValidated.checkedModel
                        capNotices += dbValidated.capNotices()
                        securityApplied += dbValidated.securityAppliedList
                        securityWarnings += dbValidated.predicateWarnings()
                        joinWarnings += compiled.joinWarnings
                        effectiveSchemaLabel = SCHEMA_DB
                        if (kept == null &&
                            key != null &&
                            !readsSavedQuery(request)
                        ) {
                            cache.record(key, compiled)
                        }
                        PlanNode.getDefaultInstance() to dbValidated.plan
                    }
                    else -> {
                        val erPlanFromParse =
                            parseEr(request, context, model) ?: run { return@flow }
                        val erValidated =
                            validateErPlanCompile(windowed(erPlanFromParse, window), context, window)
                                ?: run { return@flow }
                        val dbParsed =
                            translateToDbChecked(erValidated.plan, context, model) ?: run { return@flow }
                        val dbValidated =
                            validatePhysical(dbParsed.plan) ?: run { return@flow }
                        model.checked = dbValidated.checkedModel
                        capNotices += erValidated.capNotices() + dbValidated.capNotices()
                        securityApplied += erValidated.securityAppliedList
                        securityWarnings += erValidated.predicateWarnings()
                        securityApplied += dbValidated.securityAppliedList
                        securityWarnings += dbValidated.predicateWarnings()
                        joinWarnings += dbParsed.joinWarnings()
                        effectiveSchemaLabel = SCHEMA_ER
                        erValidated.plan to dbValidated.plan
                    }
                }

            if (request.hasAllowedErReads()) {
                val actual =
                    if (effectiveSchemaLabel ==
                        SCHEMA_ER
                    ) {
                        readsOf(erPlan)
                    } else {
                        null
                    }
                if (actual == null || !request.allowedErReads.objectsList.containsAll(actual.objectsList)) {
                    emit(
                        errorBatch(
                            "out-of-scope-read",
                            "validated ER reads exceed the declared scope or cannot be inspected",
                            context,
                        ),
                    )
                    return@flow
                }
            }

            // BI (C-11) — a parameter the plan reads with no value would be bound as NULL by the worker and
            // answer nothing, silently: Run refuses it. (Compile does not: it reports such a parameter in
            // `required_parameters` from the returned plan, with only this caller's values.)
            val unbound = ParameterCheck.unbound(dbPlan, context)
            if (unbound.isNotEmpty()) {
                emit(errorBatch(ParameterCheck.PARAMETER_UNBOUND, ParameterCheck.message(unbound), context))
                return@flow
            }

            val compileMs = System.currentTimeMillis() - started
            // On the first batch alone, as dispatch and the worker put theirs: a consumer reads a stream's
            // warnings across the batches it collected (query-mcp's `query` does), and a later batch repeating
            // them would say each twice to one that adds them up.
            val firstBatchAnnotations =
                mutableListOf<Warning>().apply {
                    addAll(securityWarnings)
                    add(warning("compile_duration_ms", compileMs.toString()))
                    add(
                        warning(
                            if (kept != null) "cache_hit" else "cache_miss",
                            CompiledPlanCache.sourceHash(request.source),
                        ),
                    )
                    detectionMessages.forEach { msg ->
                        add(warning(msg.code, msg.humanMessage))
                    }
                    joinWarnings.forEach { msg ->
                        add(warning(msg.code, msg.humanMessage, stage = "expand_joins", service = "translate"))
                    }
                }

            // ⚑ES-1 — the plan half, built once and carried on the first batch and on
            // the last. `dispatch_target` is dispatch's fact, learned from the first
            // batch below and folded in when the last batch is stamped.
            val planHalf =
                ExecutionReceiptBuilder.planHalf(
                    dispatchedPlan = dbPlan,
                    securityApplied = securityApplied.toList(),
                    effectiveSchema = effectiveSchemaLabel,
                    cacheHit = kept != null,
                    compileMs = compileMs,
                )

            val authorized = protectedContext
            val dispatchConnection =
                if (authorized ==
                    null
                ) {
                    ordinaryConnection
                } else {
                    checkNotNull(scopedReadAccess).connection
                }
            val expectedScope = if (authorized == null) ScopedAccess.UNRELATED else ScopedAccess.READ
            val finalScope = scopedReadAccess?.classify(dbPlan, dispatchConnection) ?: ScopedAccess.UNRELATED
            // Validation may change the plan. It cannot change which route the caller was authorized to use.
            if (finalScope != expectedScope) {
                refuseScopedRead()
                return@flow
            }
            val dispatchReq =
                DispatchRequest
                    .newBuilder()
                    .setPlan(dbPlan)
                    .setContext(ParameterCheck.withTypesOfEmptyValues(dbPlan, authorized ?: context))
                    .setOptions(request.executionOptions)
                    .setConnectionId(dispatchConnection)
                    .setCheckedModel(model.checked)
                    .build()

            // The row cap's warning is a statement about the PLAN — validate cannot see the
            // data. It reaches the caller only if the answer actually REACHED the cap, on the
            // last batch, where the row count is known: a 5-row answer under a 200-row cap is
            // complete and says nothing; a 200-row one may have had rows withheld, and says so.
            val rowCap = rootLimit(dbPlan)
            val capNotice = capNotices.firstOrNull()
            var rowsStreamed = 0L
            var firstSeen = false
            // Dispatch stamps the worker endpoint on the first batch it forwards
            // (contracts §1.3 (b)); the query service remembers it so the LAST batch — the one a
            // consumer may read alone — names the worker too.
            var dispatchTarget = ""
            dispatched.set(true)
            dispatcher.dispatch(dispatchReq).collect { batch ->
                rowsStreamed += batch.batchRowCount
                if (batch.receipt.dispatchTarget.isNotEmpty()) {
                    dispatchTarget = batch.receipt.dispatchTarget
                }
                var out = batch
                if (!firstSeen && batch.isFirst) {
                    firstSeen = true
                    out = annotate(out, firstBatchAnnotations)
                }
                if (batch.isLast && capNotice != null && rowCap != null && rowsStreamed >= rowCap) {
                    // BI (C-10) — and as a typed notice, for a client that tells its user with the numbers.
                    out =
                        out
                            .toBuilder()
                            .addMessages(capNotice)
                            .addNotices(
                                Notice
                                    .newBuilder()
                                    .setCode(TOP_N_APPLIED)
                                    .setRequested(statedLimit(window))
                                    .setApplied(rowCap),
                            ).build()
                }
                // ⚑ES-1 — one merge, on the first batch and on the last (they may be the
                // same batch). The worker's statement half is on the last one and is
                // merged INTO, never over: the halves occupy disjoint field numbers.
                if (batch.batchIndex == 0 || batch.isLast) {
                    out = withPlanHalf(out, planHalf, dispatchTarget)
                }
                emit(out)
            }
        }
    }

    /**
     * Two-pass parse: Translator(target_schema=ER) → Validator pass 1 → Translator(source=REL_NODE, target_schema=DB) → Validator pass 2.
     *
     * Returns null after emitting an error batch via the surrounding flow's `emit`.
     */
    private suspend fun kotlinx.coroutines.flow.FlowCollector<ResultBatch>.parseEr(
        request: RunRequest,
        context: PipelineContext,
        model: QuestionModel,
    ): PlanNode? {
        // Step 1: Parse to ER tree.
        val erParseResult = parseStep("translator.parse_to_rel.target_er", erParseRequest(request, context), model)
        val erParsed =
            when (erParseResult) {
                is RetryOutcome.Success -> erParseResult.value
                is RetryOutcome.Failure -> {
                    emit(
                        errorBatch(
                            TRANSLATOR_UNAVAILABLE,
                            erParseResult.cause.message ?: "translator unreachable",
                            context,
                        ),
                    )
                    return null
                }
            }
        if (erParsed.messagesList.any { it.severity == Severity.ERROR }) {
            emit(translatorRefusal(erParsed.messagesList.first { it.severity == Severity.ERROR }, erParsed.context))
            return null
        }
        return erParsed.plan
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ResultBatch>.validateErPlanCompile(
        erPlan: PlanNode,
        context: PipelineContext,
        window: RowWindow,
    ): ValidateResponse? {
        val erValidatedResult =
            ask("validator.validate.pass_1") {
                validator.validate(
                    ValidateRequest
                        .newBuilder()
                        .setPlan(erPlan)
                        .setContext(context)
                        .setOptions(validationOptions(window))
                        .build(),
                )
            }
        return when (erValidatedResult) {
            is RetryOutcome.Success -> acceptedOrRefused(erValidatedResult.value, context)
            is RetryOutcome.Failure -> {
                emit(
                    errorBatch(
                        VALIDATOR_UNAVAILABLE,
                        erValidatedResult.cause.message ?: "validator unreachable",
                        context,
                    ),
                )
                null
            }
        }
    }

    /**
     * The ER plan translated to DB, or null after emitting why not: the translator unreachable, or
     * its ERROR (`translator_rejected`). Never an empty or rejected plan handed on to validate.
     */
    private suspend fun kotlinx.coroutines.flow.FlowCollector<ResultBatch>.translateToDbChecked(
        erPlan: PlanNode,
        context: PipelineContext,
        model: QuestionModel,
    ): ParseResponse? {
        val dbParsed =
            translateToDbPlain(erPlan, context, model).orElse {
                emit(errorBatch(TRANSLATOR_UNAVAILABLE, it.said("Failed to translate to DB"), context))
                return null
            }
        dbParsed.messagesList.firstOrNull { it.severity == Severity.ERROR }?.let { first ->
            emit(translatorRefusal(first, context))
            return null
        }
        return dbParsed
    }

    /**
     * [validated] when validate returned a plan to run; else null after emitting its refusal. A
     * refused pass must never reach translation or dispatch: its empty plan would run as one, or fail
     * downstream under a code that hides why validate refused (`access_denied`, `column_denied`, …).
     */
    private suspend fun kotlinx.coroutines.flow.FlowCollector<ResultBatch>.acceptedOrRefused(
        validated: ValidateResponse,
        context: PipelineContext,
    ): ValidateResponse? {
        if (!validated.refused()) return validated
        emit(
            ResultBatch
                .newBuilder()
                .setIsFirst(true)
                .setIsLast(true)
                .setArrowIpc(ByteArray(0).toByteString())
                .setContext(context)
                .addAllMessages(validated.refusalMessages())
                .build(),
        )
        return null
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ResultBatch>.validateDbPlanCompile(
        dbPlan: PlanNode,
        context: PipelineContext,
        window: RowWindow,
    ): ValidateResponse? {
        val dbValidatedResult =
            ask("validator.validate.pass_2") {
                validator.validate(
                    ValidateRequest
                        .newBuilder()
                        .setPlan(dbPlan)
                        .setContext(context)
                        .setOptions(validationOptions(window))
                        .build(),
                )
            }
        return when (dbValidatedResult) {
            is RetryOutcome.Success -> acceptedOrRefused(dbValidatedResult.value, context)
            is RetryOutcome.Failure -> {
                emit(
                    errorBatch(
                        VALIDATOR_UNAVAILABLE,
                        dbValidatedResult.cause.message ?: "validator unreachable",
                        context,
                    ),
                )
                null
            }
        }
    }

    private suspend fun validateErPlanCompile(
        erPlan: PlanNode,
        context: PipelineContext,
        window: RowWindow,
    ): RetryOutcome<ValidateResponse> =
        ask("validator.validate.pass_1") {
            validator.validate(
                ValidateRequest
                    .newBuilder()
                    .setPlan(erPlan)
                    .setContext(context)
                    .setOptions(validationOptions(window))
                    .build(),
            )
        }

    private suspend fun validateDbPlanCompile(
        dbPlan: PlanNode,
        context: PipelineContext,
        window: RowWindow,
    ): RetryOutcome<ValidateResponse> =
        ask("validator.validate.pass_2") {
            validator.validate(
                ValidateRequest
                    .newBuilder()
                    .setPlan(dbPlan)
                    .setContext(context)
                    .setOptions(validationOptions(window))
                    .build(),
            )
        }

    /**
     * One question to Translate or Validate, with its retries. A lack of query's own memory is none of their failures: it
     * goes on as it came, to where the answer is made.
     */
    private suspend fun <T> ask(
        operation: String,
        block: suspend () -> T,
    ): RetryOutcome<T> =
        retry.execute(operation, block).also {
            if (it is RetryOutcome.Failure && it.cause.isLackOfMemory()) throw it.cause
        }

    /**
     * One call to ParseToRelNode. Every one a question makes goes through here, so that [model] sees each answer
     * before anything in it is read. That is outside [ask]: a repeated call can be answered by another model too.
     * Each one after the first answer names the model of that answer, so that Translate need not ask Metadata again.
     */
    private suspend fun parseStep(
        operation: String,
        request: ParseRequest,
        model: QuestionModel,
    ): RetryOutcome<ParseResponse> {
        val named = request.toBuilder().setModelIdentity(model.identity.orEmpty()).build()
        return ask(operation) { translator.parse(named) }.also {
            if (it is RetryOutcome.Success) model.saw(it.value.modelIdentity)
        }
    }

    private suspend fun translateToDbPlain(
        erPlan: PlanNode,
        context: PipelineContext,
        model: QuestionModel,
    ): RetryOutcome<ParseResponse> {
        val erPlanBytes = String(erPlan.toByteArray(), Charsets.ISO_8859_1)
        return parseStep(
            "translator.parse_to_rel.target_db_from_rel_node",
            ParseRequest
                .newBuilder()
                .setSource(erPlanBytes)
                .setSourceLanguage(Language.REL_NODE)
                .setTargetSchema(SchemaCode.DB)
                .setContext(context)
                .build(),
            model,
        )
    }

    override suspend fun compile(request: RunRequest): CompileResponse =
        if (LargeRequests.refused) {
            unavailable(QUERY_UNAVAILABLE, NO_ROOM, ensureCorrelationId(request.context))
        } else {
            LargeRequests.during { compiled(request) }
        }

    private suspend fun compiled(request: RunRequest): CompileResponse {
        val asked = request.withoutMarks()
        val context = ensureCorrelationId(asked.context)
        return try {
            withOneModel(context) { model -> compileOnce(asked, context, model) } ?: modelChanged(context)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException || !t.isLackOfMemory()) throw t
            log.warn("Query Compile ran out of memory", t)
            unavailable(QUERY_UNAVAILABLE, OUT_OF_MEMORY, context)
        }
    }

    private fun modelChanged(context: PipelineContext): CompileResponse =
        unavailable(TRANSLATOR_UNAVAILABLE, MODEL_CHANGED, context)

    private fun unavailable(
        code: String,
        message: String,
        context: PipelineContext,
    ): CompileResponse =
        CompileResponse
            .newBuilder()
            .setContext(context)
            .addMessages(errorMessage(code, message))
            .build()

    /**
     * The answer to a request that ended with [t]. Its own lack of memory is told as that, and as nothing having run, as long
     * as the request has not gone on to dispatch.
     */
    private fun failed(
        t: Throwable,
        dispatched: AtomicBoolean,
        otherwise: String,
        context: PipelineContext,
    ): ResultBatch =
        if (!dispatched.get() && t.isLackOfMemory()) {
            errorBatch(QUERY_UNAVAILABLE, OUT_OF_MEMORY, context)
        } else {
            errorBatch("query_failed", t.message ?: otherwise, context)
        }

    /** Null when the reads of [plan] cannot be told. A lack of memory says nothing of the plan, and is no answer here. */
    private fun readsOf(plan: PlanNode): ErReadScope? =
        try {
            ErReads.inspect(plan)
        } catch (t: Throwable) {
            if (t.isLackOfMemory()) throw t
            null
        }

    /** Also when a library gave an exception of its own for it. */
    private fun Throwable.isLackOfMemory(): Boolean {
        // Causes can form a ring: none is looked at twice.
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        return generateSequence(this) { it.cause }.takeWhile(seen::add).any { it is OutOfMemoryError }
    }

    /**
     * What an answer says of this failure: [otherwise], but a refusal for a message's size in the exception's own words,
     * which begin with the status. The same question meets it again, and the caller can tell only by them.
     */
    private fun RetryOutcome.Failure.said(otherwise: String): String {
        val status = Status.fromThrowable(cause)
        val forSize = status.code == Status.Code.RESOURCE_EXHAUSTED && OVER_LIMIT in status.description.orEmpty()
        return cause.message?.takeIf { forSize } ?: otherwise
    }

    private inline fun <T> RetryOutcome<T>.orElse(failed: (RetryOutcome.Failure) -> Nothing): T =
        when (this) {
            is RetryOutcome.Success -> value
            is RetryOutcome.Failure -> failed(this)
        }

    /** One try at [compile]: all its calls to Translate must be answered from one [model]. */
    private suspend fun compileOnce(
        request: RunRequest,
        context: PipelineContext,
        model: QuestionModel,
    ): CompileResponse {
        if (isRowWrites(request)) return compileRowWrites(request, context, model)
        procedureCall(request)?.let { return compileProcedure(request, it, context, model) }
        val window = request.rowWindow
        windowRefusal(window)?.let { reason ->
            return CompileResponse
                .newBuilder()
                .setContext(context)
                .addMessages(errorMessage("invalid_row_window", reason))
                .build()
        }
        val resolution = resolveSchema(request, context, model)
        if (resolution.isError) {
            return CompileResponse
                .newBuilder()
                .setContext(context)
                .addAllMessages(resolution.detectionMessages)
                .build()
        }
        val key = cacheKeyFor(request, model)
        val kept = if (request.bypassCache || key == null) null else cache.lookup(key)

        when (resolution.effectiveSchema) {
            SchemaCode.DB -> {
                val dbParsed =
                    if (kept != null) {
                        null
                    } else {
                        parseSingle(
                            request.source,
                            request.sourceLanguage,
                            SchemaCode.DB,
                            SchemaCode.DB,
                            context,
                            model,
                        ).orElse {
                            return unavailable(
                                TRANSLATOR_UNAVAILABLE,
                                it.said("Failed to parse DB path"),
                                context,
                            )
                        }
                    }
                if (dbParsed != null && dbParsed.messagesList.any { it.severity == Severity.ERROR }) {
                    return CompileResponse
                        .newBuilder()
                        .setContext(context)
                        .addAllMessages(dbParsed.messagesList)
                        .build()
                }
                val compiled = kept ?: compiledPlan(checkNotNull(dbParsed))

                val dbValidated =
                    validateDbPlanCompile(windowed(compiled.physicalPlan, window), context, window)
                        .orElse {
                            return unavailable(
                                VALIDATOR_UNAVAILABLE,
                                it.said("Failed to validate DB path"),
                                context,
                            )
                        }
                if (dbValidated.refused()) return dbValidated.refusalResponse(context, resolution.detectionMessages)
                if (request.hasAllowedErReads()) {
                    return CompileResponse
                        .newBuilder()
                        .setContext(context)
                        .addMessages(errorMessage("out-of-scope-read", "read scope requires ER compilation"))
                        .build()
                }
                if (kept == null && key != null && !readsSavedQuery(request)) cache.record(key, compiled)

                return CompileResponse
                    .newBuilder()
                    .setPlan(dbValidated.plan)
                    .setContext(dbValidated.context)
                    .addAllRequiredParameters(
                        ParameterCheck.required(
                            dbValidated.plan,
                            context,
                            dbParsed?.context ?: PipelineContext.getDefaultInstance(),
                        ),
                    ).setPredictedSchemaFingerprint(compiled.predictedSchemaFingerprint)
                    .addAllMessages(
                        resolution.detectionMessages + compiled.joinWarnings + dbValidated.compileMessages(),
                    ).build()
            }
            SchemaCode.ER,
            SchemaCode.SCHEMA_CODE_UNSPECIFIED,
            -> {
                val erParsed =
                    parseErFirst(request, context, model)
                        .orElse {
                            return unavailable(
                                TRANSLATOR_UNAVAILABLE,
                                it.said("Failed to parse ER path"),
                                context,
                            )
                        }

                if (erParsed.messagesList.any { it.severity == Severity.ERROR }) {
                    return CompileResponse
                        .newBuilder()
                        .setContext(context)
                        .addAllMessages(erParsed.messagesList)
                        .build()
                }

                val erValidated =
                    validateErPlanCompile(windowed(erParsed.plan, window), context, window)
                        .orElse {
                            return unavailable(
                                VALIDATOR_UNAVAILABLE,
                                it.said("Failed to validate ER plan"),
                                context,
                            )
                        }
                if (erValidated.refused()) return erValidated.refusalResponse(context, resolution.detectionMessages)
                val erReads = readsOf(erValidated.plan)
                if (request.hasAllowedErReads() &&
                    (erReads == null || !request.allowedErReads.objectsList.containsAll(erReads.objectsList))
                ) {
                    return CompileResponse
                        .newBuilder()
                        .setContext(context)
                        .addMessages(
                            errorMessage("out-of-scope-read", "validated ER reads exceed the declared scope"),
                        ).build()
                }

                val dbParsed =
                    translateToDbPlain(erValidated.plan, context, model)
                        .orElse {
                            return unavailable(
                                TRANSLATOR_UNAVAILABLE,
                                it.said("Failed to translate to DB"),
                                context,
                            )
                        }

                if (dbParsed.messagesList.any { it.severity == Severity.ERROR }) {
                    return CompileResponse
                        .newBuilder()
                        .setContext(context)
                        .addAllMessages(dbParsed.messagesList)
                        .build()
                }

                val dbValidated =
                    validateDbPlanCompile(dbParsed.plan, context, window)
                        .orElse {
                            return unavailable(
                                VALIDATOR_UNAVAILABLE,
                                it.said("Failed to validate DB plan"),
                                context,
                            )
                        }
                if (dbValidated.refused()) return dbValidated.refusalResponse(context, resolution.detectionMessages)

                return CompileResponse
                    .newBuilder()
                    .setPlan(dbValidated.plan)
                    .apply { erReads?.let { setErReads(it) } }
                    .setContext(dbValidated.context)
                    .addAllRequiredParameters(ParameterCheck.required(dbValidated.plan, context, dbParsed.context))
                    .setPredictedSchemaFingerprint(PredictedFingerprintComputer.compute(dbParsed.plan))
                    .addAllMessages(
                        resolution.detectionMessages + dbParsed.joinWarnings() + dbValidated.compileMessages(),
                    ).build()
            }
            else -> {
                return CompileResponse
                    .newBuilder()
                    .setContext(context)
                    .addAllMessages(resolution.detectionMessages)
                    .build()
            }
        }
    }

    private suspend fun parseSingle(
        source: String,
        sourceLanguage: Language,
        sourceSchema: SchemaCode,
        targetSchema: SchemaCode,
        context: PipelineContext,
        model: QuestionModel,
    ): RetryOutcome<ParseResponse> =
        parseStep(
            "translator.parse_single",
            ParseRequest
                .newBuilder()
                .setSource(source)
                .setSourceLanguage(sourceLanguage)
                .setSourceSchema(sourceSchema)
                .setTargetSchema(targetSchema)
                .setContext(context)
                .build(),
            model,
        )

    /**
     * The ER half of a compile. Its plan is not cached, neither here nor in [parseEr]: it is rebuilt on each request,
     * from the model served now. Only a DB plan is cached.
     */
    private suspend fun parseErFirst(
        request: RunRequest,
        context: PipelineContext,
        model: QuestionModel,
    ): RetryOutcome<ParseResponse> =
        parseStep("translator.parse_to_rel.target_er", erParseRequest(request, context), model)

    /**
     * The first call of the two-pass parse: the ER half (target ER). LQ (contract L-8) — with
     * `expand_logical_bodies`, an entity stacked on a logical query is expanded in place under a stamped
     * boundary, so Validator pass 1 secures the entities its body reads as well as the stacked entity
     * itself; the DB re-entry then closes the boundary (same physical plan as without the option).
     */
    private fun erParseRequest(
        request: RunRequest,
        context: PipelineContext,
    ): ParseRequest =
        ParseRequest
            .newBuilder()
            .setSource(request.source)
            .setSourceLanguage(request.sourceLanguage)
            .setTargetSchema(SchemaCode.ER)
            .setExpandLogicalBodies(true)
            .setContext(context)
            .build()

    override suspend fun translate(request: TranslateRequest): TranslateResponse =
        translatorTranslate.translate(request)

    /**
     * LQ (contract L-31) — run a saved query by name, from the plan the metadata service stored when it parsed it: no
     * re-parse, and a query it reads is already inlined there. The stored plan joins [run] as a `REL_NODE` source in
     * its own lane — a logical query's plan reads entities and takes the ER half (EXPAND_LOGICAL_BODIES, Validate pass
     * 1, MAP_TO_PHYSICAL, Validate pass 2), a db query's takes the DB half — so the caller's roles, row policies and
     * row window apply exactly as for any Run, and `context.parameters` bind declared parameters by name (an unbound
     * one is Run's `parameter_unbound`). Entitlement is Validate's alone in v1; a package or area check is to be
     * decided before the first caller. A query that is unknown, still parsing, or failed is refused here, with the
     * codes TransDSL's `query_ref` uses, renamed `saved_query_*`.
     */
    override fun runSavedQuery(request: RunSavedQueryRequest): Flow<ResultBatch> =
        flow {
            val context = ensureCorrelationId(request.context)
            worldRefusal(request.world, context)?.let {
                emit(it)
                return@flow
            }
            when (val resolved = resolveSavedQuery(request.qualifiedName)) {
                is SavedQueryResolution.Refused -> emit(errorBatch(resolved.code, resolved.message, context))
                is SavedQueryResolution.Stored ->
                    emitAll(
                        run(
                            RunRequest
                                .newBuilder()
                                .setSource(String(resolved.plan.toByteArray(), Charsets.ISO_8859_1))
                                .setSourceLanguage(Language.REL_NODE)
                                .setSourceSchema(if (readsEntities(resolved.plan)) SchemaCode.ER else SchemaCode.DB)
                                .setContext(context)
                                .setExecutionOptions(request.executionOptions)
                                .setBypassCache(request.bypassCache)
                                .setRowWindow(request.rowWindow)
                                .setWorld(request.world)
                                .build(),
                        ),
                    )
            }
        }

    private fun worldRefusal(
        world: String,
        context: PipelineContext,
    ): ResultBatch? = worlds.refusal(world)?.let { (code, message) -> errorBatch(code, message, context) }

    private sealed interface SavedQueryResolution {
        data class Stored(
            val plan: PlanNode,
        ) : SavedQueryResolution

        data class Refused(
            val code: String,
            val message: String,
        ) : SavedQueryResolution
    }

    private suspend fun resolveSavedQuery(qname: QualifiedName): SavedQueryResolution {
        val client =
            savedQueries
                ?: return SavedQueryResolution.Refused(
                    "saved_query_unavailable",
                    "this query service reads no metadata service, so it cannot run a saved query by name",
                )
        val name = listOf(schemaCodeToToken(qname.schemaCode), qname.namespace, qname.name).filter { it.isNotEmpty() }
        val shown = name.joinToString(".")
        if (qname.name.isEmpty()) return SavedQueryResolution.Refused("saved_query_not_found", "no saved query named")
        val outcome =
            retry.execute("metadata.get_query") {
                client.getQuery(
                    GetQueryRequest
                        .newBuilder()
                        .setQualifiedName(qname)
                        .setIncludeCanonicalForm(true)
                        .build(),
                )
            }
        val response =
            when (outcome) {
                is RetryOutcome.Success -> outcome.value
                is RetryOutcome.Failure ->
                    return SavedQueryResolution.Refused(
                        "saved_query_unavailable",
                        "could not reach the metadata service to read saved query '$shown': ${outcome.cause.message}",
                    )
            }
        val codes = response.messagesList.map { it.code }
        return when {
            "metadata_not_ready" in codes ->
                SavedQueryResolution.Refused(
                    "saved_query_pending",
                    "the metadata service has no model yet; retry shortly",
                )
            "object_not_found" in codes ->
                SavedQueryResolution.Refused("saved_query_not_found", "'$shown' is not a known saved query")
            response.parseStatus == MetadataParseStatus.PARSE_STATUS_PARSED && response.hasCanonicalForm() ->
                SavedQueryResolution.Stored(response.canonicalForm)
            response.parseStatus == MetadataParseStatus.PARSE_STATUS_PENDING ->
                SavedQueryResolution.Refused(
                    "saved_query_pending",
                    "saved query '$shown' is still being parsed; retry shortly",
                )
            response.parseStatus == MetadataParseStatus.PARSE_STATUS_FAILED ->
                SavedQueryResolution.Refused(
                    "saved_query_parse_failed",
                    "saved query '$shown' failed to parse: ${response.parseErrorMessage}",
                )
            else ->
                SavedQueryResolution.Refused("saved_query_parse_failed", "saved query '$shown' has no stored plan")
        }
    }

    override suspend fun getStatus(request: GetStatusRequest): GetStatusResponse {
        val stats = cache.stats()
        return GetStatusResponse
            .newBuilder()
            .setReady(true)
            .setActiveRuns(activeRuns.get())
            .setCompiledCache(
                CacheStatus
                    .newBuilder()
                    .setEntries(stats.entries)
                    .setMaxEntries(stats.maxEntries)
                    .setHits(stats.hits)
                    .setMisses(stats.misses)
                    .setInvalidations(stats.invalidations)
                    .setEvictions(stats.evictions)
                    .setCurrentModelVersion(stats.currentModelVersion),
            ).setOverallStatus(OverallStatus.OK)
            .build()
    }

    private fun cacheKeyFor(
        request: RunRequest,
        model: QuestionModel,
    ): CacheKey? {
        val identity = model.identity
        if (request.sourceLanguage != Language.SQL || identity.isNullOrEmpty()) return null
        return CacheKey(
            modelVersion = identity,
            sourceHash = CompiledPlanCache.sourceHash(request.source),
            sourceLanguage = request.sourceLanguage,
            paramSignature = CompiledPlanCache.paramSignature(request.context.parametersList),
            sourceSchema = request.sourceSchema,
        )
    }

    private fun compiledPlan(parsed: ParseResponse): CachedPlan =
        CachedPlan(
            physicalPlan = parsed.plan,
            predictedSchemaFingerprint = PredictedFingerprintComputer.compute(parsed.plan),
            cachedAt = Instant.now(),
            joinWarnings = parsed.joinWarnings(),
        )

    /**
     * The caller's row window on the plan, as the ROOT LimitOffset the validator's TopN rule reads
     * and caps. Applied ONCE, to the first plan validated — the ER plan on the two-pass path (the
     * translator carries the node into the DB plan), the DB plan on the one-pass path. Wrapping the
     * DB plan again on the two-pass path would apply the offset twice. An unset window leaves the
     * plan exactly as it was.
     *
     * The window is deliberately NOT part of the compiled-plan cache key: the cache holds the
     * translator's output, before validation, and the window goes on top of it per request — so
     * every page of one query shares one compiled plan.
     */
    private fun windowed(
        plan: PlanNode,
        window: RowWindow,
    ): PlanNode {
        if (window.limit <= 0 && window.offset <= 0) return plan
        val node = LimitOffsetNode.newBuilder().setInput(plan)
        if (window.limit > 0) node.setLimit(window.limit)
        if (window.offset > 0) node.setOffset(window.offset)
        return PlanNode.newBuilder().setLimitOffset(node).build()
    }

    /**
     * Validation options for one request. `default_top_n` carries the rows the caller ASKED for
     * (0 = unstated); the validator decides how many it gets and warns when it cuts.
     */
    private fun validationOptions(window: RowWindow): ValidationOptions.Builder =
        ValidationOptions
            .newBuilder()
            .setApplySecurity(true)
            .setEnforceTopN(true)
            .setDefaultTopN(window.limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())

    /**
     * C-10 — the rows a caller stated, for `Notice.requested`: 0 when it stated none, and 0 for the largest window
     * (`Int.MAX_VALUE`, the Flight edge's "as many as my ceiling allows"), which is no number the caller chose.
     */
    private fun statedLimit(window: RowWindow): Long = if (window.limit >= Int.MAX_VALUE) 0 else window.limit

    private fun windowRefusal(window: RowWindow): String? =
        when {
            window.limit < 0 -> "row_window.limit must be >= 0, got ${window.limit}"
            window.offset < 0 -> "row_window.offset must be >= 0, got ${window.offset}"
            // The plan node carries int64, but every reader below narrows to int32: ttr-translator's
            // `PlanNodeDecoder.pushLimitOffset` calls `.toInt()`, so an offset of 2^31 reaches Calcite
            // as a NEGATIVE one — a wrong answer, where this refusal exists to name bad input.
            window.limit > Int.MAX_VALUE -> "row_window.limit must be <= ${Int.MAX_VALUE}, got ${window.limit}"
            window.offset > Int.MAX_VALUE -> "row_window.offset must be <= ${Int.MAX_VALUE}, got ${window.offset}"
            else -> null
        }

    /**
     * `compile` returns a PLAN and no rows, so validate's `top_n_applied` — which says an ANSWER was
     * cut — is a claim this surface cannot make: the enforcer raises it for every plan it bounds, i.e.
     * every plan without a caller-stated limit, so every compile answered *"Answer limited to N rows"*
     * having returned none. `run` states it only on a last batch that actually reached the cap; compile
     * states the same fact about the future RUN instead. It matters because this surface is LLM-facing
     * through query-mcp's `CompileTool`, and a warning on every call is one a model learns to ignore.
     */
    private fun ValidateResponse.compileMessages(): List<ResponseMessage> {
        val cap = rootLimit(plan)
        return messagesList.map { message ->
            if (message.code != TOP_N_APPLIED || cap == null) {
                message
            } else {
                message
                    .toBuilder()
                    .setHumanMessage(
                        "A row cap of $cap rows will apply when this plan runs; `compile` itself returns no rows.",
                    ).build()
            }
        }
    }

    /** Validate refused the plan: an ERROR, or no plan to run. */
    private fun ValidateResponse.refused(): Boolean = !hasPlan() || messagesList.any { it.severity == Severity.ERROR }

    /**
     * Validate's refusal as a caller reads it: the ERRORs first — every MCP caller takes the first
     * one's code as the reason — then everything else. A response with no plan and no ERROR (no
     * validator sends one) still refuses, as `validator_rejected`.
     */
    private fun ValidateResponse.refusalMessages(): List<ResponseMessage> {
        val ordered = messagesList.sortedByDescending { it.severity == Severity.ERROR }
        return if (ordered.any { it.severity == Severity.ERROR }) {
            ordered
        } else {
            listOf(errorMessage("validator_rejected", "The validator returned no plan to run.")) + ordered
        }
    }

    /** `compile`'s answer to a refused validate pass: no plan, the refusal first, then [also]. */
    private fun ValidateResponse.refusalResponse(
        context: PipelineContext,
        also: List<ResponseMessage>,
    ): CompileResponse =
        CompileResponse
            .newBuilder()
            .setContext(context)
            .addAllMessages(refusalMessages() + also)
            .build()

    /** The row bound a validated plan executes under, when its root states one. */
    private fun rootLimit(plan: PlanNode): Long? =
        plan
            .takeIf { it.nodeCase == PlanNode.NodeCase.LIMIT_OFFSET && it.limitOffset.hasLimit() }
            ?.limitOffset
            ?.limit

    private fun ValidateResponse.predicateWarnings(): List<Warning> =
        context.warningsList.filter { it.code == "security_predicate_applied" }

    private fun ValidateResponse.capNotices(): List<ResponseMessage> = messagesList.filter { it.code == TOP_N_APPLIED }

    private fun ensureCorrelationId(context: PipelineContext): PipelineContext =
        if (context.correlationId.isEmpty()) {
            context
                .toBuilder()
                .setCorrelationId(
                    java.util.UUID
                        .randomUUID()
                        .toString(),
                ).build()
        } else {
            context
        }

    /**
     * Folds [planHalf] into whatever receipt [batch] already carries (⚑ES-1).
     *
     * A batch that arrives with the worker's statement half keeps every one of its fields — the
     * two halves are disjoint, so proto's own merge is the rule. A null half (the builder
     * refused, best-effort) leaves the batch exactly as it was: a receipt never fails a run.
     */
    private fun withPlanHalf(
        batch: ResultBatch,
        planHalf: ExecutionReceipt?,
        dispatchTarget: String,
    ): ResultBatch {
        val half =
            when {
                planHalf == null -> return batch
                dispatchTarget.isEmpty() -> planHalf
                else -> planHalf.toBuilder().setDispatchTarget(dispatchTarget).build()
            }
        val merged =
            ExecutionReceiptBuilder.merged(
                existing = if (batch.hasReceipt()) batch.receipt else null,
                half = half,
            ) ?: return batch
        return batch.toBuilder().setReceipt(merged).build()
    }

    private fun annotate(
        batch: ResultBatch,
        warnings: List<Warning>,
    ): ResultBatch {
        if (warnings.isEmpty()) return batch
        val ctx = batch.context.toBuilder()
        warnings.forEach { ctx.addWarnings(it) }
        return batch.toBuilder().setContext(ctx).build()
    }

    private fun warning(
        code: String,
        message: String,
        stage: String = "run",
        service: String = "query",
    ): Warning =
        Warning
            .newBuilder()
            .setCode(code)
            .setMessage(message)
            .setSourceStage(stage)
            .setSourceService(service)
            .build()

    /**
     * ttr-server#232 — the translator's WARNINGs on a successful parse: a join it could not condition from the model
     * and left a Cartesian product (`JOIN_NO_RELATION`, `JOIN_AMBIGUOUS_RELATIONS`, `JOIN_KEY_NAME_COLLISION`). Its
     * INFO `JOIN_RELATION_WITHOUT_PAIRS` is not passed on: that join WAS conditioned, from its foreign key, and on a
     * model whose relations declare no join pairs it would be said of every join of every call.
     */
    private fun ParseResponse.joinWarnings(): List<ResponseMessage> =
        messagesList.filter { it.severity == Severity.WARNING }

    private fun errorBatch(
        code: String,
        message: String,
        context: PipelineContext,
    ): ResultBatch =
        ResultBatch
            .newBuilder()
            .setIsFirst(true)
            .setIsLast(true)
            .setArrowIpc(ByteArray(0).toByteString())
            .setContext(context)
            .addMessages(errorMessage(code, message))
            .build()

    /**
     * [errorBatch] answering [from] — another service's refusal — under [code]: its sentence, and the position it
     * points at (translate's `line`/`column`, BI C-11), which the bare text would lose.
     */
    private fun errorBatch(
        code: String,
        from: ResponseMessage,
        context: PipelineContext,
    ): ResultBatch =
        ResultBatch
            .newBuilder()
            .setIsFirst(true)
            .setIsLast(true)
            .setArrowIpc(ByteArray(0).toByteString())
            .setContext(context)
            .addMessages(
                errorMessage(code, from.humanMessage)
                    .toBuilder()
                    .setLine(from.line)
                    .setColumn(from.column),
            ).build()

    private fun translatorRefusal(
        from: ResponseMessage,
        context: PipelineContext,
    ): ResultBatch =
        errorBatch(
            if (from.code == "parameter_unknown") ParameterCheck.PARAMETER_UNBOUND else "translator_rejected",
            from,
            context,
        )

    private fun errorMessage(
        code: String,
        message: String,
    ): ResponseMessage =
        ResponseMessage
            .newBuilder()
            .setSeverity(Severity.ERROR)
            .setCode(code)
            .setHumanMessage(message)
            .build()

    /** Suppress an unused-import lint for the language enum. */
    @Suppress("unused")
    private fun touchLanguageEnum() = Language.SQL

    /** Suppress an unused-import lint for [PlanNode]. */
    @Suppress("unused")
    private fun touchPlan() = PlanNode.getDefaultInstance()

    /** Convenience flowOf to keep imports tidy. */
    @Suppress("unused")
    private fun <T> single(value: T): Flow<T> = flowOf(value)

    private fun scopedReadRefusal(context: PipelineContext): ResultBatch =
        errorBatch("access_denied", "The protected relation is unavailable to this request", context)

    /** Ordered writes bypass the read cache and read-result limits. */
    private fun isRowWrites(request: RunRequest): Boolean =
        request.sourceLanguage == Language.REL_NODE &&
            try {
                PlanNode.parseFrom(request.source.toByteArray(Charsets.ISO_8859_1)).nodeCase ==
                    PlanNode.NodeCase.ROW_WRITES
            } catch (_: InvalidProtocolBufferException) {
                false // The ordinary translator path owns malformed input.
            }

    private fun runRowWrites(request: RunRequest): Flow<ResultBatch> =
        flow {
            activeRuns.incrementAndGet()
            val context = ensureCorrelationId(request.context)
            val dispatched = AtomicBoolean()
            try {
                // Only the compile is tried again; a write is dispatched once.
                val (compiled, checkedModel) =
                    withOneModel(context) { model -> compileRowWrites(request, context, model) to model.checked }
                        ?: (modelChanged(context) to "")
                if (compiled.isRefusal()) {
                    emit(compiled.refusalBatch())
                    return@flow
                }
                val missing = ParameterCheck.unbound(compiled.plan, request.context)
                if (missing.isNotEmpty()) {
                    emit(errorBatch(ParameterCheck.PARAMETER_UNBOUND, ParameterCheck.message(missing), context))
                    return@flow
                }
                // No execute retry: the worker's commit may already have happened.
                val dispatch =
                    DispatchRequest
                        .newBuilder()
                        .setPlan(compiled.plan)
                        .setContext(compiled.context)
                        .setConnectionId(worlds.connectionOf(request.world).orEmpty())
                        .setOptions(request.executionOptions)
                        .setCheckedModel(checkedModel)
                        .build()
                dispatched.set(true)
                emitAll(dispatcher.dispatch(dispatch))
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                emit(failed(t, dispatched, "row write failed", context))
            } finally {
                activeRuns.decrementAndGet()
            }
        }.tracedFlow(tracer, "query.run")

    private fun CompileResponse.isRefusal(): Boolean = !hasPlan() || messagesList.any { it.severity == Severity.ERROR }

    private fun CompileResponse.refusalBatch(): ResultBatch =
        ResultBatch
            .newBuilder()
            .setIsFirst(true)
            .setIsLast(true)
            .setContext(context)
            .addAllMessages(messagesList)
            .build()

    /** The stored procedure [request] calls, or null. A call under another node is the translator's to refuse. */
    private fun procedureCall(request: RunRequest): PlanNode? {
        if (request.sourceLanguage != Language.REL_NODE) return null
        val plan =
            try {
                PlanNode.parseFrom(request.source.toByteArray(Charsets.ISO_8859_1))
            } catch (_: InvalidProtocolBufferException) {
                return null // The ordinary translator path owns malformed input.
            }
        return plan.takeIf { it.hasProcedureCall() }
    }

    /**
     * Compiled, with its retries, then dispatched once. A message in the answer says that nothing of the call stayed;
     * what is not known is a gRPC status. So a dispatch that fails is not caught here: it leaves as its status.
     */
    private fun runProcedure(
        request: RunRequest,
        call: PlanNode,
    ): Flow<ResultBatch> =
        flow {
            activeRuns.incrementAndGet()
            val context = ensureCorrelationId(request.context)
            var dispatched = false
            try {
                val compiled =
                    withOneModel(context) { model -> compileProcedure(request, call, context, model) }
                        ?: modelChanged(context)
                if (compiled.isRefusal()) {
                    emit(compiled.refusalBatch())
                    return@flow
                }
                val dispatch =
                    DispatchRequest
                        .newBuilder()
                        .setPlan(compiled.plan)
                        .setContext(compiled.context)
                        .setConnectionId(worlds.connectionOf(request.world).orEmpty())
                        .setOptions(request.executionOptions)
                        .build()
                dispatched = true
                emitAll(dispatcher.dispatch(dispatch))
            } catch (t: Throwable) {
                // A message says that nothing of the call stayed; once it has gone on, only a status is true.
                if (t is kotlinx.coroutines.CancellationException || dispatched || !t.isLackOfMemory()) throw t
                log.warn("Query ran out of memory before a procedure call was dispatched", t)
                emit(errorBatch(QUERY_UNAVAILABLE, OUT_OF_MEMORY, context))
            } finally {
                activeRuns.decrementAndGet()
            }
        }.tracedFlow(tracer, "query.run")

    /**
     * [call] as translate and validate leave it, which must be as it came. Everything refused here is a message with a
     * code; only the policy's denial is a status, `PERMISSION_DENIED`, passed on as validate gave it.
     */
    private suspend fun compileProcedure(
        request: RunRequest,
        call: PlanNode,
        context: PipelineContext,
        model: QuestionModel,
    ): CompileResponse {
        val response = CompileResponse.newBuilder().setContext(context)

        fun refuse(
            code: String,
            detail: String,
        ): CompileResponse = response.clearPlan().addMessages(errorMessage(code, detail)).build()

        fun changedBy(step: String) =
            refuse(PROCEDURE_PLAN_CHANGED, "$step gave back another plan than the procedure call it was sent")

        worlds.refusal(request.world)?.let { return refuse(it.first, it.second) }
        val scoped = scopedReadAccess?.connection
        if (protectedIngress ||
            (scoped != null && scoped in listOf(call.procedureCall.connection, worlds.connectionOf(request.world)))
        ) {
            return refuse("access_denied", "A procedure cannot be called on a protected connection")
        }
        val misfit =
            when {
                request.hasRowWindow() -> "a row window"
                request.hasAllowedErReads() -> "a read scope"
                context.parametersCount > 0 -> "query parameters"
                else -> null
            }
        if (misfit != null) {
            return refuse(
                PROCEDURE_REQUEST_INVALID,
                "A procedure call carries its own arguments and cannot go with $misfit",
            )
        }
        if (context.userId.isBlank()) return refuse("identity", "procedure_call requires user_id")

        val parsed =
            parseSingle(request.source, Language.REL_NODE, SchemaCode.DB, SchemaCode.DB, context, model)
                .orElse { return refuse(TRANSLATOR_UNAVAILABLE, it.said("procedure_call translation unavailable")) }
        response.addAllMessages(parsed.messagesList)
        if (parsed.messagesList.any { it.severity == Severity.ERROR }) return response.build()
        if (parsed.plan != call) return changedBy("translate")

        // The grant is read from what validate records, so the caller's own record must not reach it: a validate that
        // does not know the node gives the plan and the context back as they came.
        val asked = context.toBuilder().clearUsedObjects().build()

        val validated =
            when (
                val result =
                    ask("validator.procedure_call") {
                        validator.validate(
                            ValidateRequest
                                .newBuilder()
                                .setPlan(call)
                                .setContext(asked)
                                .setOptions(ValidationOptions.newBuilder().setApplySecurity(true).setEnforceTopN(false))
                                .build(),
                        )
                    }
            ) {
                is RetryOutcome.Success -> result.value
                is RetryOutcome.Failure -> {
                    val status = Status.fromThrowable(result.cause)
                    if (status.code == Status.Code.PERMISSION_DENIED) throw status.asException()
                    return refuse(VALIDATOR_UNAVAILABLE, result.said("procedure_call validation unavailable"))
                }
            }
        response.addAllMessages(validated.messagesList)
        if (validated.messagesList.any { it.severity == Severity.ERROR }) return response.build()
        if (validated.plan != call) return changedBy("validate")
        val granted = "${call.procedureCall.connection}/${call.procedureCall.procedure}"
        if (validated.context.usedObjectsList.none { it.kind == "procedure" && it.qualifiedName == granted }) {
            return refuse(
                PROCEDURE_NOT_DECIDED,
                "validate gave no decision on the procedure call; it may be too old for it",
            )
        }
        return response.setPlan(call).setContext(validated.context).build()
    }

    private suspend fun compileRowWrites(
        request: RunRequest,
        context: PipelineContext,
        model: QuestionModel,
    ): CompileResponse {
        val response = CompileResponse.newBuilder().setContext(context)

        fun refuse(
            code: String,
            detail: String,
        ): CompileResponse = response.addMessages(errorMessage(code, detail)).build()
        worlds.refusal(request.world)?.let { return refuse(it.first, it.second) }
        val connectionId = worlds.connectionOf(request.world).orEmpty()
        if (request.hasAllowedErReads()) return refuse("out-of-scope-read", "row_writes")
        if (context.userId.isBlank()) return refuse("identity", "row_writes requires user_id")
        if (context.userId !in
            rowWritesPrincipals
        ) {
            return refuse("row_writes_principal", "row_writes principal is not allowed")
        }
        var planSource = request.source
        var workingContext = context
        for (schema in listOf(SchemaCode.ER, SchemaCode.DB)) {
            val parsed =
                parseSingle(planSource, Language.REL_NODE, request.sourceSchema, schema, workingContext, model)
                    .orElse { return refuse(TRANSLATOR_UNAVAILABLE, it.said("row_writes translation unavailable")) }
            response.addAllMessages(parsed.messagesList)
            if (parsed.messagesList.any { it.severity == Severity.ERROR }) return response.build()
            if ((scopedReadAccess?.classify(parsed.plan, connectionId) ?: ScopedAccess.UNRELATED) !=
                ScopedAccess.UNRELATED
            ) {
                return refuse("access_denied", "The protected relation cannot participate in ordered writes")
            }
            workingContext = parsed.context
            val validated =
                when (
                    val result =
                        ask("validator.row_writes") {
                            validator.validate(
                                ValidateRequest
                                    .newBuilder()
                                    .setPlan(parsed.plan)
                                    .setContext(workingContext)
                                    .setOptions(
                                        ValidationOptions.newBuilder().setApplySecurity(true).setEnforceTopN(false),
                                    ).build(),
                            )
                        }
                ) {
                    is RetryOutcome.Success -> result.value
                    is RetryOutcome.Failure -> return refuse(
                        VALIDATOR_UNAVAILABLE,
                        result.said("row_writes validation unavailable"),
                    )
                }
            response.addAllMessages(validated.messagesList)
            if (!validated.hasPlan() ||
                validated.messagesList.any { it.severity == Severity.ERROR }
            ) {
                return response.build()
            }
            check(validated.plan.nodeCase == PlanNode.NodeCase.ROW_WRITES) { "validator changed row_writes root" }
            if ((scopedReadAccess?.classify(validated.plan, connectionId) ?: ScopedAccess.UNRELATED) !=
                ScopedAccess.UNRELATED
            ) {
                return refuse("access_denied", "The protected relation cannot participate in ordered writes")
            }
            workingContext = validated.context
            model.checked = validated.checkedModel
            planSource = validated.plan.toByteArray().toString(Charsets.ISO_8859_1)
            response.setContext(workingContext)
            if (schema == SchemaCode.DB) {
                response
                    .setPlan(validated.plan)
                    .setPredictedSchemaFingerprint(PredictedFingerprintComputer.compute(validated.plan))
                    .addAllRequiredParameters(ParameterCheck.required(validated.plan, context, parsed.context))
            }
        }
        return response.build()
    }

    /**
     * The schema step, for SQL. Its answer is the first to name the model, so it is asked for before the plan cache.
     * The other languages have none: the caller's statement stands, and their plans are not kept.
     */
    private suspend fun resolveSchema(
        request: RunRequest,
        ctx: PipelineContext,
        model: QuestionModel,
    ): SchemaResolution {
        if (request.sourceLanguage != Language.SQL) {
            val fallback = request.sourceSchema
            return SchemaResolution(fallback, emptyList(), isError = false)
        }
        val detectResp =
            ask("translator.detect_schema") {
                translatorDetect.detect(
                    DetectSchemaRequest
                        .newBuilder()
                        .setSource(request.source)
                        .setSourceLanguage(request.sourceLanguage)
                        .setStatedSchema(request.sourceSchema)
                        .setContext(ctx)
                        .build(),
                )
            }
        return when (detectResp) {
            is RetryOutcome.Success -> {
                val resp = detectResp.value
                model.saw(resp.modelIdentity)
                val isError =
                    resp.decision == SchemaDecision.AMBIGUOUS ||
                        resp.decision == SchemaDecision.UNKNOWN ||
                        resp.decision == SchemaDecision.MIXED
                SchemaResolution(resp.effectiveSchema, resp.messagesList, isError)
            }
            is RetryOutcome.Failure ->
                SchemaResolution(
                    SchemaCode.SCHEMA_CODE_UNSPECIFIED,
                    listOf(
                        errorMessage(
                            DETECTOR_UNAVAILABLE,
                            detectResp.cause.message ?: "translator unreachable",
                        ),
                    ),
                    isError = true,
                    unavailable = true,
                )
        }
    }

    private data class SchemaResolution(
        val effectiveSchema: SchemaCode,
        val detectionMessages: List<ResponseMessage>,
        val isError: Boolean,
        /** The step gave no verdict: Translate did not answer. */
        val unavailable: Boolean = false,
    )

    companion object {
        /** Codes that end in `_unavailable` tell a caller to ask again. */
        private const val TRANSLATOR_UNAVAILABLE = "translator_unavailable"
        private const val DETECTOR_UNAVAILABLE = "detector_unavailable"
        private const val VALIDATOR_UNAVAILABLE = "validator_unavailable"
        private const val QUERY_UNAVAILABLE = "query_unavailable"
        private const val OUT_OF_MEMORY = "the query service ran out of memory"
        private const val NO_ROOM =
            "the query service is busy with other large requests and has no room for this one now; nothing has run"

        /** The gRPC library's words, on either side of a call, for a message over the limit. */
        private const val OVER_LIMIT = "gRPC message exceeds maximum size"

        /** Translate or validate gave back another plan than the procedure call query sent. */
        private const val PROCEDURE_PLAN_CHANGED = "procedure_plan_changed"

        /** Validate answered without a word that it granted the call, as one does that does not know the node. */
        private const val PROCEDURE_NOT_DECIDED = "procedure_not_decided"

        /** The request carries what a procedure call cannot go with. */
        private const val PROCEDURE_REQUEST_INVALID = "procedure_request_invalid"

        /** The sentence that tells this from a Translate that did not answer. */
        private const val MODEL_CHANGED = "The model changed while the question was translated; ask again."
        private val OUTCOME = AttributeKey.stringKey("outcome")

        /**
         * LQ (L-28) — whether [request] is SQL that reads a saved query by name (`obj.<namespace>.<name>`). Translate
         * inlines that query's stored plan as it parses; such a text is recompiled on every run, like an expanded
         * logical body. A match inside a string literal or a comment only costs a cache entry.
         */
        internal fun readsSavedQuery(request: RunRequest): Boolean =
            request.sourceLanguage == Language.SQL && SAVED_QUERY_REFERENCE.containsMatchIn(request.source)

        private val SAVED_QUERY_REFERENCE = Regex("""(?i)(?<![\w$])["`\[]?obj["`\]]?\s*\.""")

        /** LQ (L-31) — whether [m] holds, anywhere, an entity scan: a logical query's stored plan does, a db query's not. */
        internal fun readsEntities(m: com.google.protobuf.Message): Boolean =
            (m is org.tatrman.plan.v1.ScanNode && m.getObject().schemaCode == SchemaCode.ER) ||
                m.allFields.any { (field, value) ->
                    when {
                        field.isRepeated ->
                            (value as List<*>).any { it is com.google.protobuf.Message && readsEntities(it) }
                        value is com.google.protobuf.Message -> readsEntities(value)
                        else -> false
                    }
                }

        private val log = LoggerFactory.getLogger(QueryServiceImpl::class.java)

        /** validate's `RuleEnforcer.TOP_N_APPLIED` — spelled here because query does not depend on validate. */
        private const val TOP_N_APPLIED = "top_n_applied"

        /** `ExecutionReceipt.effective_schema` values (contracts §1.1) — "ER" | "DB". */
        private const val SCHEMA_ER = "ER"
        private const val SCHEMA_DB = "DB"
    }
}
