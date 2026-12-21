// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.protobuf.ByteString
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.ScanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RunRequest
import org.tatrman.query.world.Worlds
import org.tatrman.translate.v1.DetectSchemaResponse
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SchemaDecision
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.worker.v1.ResultBatch
import org.slf4j.LoggerFactory
import java.time.Duration

/**
 * All translation steps of a question use one model. Translate names its model in each answer; when two answers of one
 * question name different ones, Query asks again from the start, once, and then refuses it as unavailable.
 *
 * The Translate here serves [Translate.models] in turn: one list entry per call, the last one for good. Every plan it
 * makes reads an object whose name ends in its model's name, so a plan tells which model made it; `rows_m1+m2` went
 * through two.
 */
class OneModelPerQuestionSpec :
    StringSpec({
        "row writes, Run — the model changes between the two passes: written once, from the new model" {
            val t = Translate("m1", "m2")
            t.run(write).answered() shouldBe listOf("rows_m2")
            t.dispatched.map(::nameIn) shouldBe listOf("rows_m2")
            t.calls shouldBe listOf("ER m1", "DB m2", "ER m2", "DB m2")
        }

        "row writes, Compile — the model changes between the two passes: the plan is the new model's" {
            val t = Translate("m1", "m2")
            t.compile(write).let {
                it.messagesList shouldBe emptyList()
                nameIn(it.plan) shouldBe "rows_m2"
            }
            t.calls shouldBe listOf("ER m1", "DB m2", "ER m2", "DB m2")
            t.dispatched shouldBe emptyList()
        }

        "row writes — the model changes on every call: refused after the second try, nothing written" {
            val t = Translate("m1", "m2", "m3", "m4", "m5", "m6")
            t.run(write).refusals() shouldBe listOf(MODEL_CHANGED)
            t.calls.size shouldBe 4
            t.dispatched shouldBe emptyList()
            Translate("m1", "m2", "m3", "m4", "m5", "m6").compile(write).let {
                it.messagesList.map { m -> "${m.code}: ${m.humanMessage}" } shouldBe listOf(MODEL_CHANGED)
                it.hasPlan() shouldBe false
            }
        }

        "row writes never ask for the schema; Translate away in either pass is translator_unavailable" {
            for (pass in listOf("ER", "DB")) {
                val run = Translate("m1")
                run.awayAt = pass
                run.run(write).errors() shouldBe listOf("translator_unavailable")
                run.dispatched shouldBe emptyList()
                val compile = Translate("m1")
                compile.awayAt = pass
                compile.compile(write).messagesList.map { it.code } shouldBe listOf("translator_unavailable")
                for (t in listOf(run, compile)) t.calls.none { it.startsWith("schema") } shouldBe true
            }
        }

        "a change of the model is counted and logged apart from an absent Translate" {
            val away = Translate("m1")
            away.awayAt = "DB"
            away.run(question).errors() shouldBe listOf("translator_unavailable")
            away.changes() shouldBe emptyMap()

            val once = Translate("m1", "m1", "m2")
            once.run(question).answered() shouldBe listOf("rows_m2")
            once.changes() shouldBe mapOf("asked_again" to 1L)

            for (ask in listOf(question, write)) {
                val twice = Translate("m1", "m2", "m3", "m4", "m5", "m6")
                val lines = logged { twice.run(ask).refusals() shouldBe listOf(MODEL_CHANGED) }
                twice.changes() shouldBe mapOf("asked_again" to 1L, "refused" to 1L)
                lines.count { "the model changed while the question was translated" in it.lowercase() } shouldBe 2
            }
        }

        "entities, Run — the model changes between the two passes: the answer is the new model's" {
            val t = Translate("m1", "m1", "m2")
            t.run(question).answered() shouldBe listOf("rows_m2")
            t.calls shouldBe listOf("schema m1", "ER m1", "DB m2", "schema m2", "ER m2", "DB m2")
        }

        "entities, Compile — the model changes between the two passes: the plan is the new model's" {
            val t = Translate("m1", "m1", "m2")
            t.compile(question).let {
                it.messagesList.filter { m -> m.severity == Severity.ERROR } shouldBe emptyList()
                nameIn(it.plan) shouldBe "rows_m2"
            }
            t.calls.size shouldBe 6
        }

        "entities — the model changes after the schema is detected: the answer is the new model's" {
            val t = Translate("m1", "m2")
            t.run(question).answered() shouldBe listOf("rows_m2")
            t.calls shouldBe listOf("schema m1", "ER m2", "schema m2", "ER m2", "DB m2")
        }

        "tables — the model changes after the schema is detected: the question is asked again, in Run and Compile" {
            val run = Translate("m1", "m2", schema = SchemaCode.DB)
            run.run(question).answered() shouldBe listOf("rows_m2")
            run.calls shouldBe listOf("schema m1", "DB m2", "schema m2", "DB m2")
            val compile = Translate("m1", "m2", schema = SchemaCode.DB)
            nameIn(compile.compile(question).plan) shouldBe "rows_m2"
            compile.calls shouldBe listOf("schema m1", "DB m2", "schema m2", "DB m2")
        }

        "a stored plan as the source — the model changes between the two passes: the answer is the new model's" {
            val t = Translate("m1", "m2")
            t.run(stored).answered() shouldBe listOf("rows_m2")
            t.calls shouldBe listOf("ER m1", "DB m2", "ER m2", "DB m2")
        }

        "validate gets no plan that two models made" {
            for (ask in listOf(question, write)) {
                val served = if (ask == question) arrayOf("m1", "m1", "m2") else arrayOf("m1", "m2")
                val run = Translate(*served)
                run.run(ask)
                val compile = Translate(*served)
                compile.compile(ask)
                for (t in listOf(run, compile)) {
                    t.validated.map(::nameIn) shouldBe listOf("orders_m1", "orders_m2", "rows_m2")
                }
            }
        }

        "a pass is repeated because Translate was away, and a new model answers: the question is asked again" {
            for (ask in listOf(question, write)) {
                val served = if (ask == question) arrayOf("m1", "m1", "m2") else arrayOf("m1", "m2")
                val t = Translate(*served, attempts = 3)
                t.awayAt = "DB"
                t.run(ask).answered() shouldBe listOf("rows_m2")
                val again = listOf("DB m2", "ER m2", "DB m2")
                t.calls.filterNot { it.startsWith("schema") }.takeLast(3) shouldBe again
                t.dispatched.size shouldBe 1
            }
        }

        "the new model refuses the old plan: the caller gets the new model's answer, once, without that refusal" {
            for (ask in listOf(question, write)) {
                val t = Translate(*(if (ask == question) arrayOf("m1", "m1", "m2") else arrayOf("m1", "m2")))
                t.refusesOthers = true
                val out = t.run(ask)
                out.size shouldBe 1
                out.answered() shouldBe listOf("rows_m2")
                out.errors() shouldBe emptyList()
                out
                    .single()
                    .context.warningsList
                    .count { it.code == "schema_autodetected" } shouldBe (if (ask == question) 1 else 0)
            }
            val t = Translate("m1", "m1", "m2")
            t.refusesOthers = true
            t.compile(question).let {
                it.messagesList.map { m -> m.code } shouldBe listOf("schema_autodetected")
                nameIn(it.plan) shouldBe "rows_m2"
            }
        }

        "the new model refuses the question itself: one refusal, the new model's" {
            val t = Translate("m1", "m2")
            t.refusal = "m2"
            val out = t.run(question)
            out.size shouldBe 1
            out.errors() shouldBe listOf("translator_rejected")
            t.calls shouldBe listOf("schema m1", "ER m2", "schema m2", "ER m2")
        }

        "the model changes on every call: refused after the second try, nothing dispatched" {
            for (schema in listOf(SchemaCode.ER, SchemaCode.DB)) {
                val run = Translate("m1", "m2", "m3", "m4", "m5", "m6", schema = schema)
                val out = run.run(question)
                out.size shouldBe 1
                out.refusals() shouldBe listOf(MODEL_CHANGED)
                run.calls.size shouldBe 4
                run.dispatched shouldBe emptyList()
                val compile = Translate("m1", "m2", "m3", "m4", "m5", "m6", schema = schema)
                compile.compile(question).let {
                    it.messagesList.map { m -> "${m.code}: ${m.humanMessage}" } shouldBe listOf(MODEL_CHANGED)
                    it.hasPlan() shouldBe false
                }
                compile.calls.size shouldBe 4
            }
        }

        "an answer without a model beside one with a model is a change, in both orders" {
            for ((first, second) in listOf("" to "m2", "m1" to "")) {
                val t = Translate(first, first, second)
                t.run(question).answered() shouldBe listOf("rows_$second")
                t.calls.size shouldBe 6
                val w = Translate(first, second)
                w.run(write).answered() shouldBe listOf("rows_$second")
                w.calls.size shouldBe 4
            }
        }

        "no answer names a model: nothing is compared" {
            val t = Translate("")
            t.run(question).answered() shouldBe listOf("rows_")
            t.calls shouldBe listOf("schema ", "ER ", "DB ")
        }

        "one model all the way: each step is asked once" {
            val t = Translate("m1")
            t.run(question).answered() shouldBe listOf("rows_m1")
            t.calls shouldBe listOf("schema m1", "ER m1", "DB m1")
            t.run(write).answered() shouldBe listOf("rows_m1")
            t.calls.size shouldBe 5
        }

        "the declared entities are compared with the plan of the new model" {
            val scoped =
                question
                    .toBuilder()
                    .setAllowedErReads(ErReadScope.newBuilder().addObjects("er.entity.orders_m1"))
                    .build()
            val t = Translate("m1", "m1", "m2")
            t.run(scoped).errors() shouldBe listOf("out-of-scope-read")
            t.dispatched shouldBe emptyList()
            val c = Translate("m1", "m1", "m2")
            c.compile(scoped).messagesList.map { it.code } shouldBe listOf("out-of-scope-read")
        }

        "a table question asked twice: its plan is kept, and the model is asked for each time" {
            val t = Translate("m1", schema = SchemaCode.DB)
            t.run(question).answered() shouldBe listOf("rows_m1")
            t.run(question).answered() shouldBe listOf("rows_m1")
            nameIn(t.compile(question).plan) shouldBe "rows_m1"
            t.calls shouldBe listOf("schema m1", "DB m1", "schema m1", "schema m1")
        }

        "a kept plan is not used with another model, whatever version the caller names" {
            for (version in listOf("", "v1")) {
                val t = Translate("m1", schema = SchemaCode.DB)
                t.run(named(version))
                t.models = listOf("m2")
                t.run(named(version)).answered() shouldBe listOf("rows_m2")
                nameIn(t.compile(named(version)).plan) shouldBe "rows_m2"
                t.calls shouldBe listOf("schema m1", "DB m1", "schema m2", "DB m2", "schema m2")
            }
        }

        "bypass_cache: no kept plan is used, and the steps are compared as for any question" {
            val past = question.toBuilder().setBypassCache(true).build()
            val t = Translate("m1", schema = SchemaCode.DB)
            t.run(question)
            t.run(past).answered() shouldBe listOf("rows_m1")
            t.calls.count { it == "DB m1" } shouldBe 2
            for (schema in listOf(SchemaCode.ER, SchemaCode.DB)) {
                val served = if (schema == SchemaCode.ER) arrayOf("m1", "m1", "m2") else arrayOf("m1", "m2")
                val run = Translate(*served, schema = schema)
                run.run(past).answered() shouldBe listOf("rows_m2")
                val compile = Translate(*served, schema = schema)
                nameIn(compile.compile(past).plan) shouldBe "rows_m2"
                for (asked in listOf(run, compile)) asked.calls.count { it.startsWith("schema") } shouldBe 2
            }
        }

        "Translate is away: refused as unavailable, with or without a kept plan; the kept plan runs again after that" {
            val t = Translate("m1", schema = SchemaCode.DB)
            t.awayAt = "schema"
            t.run(question).errors() shouldBe listOf("detector_unavailable")
            t.run(question).answered() shouldBe listOf("rows_m1")
            t.awayAt = "schema"
            t.run(question).errors() shouldBe listOf("detector_unavailable")
            t.awayAt = "schema"
            t.compile(question).let {
                it.messagesList.map { m -> m.code } shouldBe listOf("detector_unavailable")
                it.hasPlan() shouldBe false
            }
            t.dispatched.size shouldBe 1
            t.run(question).answered() shouldBe listOf("rows_m1")
            t.calls.count { it.startsWith("DB") } shouldBe 1
        }

        "a verdict of the schema step on the question itself stays detection_failed" {
            for (verdict in listOf(SchemaDecision.AMBIGUOUS, SchemaDecision.UNKNOWN, SchemaDecision.MIXED)) {
                val t = Translate("m1")
                t.decision = verdict
                t.run(question).errors() shouldBe listOf("detection_failed")
                t.calls shouldBe listOf("schema m1")
                t.dispatched shouldBe emptyList()
            }
        }

        "a question over tables that the new model reads as entities does not run its kept plan" {
            val t = Translate("m1", schema = SchemaCode.DB)
            t.run(question)
            t.models = listOf("m2")
            t.schema = SchemaCode.ER
            t.run(question).answered() shouldBe listOf("rows_m2")
            t.calls.drop(2) shouldBe listOf("schema m2", "ER m2", "DB m2")
        }

        "callers that name different versions use one kept plan" {
            val t = Translate("m1", schema = SchemaCode.DB)
            for (version in listOf("v1", "v2", "", "v1")) t.run(named(version)).answered() shouldBe listOf("rows_m1")
            t.calls.count { it.startsWith("DB") } shouldBe 1
            t.cache.stats().invalidations shouldBe 0
        }

        "no answer names a model: no plan is kept" {
            val t = Translate("", schema = SchemaCode.DB)
            repeat(2) { t.run(named("v1")).answered() shouldBe listOf("rows_") }
            t.calls shouldBe listOf("schema ", "DB ", "schema ", "DB ")
            t.cache.stats().entries shouldBe 0
        }

        "a source that is not SQL has no schema step, so its plan is not kept" {
            for (language in listOf(Language.REL_NODE, Language.TRANSFORMATION_DSL, Language.DATAFRAME_DSL)) {
                val t = Translate("m1")
                val request =
                    stored
                        .toBuilder()
                        .setSourceLanguage(language)
                        .setSourceSchema(SchemaCode.DB)
                        .build()
                repeat(2) { t.run(request).errors() shouldBe emptyList() }
                t.calls shouldBe listOf("DB m1", "DB m1")
                t.cache.stats().entries shouldBe 0
            }
        }

        "Dispatch fails: the question, or the write, is dispatched once and not asked again" {
            for (ask in listOf(question, write)) {
                val t = Translate("m1")
                t.onDispatch = { throw StatusException(Status.UNAVAILABLE) }
                t.run(ask).errors().size shouldBe 1
                t.dispatched.size shouldBe 1
                t.calls.count { it.startsWith("DB") } shouldBe 1
            }
        }

        "the model changes while the answer is read: the question is not asked again" {
            for (ask in listOf(question, write)) {
                val t = Translate("m1")
                t.onDispatch = { t.models = listOf("m2") }
                t.run(ask).answered() shouldBe listOf("rows_m1")
                t.dispatched.size shouldBe 1
            }
        }
    })

