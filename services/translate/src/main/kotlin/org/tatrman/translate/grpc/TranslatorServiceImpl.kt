// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import com.google.protobuf.kotlin.toByteString
import org.tatrman.meta.v1.GetQueryRequest
import org.tatrman.meta.v1.GetQueryResponse
import org.tatrman.meta.v1.ParseStatus as MetadataParseStatus
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.schemaCodeToToken
import org.tatrman.translate.v1.DetectSchemaRequest
import org.tatrman.translate.v1.DetectSchemaResponse
import org.tatrman.translate.v1.ExplainRequest
import org.tatrman.translate.v1.ExplainResponse
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SchemaDecision
import org.tatrman.translate.v1.StageArtifact
import org.tatrman.translate.v1.SuggestionGroup
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translate.v1.TranslateResponse
import org.tatrman.translate.v1.TranslateServiceGrpcKt
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.slf4j.LoggerFactory
import org.tatrman.translate.model.ModelHandleProvider
import org.tatrman.translate.model.ServedModel
import org.tatrman.translate.model.dotted
import org.tatrman.translate.snapshot.withModelNames
import org.tatrman.translate.snapshot.withPlanNamespaces
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.SavedQueryBody
import org.tatrman.translator.codec.transdsl.TransDslCodec
import org.tatrman.translator.joiner.JoinerMessages
import org.tatrman.translator.joiner.JoinerPlanWalker
import org.tatrman.translator.joiner.JoinerWarning
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.TranslateResult
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import org.tatrman.plan.v1.parseSchemaCode

/**
 * gRPC surface for the translator service.
 *
 * Each RPC:
 *   1. Asks [ModelHandleProvider] for the current model, once, and works with it to its end
 *      (per-request snapshot — see provider docs). ParseToRelNode and DetectSourceSchema take its
 *      identity with it and put it in every answer (`model_identity`), refusals included;
 *      UnparseFromRelNode answers with its name (`model_name`), and works with the one it is asked for.
 *      While a newer model is on its way, a plan with a table that it sends elsewhere is refused
 *      (`UNAVAILABLE`), in every RPC that makes a plan or writes SQL.
 *   2. Constructs a fresh [Translator] orchestrator from the library (rule #2).
 *   3. For TransDSL sources with a metadata client wired ([getQuery] non-null), pre-resolves any
 *      `query_ref` to its stored canonical [PlanNode] via the metadata service's `GetQuery`, and
 *      passes the resolution map to the parser. A `query_ref` that's missing / not yet parsed /
 *      failed → a structured error message rather than a silent empty subquery.
 *   4. Delegates to the library, mapping the sealed result types to the proto response shapes. ParseToRelNode hands the
 *      plan of a TransDSL or DataFrame DSL source to the library once more ([parseWritten]).
 *
 * Errors follow the platform pattern: gRPC status `OK` with a populated `messages = 99` field
 * carrying a structured [ResponseMessage]; gRPC status codes are reserved for transport failures.
 *
 * [getQuery] is injected so tests can supply a canned response without a real channel; in
 * production it's a thin wrapper over `MetadataServiceCoroutineStub.getQuery(...)`. `null` (the
 * fixture / no-metadata path) disables `query_ref` resolution. ParseToRelNode refuses a source with
 * a `query_ref` either way: no step after the codec takes the subquery that stands for it.
 *
 * [refuseUnconditionedBareJoins] (ttr-server#232; `translate.refuse-unconditioned-bare-joins`, default on) is the
 * translator's option of that name on every SQL parse here, Explain included: a bare `JOIN` that stays a Cartesian
 * product fails `join_unconditioned`. Off, such a join runs with its `JOIN_*` warning, as before.
 */
class TranslatorServiceImpl(
    private val modelProvider: ModelHandleProvider,
    private val getQuery: (suspend (GetQueryRequest) -> GetQueryResponse)? = null,
    private val refuseUnconditionedBareJoins: Boolean = true,
) : TranslateServiceGrpcKt.TranslateServiceCoroutineImplBase() {
    override suspend fun parseToRelNode(request: ParseRequest): ParseResponse {
        val served = modelProvider.forCall(identity = request.modelIdentity)
        val builder = ParseResponse.newBuilder().setContext(request.context).setModelIdentity(served.identity)
        val queryRefs =
            try {
                resolveQueryRefs(request.source, request.sourceLanguage)
            } catch (e: QueryRefResolutionException) {
                return builder.addMessages(errorMessage(e.code, e.message ?: "query_ref resolution failed")).build()
            }
        val (handle, bodies, result) =
            if (request.sourceLanguage in WRITTEN_AS_PLANS) {
                parseWritten(served, request, queryRefs)
            } else {
                parse(served, request, queryRefs)
            }
        val hole =
            when (result) {
                is ParseResult.Success -> hasHole(result.plan)
                is ParseResult.Failure -> isHole(result.message)
            }
        if (hole) notParsed(bodies)?.let { return builder.addMessages(it).build() }
        return when (result) {
            is ParseResult.Success -> {
                served.requireSettled(result.plan)
                builder
                    .setPlan(withModelNames(handle, result.plan))
                    .addAllMessages(joinMessages(result.warnings))
                    .build()
            }
            is ParseResult.Failure -> {
                // Phase 08 C2 / DF-V07 — enrich validation_failed messages with
                // scoped suggestions or cross-schema hints.
                val enrichedMessage =
                    if (result.code == "validation_failed") {
                        val activeSchema =
                            if (request.sourceSchema !=
                                org.tatrman.plan.v1.SchemaCode.SCHEMA_CODE_UNSPECIFIED
                            ) {
                                request.sourceSchema
                            } else {
                                request.targetSchema
                            }
                        runCatching {
                            org.tatrman.translator.suggest.SuggestingMessage.enrich(
                                result.message,
                                handle,
                                activeSchema,
                                if (activeSchema == org.tatrman.plan.v1.SchemaCode.DB) "dbo" else "entity",
                            )
                        }.getOrElse { result.message }
                    } else {
                        result.message
                    }
                builder.addMessages(errorMessage(result.code, enrichedMessage)).build()
            }
        }
    }

    /** One pass of the library over a source, with the model as that pass saw it. */
    private data class Parsed(
        val handle: ModelHandle,
        val bodies: StoredBodies,
        val result: ParseResult,
    )

    private fun parse(
        served: ServedModel,
        request: ParseRequest,
        queryRefs: Map<String, PlanNode>? = null,
    ): Parsed {
        val handle = sourceHandle(served, request.source, request.sourceLanguage)
        val bodies = StoredBodies(handle)
        val result =
            Translator(bodies).parseToRelNode(
                source = request.source,
                sourceLanguage = request.sourceLanguage,
                targetSchema = request.targetSchema,
                queryRefs = queryRefs,
                sourceSchema = request.sourceSchema,
                parameters = toSqlParams(request.context),
                expandLogicalBodies = request.expandLogicalBodies,
                refuseUnconditionedBareJoins = refuseUnconditionedBareJoins,
            )
        return Parsed(handle, bodies, result)
    }

    /**
     * A question in one of [WRITTEN_AS_PLANS] goes through the steps of one in SQL. The library gives its plan back as
     * it is written, so the plan goes in once more, as a plan: then its scans name their columns, its joins get their
     * conditions and its stored queries are put in.
     *
     * On tables this is done in two steps. The first one leads no entity to its table, and the second one takes a plan
     * that reads tables alone: with anything else in it, from the question or from a stored query, it is refused.
     */
    private fun parseWritten(
        served: ServedModel,
        request: ParseRequest,
        queryRefs: Map<String, PlanNode>?,
    ): Parsed {
        val written = parse(served, request, queryRefs)
        val parsed = written.result as? ParseResult.Success ?: return written
        val plan = parsed.plan.withoutMarks()
        // No step knows a workspace. The worker that has it takes the plan as it is written.
        if (plan.readsWorkspace()) return written.copy(result = parsed.copy(plan = plan))

        fun asPlan(source: PlanNode) =
            request
                .toBuilder()
                .setSource(String(source.toByteArray(), Charsets.ISO_8859_1))
                .setSourceLanguage(Language.REL_NODE)
        if (SchemaCode.ER in listOf(request.sourceSchema, request.targetSchema)) {
            return parse(served, asPlan(plan).build())
        }
        val asNamed =
            parse(served, asPlan(plan).setTargetSchema(SchemaCode.ER).setExpandLogicalBodies(false).build())
        val named = (asNamed.result as? ParseResult.Success)?.plan
        if (named == null || hasHole(named)) return asNamed
        val others = named.readsBesideTables()
        if (others.isNotEmpty()) {
            val (entities, unread) = others.partition { it.schemaCode == SchemaCode.ER }
            val refusal =
                if (entities.isNotEmpty()) {
                    "The question reads entities, by itself or through a stored query, and its source_schema is not " +
                        "er: ${entities.map { it.dotted() }.sorted().joinToString()}. State source_schema er"
                } else {
                    "The question reads a stored query in TransDSL or in the DataFrame DSL that reads what is no " +
                        "table: ${unread.map { it.dotted() }.sorted().joinToString()}. " +
                        "Write the one that reads it in SQL"
                }
            return asNamed.copy(result = ParseResult.Failure(code = "schema_mixed", message = refusal))
        }
        return parse(served, asPlan(named).build())
    }

    override suspend fun unparseFromRelNode(request: UnparseRequest): UnparseResponse {
        val served = modelProvider.forCall(request.modelName, request.checkedModel)
        served.requireSettled(request.plan)
        val translator = Translator(withPlanNamespaces(served.handle, request.plan))
        val result =
            translator.unparseFromRelNode(
                plan = request.plan,
                targetLanguage = request.targetLanguage,
                targetDialect = request.targetDialect,
                optimize =
                    if (request.hasField(
                            UnparseRequest.getDescriptor().findFieldByNumber(4),
                        )
                    ) {
                        request.optimize
                    } else {
                        true
                    },
                parameters = request.context.parametersList,
            )
        return when (result) {
            is UnparseResult.Success -> {
                // Replace the context's parameters with the positional (one-per-`?`) sequence the
                // worker binds 1:1 — a name used twice yields two `?` but a single named binding, so
                // the distinct list would leave the later position unset. Empty (non-SQL target /
                // param-less query) → fuzzy the context unchanged.
                val context =
                    if (result.parameters.isEmpty()) {
                        request.context
                    } else {
                        request.context
                            .toBuilder()
                            .clearParameters()
                            .addAllParameters(result.parameters)
                            .build()
                    }
                UnparseResponse
                    .newBuilder()
                    .setContext(context)
                    .setOutput(result.output)
                    .setModelName(served.name)
                    .build()
            }
            is UnparseResult.Failure ->
                UnparseResponse
                    .newBuilder()
                    .setContext(request.context)
                    .setModelName(served.name)
                    .addMessages(errorMessage(result.code, result.message))
                    .build()
        }
    }

    override suspend fun translate(request: TranslateRequest): TranslateResponse {
        val served = modelProvider.forCall()
        val builder = TranslateResponse.newBuilder().setContext(request.context)
        val queryRefs =
            try {
                resolveQueryRefs(request.source, request.sourceLanguage)
            } catch (e: QueryRefResolutionException) {
                return builder.addMessages(errorMessage(e.code, e.message ?: "query_ref resolution failed")).build()
            }
        val bodies = StoredBodies(sourceHandle(served, request.source, request.sourceLanguage))
        val result =
            Translator(bodies).translate(
                source = request.source,
                sourceLanguage = request.sourceLanguage,
                targetLanguage = request.targetLanguage,
                targetSchema = request.targetSchema,
                targetDialect = request.targetDialect,
                queryRefs = queryRefs,
                sourceSchema = request.sourceSchema,
                parameters = toSqlParams(request.context),
                expandLogicalBodies = request.expandLogicalBodies,
                refuseUnconditionedBareJoins = refuseUnconditionedBareJoins,
            )
        if (result is TranslateResult.Failure && isHole(result.message)) {
            notParsed(bodies)?.let { return builder.addMessages(it).build() }
        }
        return when (result) {
            is TranslateResult.Success -> {
                served.requireSettled(result.plan)
                builder.setOutput(result.output).addAllMessages(joinMessages(result.warnings)).build()
            }
            is TranslateResult.Failure -> builder.addMessages(errorMessage(result.code, result.message)).build()
        }
    }

    /** The model of one request, noting each stored query that was read and has no body. */
    private class StoredBodies(
        private val handle: ModelHandle,
    ) : ModelHandle by handle {
        val missing = LinkedHashSet<QualifiedName>()

        override fun savedQueryBody(queryQname: QualifiedName): SavedQueryBody =
            handle.savedQueryBody(queryQname).also {
                if (it.planNode.nodeCase == PlanNode.NodeCase.NODE_NOT_SET) missing += queryQname
            }
    }

    /** Whether [plan] has an empty node where a stored query's body belongs. */
    private fun hasHole(plan: PlanNode): Boolean =
        JoinerPlanWalker.anyNode(plan) { it.nodeCase == PlanNode.NodeCase.NODE_NOT_SET }

    /** The translator's own words for an empty node it had to read. */
    private fun isHole(message: String): Boolean = PlanNode.NodeCase.NODE_NOT_SET.name in message

    /**
     * The refusal for a plan with a hole in it, by the name of the query. It is given on the first call: the plan
     * would otherwise go on to the validator and be refused later, without a name.
     */
    private fun notParsed(bodies: StoredBodies): ResponseMessage? =
        bodies.missing.takeIf { it.isNotEmpty() }?.let { missing ->
            errorMessage(
                "saved_query_not_parsed",
                "The question reads a stored query that has no plan: ${missing.joinToString { it.dotted() }}. " +
                    "Metadata has not parsed it yet, or could not parse it",
            )
        }

    private fun sourceHandle(
        served: ServedModel,
        source: String,
        language: Language,
    ): ModelHandle {
        if (language != Language.REL_NODE) return served.handle
        // Invalid wire bytes remain the pinned translator's structured decode failure.
        val plan =
            runCatching { PlanNode.parseFrom(source.toByteArray(Charsets.ISO_8859_1)) }.getOrNull()
                ?: return served.handle
        served.requireSettled(plan)
        return withPlanNamespaces(served.handle, plan)
    }

    override suspend fun explain(request: ExplainRequest): ExplainResponse {
        val (sourceLanguage, sourceText, finalKind) =
            when (request.reqCase) {
                ExplainRequest.ReqCase.PARSE ->
                    Triple(request.parse.sourceLanguage, request.parse.source, "parse")
                ExplainRequest.ReqCase.TRANSLATE ->
                    Triple(request.translate.sourceLanguage, request.translate.source, "translate")
                ExplainRequest.ReqCase.UNPARSE -> {
                    log.warn("Explain(unparse) requested — Phase 1.4 wraps as 'unparse-only' debug")
                    Triple(Language.REL_NODE, "", "unparse")
                }
                else ->
                    return ExplainResponse
                        .newBuilder()
                        .addMessages(
                            errorMessage(
                                "explain_request_empty",
                                "Explain request must set one of {parse, unparse, translate}",
                            ),
                        ).build()
            }

        val served = modelProvider.forCall()
        val translator = Translator(sourceHandle(served, sourceText, sourceLanguage))
        if (served.offered != null) {
            // Explain shows its plan as text only, so the plan is made once more to be looked at.
            val parsed =
                translator.parseToRelNode(
                    sourceText,
                    sourceLanguage,
                    refuseUnconditionedBareJoins = refuseUnconditionedBareJoins,
                )
            (parsed as? ParseResult.Success)?.let { served.requireSettled(it.plan) }
        }

        // The option the parse that runs takes, so Explain shows that parse's refusal rather than a plan it refuses.
        val r =
            translator.explain(
                source = sourceText,
                sourceLanguage = sourceLanguage,
                refuseUnconditionedBareJoins = refuseUnconditionedBareJoins,
            )
        val builder = ExplainResponse.newBuilder()
        r.stages.forEach {
            builder.addStages(StageArtifact.newBuilder().setStageCode(it.code).setCanonicalForm(it.summary))
        }
        r.finalOutput?.let { builder.setFinalOutput(it.toByteArray().toByteString()) }
        r.finalError?.let { builder.addMessages(errorMessage("explain_failed_during_$finalKind", it)) }
        return builder.build()
    }

    @Suppress("argument-list-wrapping", "max-line-length")
    override suspend fun detectSourceSchema(request: DetectSchemaRequest): DetectSchemaResponse {
        val served = modelProvider.forCall()
        val result =
            org.tatrman.translator.detect.SchemaDetector.detect(
                source = request.source,
                sourceLanguage = request.sourceLanguage,
                statedSchema = request.statedSchema,
                model = served.handle,
                // LQ (L-28): a saved-query reference (`obj.<namespace>.<name>`) names neither lane, and the parse
                // fills it in from the stored plan; counted as a table, it made every reader `schema_object_unknown`.
                savedQueryRefsNeutral = true,
            )

        val builder =
            DetectSchemaResponse
                .newBuilder()
                .setModelIdentity(served.identity)
                .setEffectiveSchema(result.effectiveSchema)
                .setDecision(mapDecision(result.decision))
                .addAllReferencedTables(result.referencedTables)

        for ((unknownName, candidates) in result.suggestions) {
            builder.addSuggestions(
                SuggestionGroup
                    .newBuilder()
                    .setUnknownName(unknownName)
                    .addAllCandidates(candidates)
                    .build(),
            )
        }

        when (result.decision) {
            org.tatrman.translator.detect.SchemaDecision.AUTODETECTED -> {
                builder.addMessages(
                    infoMessage(
                        "schema_autodetected",
                        "Autodetected ${schemaCodeToToken(result.effectiveSchema)} schema from query identifiers.",
                    ),
                )
            }
            org.tatrman.translator.detect.SchemaDecision.CORRECTED -> {
                builder.addMessages(
                    warnMessage(
                        "schema_corrected",
                        "source_schema was ${schemaCodeToToken(
                            result.statedSchema,
                        )}, but identifiers resolve to ${schemaCodeToToken(
                            result.effectiveSchema,
                        )}; using ${schemaCodeToToken(result.effectiveSchema)}.",
                    ),
                )
            }
            org.tatrman.translator.detect.SchemaDecision.AMBIGUOUS -> {
                val schemas =
                    result.perTableSchemas.values
                        .flatten()
                        .toSortedSet()
                val tables = result.referencedTables.joinToString()
                builder.addMessages(
                    errorMessage(
                        "schema_ambiguous",
                        "Could not determine schema: $tables exist in multiple schemas (${schemas.joinToString {
                            schemaCodeToToken(
                                it,
                            )
                        }}). Set source_schema explicitly.",
                    ),
                )
            }
            org.tatrman.translator.detect.SchemaDecision.UNKNOWN -> {
                val tables = result.unknownTables.joinToString()
                // BI (C-11) — no "Did you mean: ?" when there is nothing to suggest.
                val candidates = result.suggestions.flatMap { it.candidates }.distinct()
                val suggestion = if (candidates.isEmpty()) "" else " Did you mean: ${candidates.joinToString()}?"
                builder.addMessages(errorMessage("schema_object_unknown", "Unknown object(s): $tables.$suggestion"))
            }
            org.tatrman.translator.detect.SchemaDecision.MIXED -> {
                val tableSchemas =
                    result.perTableSchemas.entries.joinToString { (t, s) ->
                        "$t:${s.joinToString("/") { schemaCodeToToken(it) }}"
                    }
                builder.addMessages(
                    errorMessage(
                        "schema_mixed",
                        "Query mixes objects from multiple schemas ($tableSchemas); mixed-schema queries are not supported.",
                    ),
                )
            }
            org.tatrman.translator.detect.SchemaDecision.CONFIRMED,
            org.tatrman.translator.detect.SchemaDecision.NOT_APPLICABLE,
            -> {
                // No message
            }
        }

        return builder.build()
    }

    private fun mapDecision(decision: org.tatrman.translator.detect.SchemaDecision): SchemaDecision =
        when (decision) {
            org.tatrman.translator.detect.SchemaDecision.CONFIRMED -> SchemaDecision.CONFIRMED
            org.tatrman.translator.detect.SchemaDecision.AUTODETECTED -> SchemaDecision.AUTODETECTED
            org.tatrman.translator.detect.SchemaDecision.CORRECTED -> SchemaDecision.CORRECTED
            org.tatrman.translator.detect.SchemaDecision.AMBIGUOUS -> SchemaDecision.AMBIGUOUS
            org.tatrman.translator.detect.SchemaDecision.UNKNOWN -> SchemaDecision.UNKNOWN
            org.tatrman.translator.detect.SchemaDecision.MIXED -> SchemaDecision.MIXED
            org.tatrman.translator.detect.SchemaDecision.NOT_APPLICABLE -> SchemaDecision.NOT_APPLICABLE
        }

    /**
     * For TransDSL sources with a metadata client wired: fetch the canonical [PlanNode] for every
     * `query_ref` in [source] and return them as a map for the TransDSL parser. `null` for non-
     * TransDSL sources, when no metadata client is configured, or when the TransDSL has no
     * `query_ref`s. Throws [QueryRefResolutionException] if a referenced query can't be resolved.
     */
    private suspend fun resolveQueryRefs(
        source: String,
        sourceLanguage: Language,
    ): Map<String, PlanNode>? {
        val getQuery = this.getQuery ?: return null
        if (sourceLanguage != Language.TRANSFORMATION_DSL) return null
        val refs =
            try {
                TransDslCodec.queryRefsInJson(source)
            } catch (_: Exception) {
                // Malformed TransDSL JSON — let the parser produce the structured parse error.
                return null
            }
        if (refs.isEmpty()) return null
        val resolved = LinkedHashMap<String, PlanNode>(refs.size)
        for (ref in refs) resolved[ref] = resolveOne(ref, getQuery)
        return resolved
    }

    private suspend fun resolveOne(
        ref: String,
        getQuery: suspend (GetQueryRequest) -> GetQueryResponse,
    ): PlanNode {
        val qname = parseQueryRefQname(ref)
        // LQ (ruling LQ-6) — a logical query is read only through the entity stacked on it: its stored plan is at the
        // ER level, and nothing on the TransDSL path maps it to tables, so it would fail late (an unparse of a
        // pre-physical plan, or a mixed-layer refusal). Say so up front.
        if (qname.schemaCode == org.tatrman.plan.v1.SchemaCode.ER) {
            throw QueryRefResolutionException(
                "query_ref_logical_query",
                "query_ref '$ref' names a logical query (a saved query over entities); query the entity stacked on " +
                    "it instead",
            )
        }
        val resp =
            try {
                getQuery(
                    GetQueryRequest
                        .newBuilder()
                        .setQualifiedName(qname)
                        .setIncludeCanonicalForm(true)
                        .build(),
                )
            } catch (e: Exception) {
                throw QueryRefResolutionException(
                    "metadata_unavailable",
                    "Could not reach the metadata service to resolve query_ref '$ref': ${e.message}",
                )
            }
        val codes = resp.messagesList.map { it.code }
        if ("metadata_not_ready" in codes) {
            throw QueryRefResolutionException(
                "metadata_not_ready",
                "Metadata service has no model yet; cannot resolve query_ref '$ref'",
            )
        }
        if ("object_not_found" in codes) {
            throw QueryRefResolutionException("query_ref_not_found", "query_ref '$ref' is not a known stored query")
        }
        return when (resp.parseStatus) {
            MetadataParseStatus.PARSE_STATUS_PARSED ->
                if (resp.hasCanonicalForm()) {
                    resp.canonicalForm
                } else {
                    throw QueryRefResolutionException(
                        "query_ref_no_canonical_form",
                        "query_ref '$ref' is parsed but the metadata service returned no canonical form",
                    )
                }
            MetadataParseStatus.PARSE_STATUS_PENDING ->
                throw QueryRefResolutionException(
                    "query_ref_pending",
                    "query_ref '$ref' is still being parsed; retry shortly",
                )
            MetadataParseStatus.PARSE_STATUS_FAILED ->
                throw QueryRefResolutionException(
                    "query_ref_parse_failed",
                    "query_ref '$ref' failed to parse: ${resp.parseErrorMessage}",
                )
            else ->
                throw QueryRefResolutionException("query_ref_unparsed", "query_ref '$ref' has no usable parse state")
        }
    }

    /**
     * Parse a `query_ref` string into a [QualifiedName]. Format `schema.namespace.name`; with two
     * segments the schema is empty; with one segment only the name is set. (Stored-query qnames
     * use the dotted form; this mirrors how they're keyed in the metadata model.)
     */
    private fun parseQueryRefQname(ref: String): QualifiedName {
        val parts = ref.split('.')
        val (schema, namespace, name) =
            when {
                parts.size >= 3 -> Triple(parts[0], parts[1], parts.drop(2).joinToString("."))
                parts.size == 2 -> Triple("", parts[0], parts[1])
                else -> Triple("", "", ref)
            }
        return QualifiedName
            .newBuilder()
            .setSchemaCode(parseSchemaCode(schema) ?: org.tatrman.plan.v1.SchemaCode.SCHEMA_CODE_UNSPECIFIED)
            .setNamespace(namespace)
            .setName(name)
            .build()
    }

    /**
     * Convert the `PipelineContext.parameters` bindings into the library's [SqlParam] form so the
     * orchestrator can rewrite `{name}` → `?` and pre-type each placeholder during parse. Empty
     * (the common free-SQL / preview path) leaves the verbatim-SQL behaviour untouched.
     */
    private fun toSqlParams(context: org.tatrman.plan.v1.PipelineContext): List<SqlParam> =
        context.parametersList.map { b ->
            SqlParam(name = b.name, type = b.type, value = protoValueToAny(b.value))
        }

    private fun protoValueToAny(value: org.tatrman.plan.v1.Value): Any? =
        when {
            value.isNull -> null
            else ->
                when (value.vCase) {
                    org.tatrman.plan.v1.Value.VCase.STRING_VALUE -> value.stringValue
                    org.tatrman.plan.v1.Value.VCase.INT_VALUE -> value.intValue
                    org.tatrman.plan.v1.Value.VCase.FLOAT_VALUE -> value.floatValue
                    org.tatrman.plan.v1.Value.VCase.BOOL_VALUE -> value.boolValue
                    org.tatrman.plan.v1.Value.VCase.DATETIME_VALUE -> value.datetimeValue
                    org.tatrman.plan.v1.Value.VCase.V_NOT_SET, null -> null
                }
        }

    /**
     * ttr-server#232 — what the translator's joiners could not condition, as wire messages beside a plan. A bare
     * `JOIN` that stays a Cartesian product does not run: this service sets [refuseUnconditionedBareJoins], and the
     * parse that runs the physical stage fails `join_unconditioned` (for an ER target, the DB re-entry of the plan,
     * which carries the join marked; the ER half itself still says the logical joiner's warning). The comma list and
     * `CROSS JOIN` are the author's own Cartesian products (⚑MJ-3) and stay warnings, so this is the only word a caller
     * gets of them: `JOIN_NO_RELATION`, `JOIN_AMBIGUOUS_RELATIONS` and `JOIN_KEY_NAME_COLLISION` at WARNING, and
     * `JOIN_RELATION_WITHOUT_PAIRS` (left to its foreign key) at INFO, in [JoinerMessages]' code and text.
     */
    private fun joinMessages(warnings: List<JoinerWarning>): List<ResponseMessage> =
        warnings.map { w ->
            ResponseMessage
                .newBuilder()
                .setSeverity(
                    when (JoinerMessages.severity(w)) {
                        JoinerMessages.Severity.INFO -> Severity.INFO
                        JoinerMessages.Severity.WARNING -> Severity.WARNING
                    },
                ).setCode(JoinerMessages.code(w))
                .setHumanMessage(JoinerMessages.text(w))
                .build()
        }

    /** BI (C-11) — every refusal leaves here readable: one line, said once, its position as fields ([RefusalText]). */
    private fun errorMessage(
        code: String,
        message: String,
    ): ResponseMessage {
        val clean = RefusalText.of(message)
        return ResponseMessage
            .newBuilder()
            .setSeverity(Severity.ERROR)
            .setCode(code)
            .setHumanMessage(clean.text)
            .setLine(clean.line)
            .setColumn(clean.column)
            .build()
    }

    private fun infoMessage(
        code: String,
        message: String,
    ): ResponseMessage =
        ResponseMessage
            .newBuilder()
            .setSeverity(Severity.INFO)
            .setCode(code)
            .setHumanMessage(message)
            .build()

    private fun warnMessage(
        code: String,
        message: String,
    ): ResponseMessage =
        ResponseMessage
            .newBuilder()
            .setSeverity(Severity.WARNING)
            .setCode(code)
            .setHumanMessage(message)
            .build()

    private class QueryRefResolutionException(
        val code: String,
        message: String,
    ) : RuntimeException(message)

    companion object {
        private val log = LoggerFactory.getLogger(TranslatorServiceImpl::class.java)
    }
}