private val question: RunRequest =
    RunRequest
        .newBuilder()
        .setSource("SELECT orders.state FROM orders")
        .setSourceLanguage(Language.SQL)
        .setContext(PipelineContext.newBuilder().setUserId("writer"))
        .build()

private fun named(version: String): RunRequest =
    question.toBuilder().apply { contextBuilder.modelVersion = version }.build()

private fun scan(name: String): PlanNode =
    PlanNode
        .newBuilder()
        .setScan(ScanNode.newBuilder().setObject(entity(name)))
        .build()

private val stored: RunRequest =
    question
        .toBuilder()
        .setSource(String(scan("orders").toByteArray(), Charsets.ISO_8859_1))
        .setSourceLanguage(Language.REL_NODE)
        .setSourceSchema(SchemaCode.ER)
        .build()

private val write: RunRequest =
    stored
        .toBuilder()
        .setSource(String(writeTo(entity("orders")).toByteArray(), Charsets.ISO_8859_1))
        .setWorld("shop")
        .build()

private fun entity(name: String): QualifiedName = name(SchemaCode.ER, "entity", name)

private fun table(name: String): QualifiedName = name(SchemaCode.DB, "dbo", name)

private fun name(
    schema: SchemaCode,
    namespace: String,
    name: String,
): QualifiedName =
    QualifiedName
        .newBuilder()
        .setSchemaCode(schema)
        .setNamespace(namespace)
        .setName(name)
        .build()

private fun writeTo(target: QualifiedName): PlanNode =
    PlanNode
        .newBuilder()
        .setRowWrites(
            RowWrites.newBuilder().addRows(RowWrite.newBuilder().setTarget(target).setOp(RowWriteOp.INSERT)),
        ).build()

/** The one object a plan of this test reads or writes. */
private fun nameIn(plan: PlanNode): String =
    when {
        plan.hasRowWrites() ->
            plan.rowWrites.rowsList
                .single()
                .target.name
        plan.hasScan() -> plan.scan.getObject().name
        else -> plan.tableScan.table.name
    }

private fun List<ResultBatch>.errors(): List<String> =
    flatMap { it.messagesList }.filter { it.severity == Severity.ERROR }.map { it.code }

private fun List<ResultBatch>.refusals(): List<String> =
    flatMap { it.messagesList }.filter { it.severity == Severity.ERROR }.map { "${it.code}: ${it.humanMessage}" }

private const val MODEL_CHANGED =
    "translator_unavailable: The model changed while the question was translated; ask again."

/** What the worker answered: the name of the object the dispatched plan reads. */
private fun List<ResultBatch>.answered(): List<String> = map { it.arrowIpc.toStringUtf8() }.filter { it.isNotEmpty() }

/** What Query's service logs while [block] runs. */
private suspend fun logged(block: suspend () -> Unit): List<String> {
    val logger = LoggerFactory.getLogger(QueryServiceImpl::class.java) as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    try {
        block()
    } finally {
        logger.detachAppender(appender)
    }
    return appender.list.map { it.formattedMessage }
}

private class Translate(
    vararg served: String,
    var schema: SchemaCode = SchemaCode.ER,
    attempts: Int = 1,
) {
    val cache = CompiledPlanCache(10, Duration.ofMinutes(1))
    var models: List<String> = served.toList()
    var decision = SchemaDecision.AUTODETECTED
    val calls = mutableListOf<String>()
    val dispatched = mutableListOf<PlanNode>()
    val validated = mutableListOf<PlanNode>()

    /** The next call of this step (`schema`, `ER`, `DB`) finds nobody; the one after it is answered. */
    var awayAt: String? = null

    /** A plan that another model made is refused, as when a table of the old model is gone. */
    var refusesOthers = false

    /** The model that refuses every question. */
    var refusal: String? = null
    var onDispatch: () -> Unit = {}

    private val metrics = InMemoryMetricReader.create()

    /** `query_model_changed_total` by outcome. */
    fun changes(): Map<String, Long> =
        metrics
            .collectAllMetrics()
            .filter { it.name == "query_model_changed_total" }
            .flatMap { it.longSumData.points }
            .associate { it.attributes.get(AttributeKey.stringKey("outcome")).orEmpty() to it.value }

    private fun next(step: String): String {
        if (step == awayAt) {
            awayAt = null
            throw StatusException(Status.UNAVAILABLE)
        }
        val model = models.first()
        if (models.size > 1) models = models.drop(1)
        calls += "$step $model"
        return model
    }

    private fun parse(req: ParseRequest): ParseResponse {
        val db = req.targetSchema == SchemaCode.DB
        val model = next(if (db) "DB" else "ER")
        val answer = ParseResponse.newBuilder().setContext(req.context).setModelIdentity(model)
        val source =
            req.source
                .takeIf { req.sourceLanguage == Language.REL_NODE }
                ?.let { PlanNode.parseFrom(it.toByteArray(Charsets.ISO_8859_1)) }
        val foreign = db && source != null && refusesOthers && nameIn(source) != "orders_$model"
        if (foreign || model == refusal) {
            return answer
                .addMessages(
                    ResponseMessage
                        .newBuilder()
                        .setSeverity(Severity.ERROR)
                        .setCode("unknown_object")
                        .setHumanMessage("not in $model"),
                ).build()
        }
        val madeBy = source?.let { nameIn(it).substringAfter('_', model) } ?: model
        val made = if (madeBy == model) model else "$madeBy+$model"
        val target = if (db) table("rows_$made") else entity("orders_$made")
        return answer
            .setPlan(
                when {
                    source?.hasRowWrites() == true -> writeTo(target)
                    db -> PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(target)).build()
                    else -> scan(target.name)
                },
            ).build()
    }

    private val service =
        QueryServiceImpl(
            TranslatorClient { parse(it) },
            TranslatorDetectClient {
                DetectSchemaResponse
                    .newBuilder()
                    .setModelIdentity(next("schema"))
                    .setEffectiveSchema(schema)
                    .setDecision(decision)
                    .addMessages(
                        ResponseMessage.newBuilder().setSeverity(Severity.INFO).setCode("schema_autodetected"),
                    ).build()
            },
            TranslatorTranslateClient { error("not asked") },
            ValidatorClient {
                validated += it.plan
                ValidateResponse
                    .newBuilder()
                    .setPlan(it.plan)
                    .setContext(it.context)
                    .build()
            },
            DispatcherClient { req ->
                flow {
                    dispatched += req.plan
                    onDispatch()
                    emit(
                        ResultBatch
                            .newBuilder()
                            .setIsFirst(true)
                            .setIsLast(true)
                            .setArrowIpc(ByteString.copyFromUtf8(nameIn(req.plan)))
                            .build(),
                    )
                }
            },
            cache,
            RetryPolicy(maxAttempts = attempts, initialBackoffMillis = 1),
            OpenTelemetrySdk
                .builder()
                .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(metrics).build())
                .build(),
            worlds = Worlds(mapOf("shop" to "pg-shop")),
            rowWritesPrincipals = setOf("writer"),
        )

    suspend fun run(request: RunRequest): List<ResultBatch> = service.run(request).toList()

    suspend fun compile(request: RunRequest): CompileResponse = service.compile(request)
}
