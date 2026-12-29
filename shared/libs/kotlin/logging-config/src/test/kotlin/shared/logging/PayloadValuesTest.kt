// SPDX-License-Identifier: Apache-2.0
package shared.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import com.google.protobuf.TextFormat
import com.google.protobuf.UnknownFieldSet
import io.grpc.BindableService
import io.grpc.Channel
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.tatrman.grounding.v1.GroundResponse
import org.tatrman.grounding.v1.GroundingResult
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureArg
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.Row
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.SubqueryNode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.UnionNode
import org.tatrman.plan.v1.Value
import org.tatrman.plan.v1.ValuesNode
import org.tatrman.query.v1.RunRequest
import org.tatrman.resolver.v1.AwaitingClarification
import org.tatrman.resolver.v1.Option
import org.tatrman.translate.v1.ExplainResponse
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.StageArtifact
import org.tatrman.translate.v1.TranslateResponse
import org.tatrman.translate.v1.TranslateServiceGrpcKt
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.v1.BoundParameter
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ExecutionReceipt
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.worker.v1.WorkerServiceGrpcKt
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit

/** What a payload's log line shows of the values a message carries, and where its rendering stops. */
class PayloadValuesTest :
    StringSpec({

        "a request's parameters are logged by name and type, their values masked" {
            val request =
                RunRequest
                    .newBuilder()
                    .setSource("SELECT name FROM customer WHERE city = {city}")
                    .setSourceLanguage(Language.SQL)
                    .setContext(PARAMETERS)
                    .build()

            val logged = formatPayload(request)

            VALUES.forEach { logged shouldNotContain it }
            logged shouldContain "source: \"SELECT name FROM customer WHERE city = {city}\""
            logged shouldContain "parameters { name: \"city\" type: \"text\" value { string_value: <masked> } }"
            logged shouldContain "parameters { name: \"count\" type: \"int\" value { int_value: <masked> } }"
            logged shouldContain "parameters { name: \"rate\" type: \"float\" value { float_value: <masked> } }"
            logged shouldContain "parameters { name: \"active\" type: \"bool\" value { bool_value: <masked> } }"
            logged shouldContain "parameters { name: \"since\" type: \"datetime\" value { datetime_value: <masked> } }"
            logged shouldContain "parameters { name: \"none\" type: \"text\" value { is_null: true } }"
        }

        "a plan is logged with its shape, names and types, its literals masked" {
            val logged = formatPayload(FILTERED)

            VALUES.forEach { logged shouldNotContain it }
            logged shouldContain "name: \"customer\""
            logged shouldContain "operation: \"eq\""
            logged shouldContain "column_ref { name: \"city\" }"
            logged shouldContain "literal { string_value: <masked> type: \"text\" }"
        }

        "literal rows, a row write and a procedure call have their values masked" {
            val rows =
                PlanNode
                    .newBuilder()
                    .setValues(ValuesNode.newBuilder().addRows(Row.newBuilder().addCells(CITY).addCells(COUNT)))
                    .build()

            listOf(rows, WRITE, CALL).forEach { plan ->
                val logged = formatPayload(plan)
                VALUES.forEach { logged shouldNotContain it }
                logged shouldContain "<masked>"
            }
            formatPayload(WRITE) shouldContain "op: INSERT values { name: \"city\" value { literal {"
            formatPayload(CALL) shouldContain
                "args { name: \"p_city\" value { string_value: <masked> type: \"text\" } }"
        }

        "what the translator wrote is masked, in its answers and in a receipt" {
            val masked = "output: <masked>"
            formatPayload(UnparseResponse.newBuilder().setOutput("city = 'Zanzibar'").build()) shouldBe masked
            formatPayload(TranslateResponse.newBuilder().setOutput("city = 'Zanzibar'").build()) shouldBe masked
            formatPayload(
                ResultBatch
                    .newBuilder()
                    .setReceipt(ExecutionReceipt.newBuilder().setStatement("VALUES ('Zanzibar')"))
                    .build(),
            ) shouldBe "receipt { statement: <masked> }"
        }

        "the SQL text of a grounding result is masked, and the caller's message stays whole" {
            val answer =
                GroundResponse
                    .newBuilder()
                    .setResult(GroundingResult.newBuilder().setSqlPreview("city = 'Zanzibar'").setConfidence(1f))
                    .build()

            formatPayload(answer) shouldBe "result { sql_preview: <masked> confidence: 1.0 }"
            formatPayload(answer, showValues = true) shouldContain "sql_preview: \"city = \\'Zanzibar\\'\""
            answer.result.sqlPreview shouldBe "city = 'Zanzibar'"
        }

        "the translator's answer has its bindings masked by name and type" {
            val answer =
                UnparseResponse
                    .newBuilder()
                    .setOutput("INSERT INTO customer (city) VALUES (?)")
                    .setContext(PARAMETERS)
                    .build()

            val logged = formatPayload(answer)

            VALUES.forEach { logged shouldNotContain it }
            logged shouldContain "output: <masked>"
            logged shouldContain "parameters { name: \"city\" type: \"text\" value { string_value: <masked> } }"
        }

        "a receipt has the values of its plan masked, its parameters by name and type" {
            val batch =
                ResultBatch
                    .newBuilder()
                    .setReceipt(
                        ExecutionReceipt
                            .newBuilder()
                            .addParameters(
                                BoundParameter
                                    .newBuilder()
                                    .setName("city")
                                    .setType("text")
                                    .setValueMasked("<masked>")
                                    .setMasked(true),
                            ).setDispatchedPlan(FILTERED),
                    ).build()

            val logged = formatPayload(batch)

            VALUES.forEach { logged shouldNotContain it }
            logged shouldContain "parameters { name: \"city\" type: \"text\""
            logged shouldContain "dispatched_plan { filter {"
        }

        "a source that is a plan is masked whole" {
            val encoded = WRITE.toByteArray().toString(Charsets.ISO_8859_1)
            val run =
                RunRequest
                    .newBuilder()
                    .setSource(encoded)
                    .setSourceLanguage(Language.REL_NODE)
                    .build()
            val parse =
                ParseRequest
                    .newBuilder()
                    .setSource(encoded)
                    .setSourceLanguage(Language.REL_NODE)
                    .build()

            formatPayload(run) shouldBe "source: <masked> source_language: REL_NODE"
            formatPayload(parse) shouldBe "source: <masked> source_language: REL_NODE"
        }

        "a source is readable as SQL only" {
            Language.entries.minus(Language.UNRECOGNIZED).forEach { language ->
                val run =
                    RunRequest
                        .newBuilder()
                        .setSource("city = Zanzibar")
                        .setSourceLanguage(language)
                        .build()

                val source = if (language == Language.SQL) "source: \"city = Zanzibar\"" else "source: <masked>"
                formatPayload(run) shouldStartWith source
            }
            formatPayload(
                RunRequest
                    .newBuilder()
                    .setSource("city = Zanzibar")
                    .setSourceLanguageValue(99)
                    .build(),
            ) shouldStartWith
                "source: <masked>"
        }

        "a bytes field shows its length" {
            val batch =
                ResultBatch
                    .newBuilder()
                    .setArrowIpc(ByteString.copyFromUtf8("Zanzibar"))
                    .setIsFirst(true)
                    .build()

            formatPayload(batch) shouldBe "arrow_ipc: <8 bytes> is_first: true"
        }

        "a stage's plan in text is masked" {
            val explained =
                ExplainResponse
                    .newBuilder()
                    .addStages(StageArtifact.newBuilder().setStageCode("parse").setCanonicalForm("=(city, 'Zanzibar')"))
                    .build()

            formatPayload(explained) shouldBe "stages { stage_code: \"parse\" canonical_form: <masked> }"
        }

        "nothing past the cut is rendered" {
            var rendered = 0
            val counted =
                object : Message by FILTERED {
                    override fun getAllFields(): Map<FieldDescriptor, Any> {
                        rendered++
                        return FILTERED.allFields
                    }
                }
            val rows = List(10_000) { counted }
            val inputs = UnionNode.getDescriptor().findFieldByName("inputs")
            val large =
                object : Message by UnionNode.getDefaultInstance() {
                    override fun getAllFields(): Map<FieldDescriptor, Any> = mapOf(inputs to rows)
                }

            val logged = formatPayload(large, cap = 1_000)

            logged.substringBefore("…").length shouldBe 1_000
            rendered shouldBeLessThan 20
        }

        "a cut line says where it was cut and how large the message is" {
            val long =
                PlanNode
                    .newBuilder()
                    .setSubquery(SubqueryNode.newBuilder().setAlias("x".repeat(5_000)))
                    .build()

            val logged = formatPayload(long, cap = 100)

            logged shouldStartWith "subquery { alias: \"xxx"
            logged.substringAfter("…") shouldBe "(cut at 100 characters; the message has ${long.serializedSize} bytes)"
        }

        "the largest cut there is leaves a line whole" {
            formatPayload(FILTERED, cap = Int.MAX_VALUE) shouldBe formatPayload(FILTERED, cap = 100_000)
        }

        "a long text is shortened before it is escaped" {
            val text = "é".repeat(2_000_000)
            val bytes = ByteString.copyFrom(ByteArray(2_000_000))
            val long = PlanNode.newBuilder().setSubquery(SubqueryNode.newBuilder().setAlias(text)).build()
            val rows = ResultBatch.newBuilder().setArrowIpc(bytes).build()
            val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

            fun allocated(message: Message): Long {
                formatPayload(message, showValues = true)
                val before = threads.currentThreadAllocatedBytes
                formatPayload(message, showValues = true)
                return threads.currentThreadAllocatedBytes - before
            }

            // escaped whole, either takes more than its two million characters
            allocated(long) shouldBeLessThan 1_000_000L
            allocated(rows) shouldBeLessThan 1_000_000L
        }

        "a line that just fits is not cut" {
            val whole = formatPayload(FILTERED, cap = 100_000)

            formatPayload(FILTERED, cap = whole.length) shouldBe whole
            formatPayload(FILTERED, cap = whole.length - 1) shouldStartWith whole.dropLast(1) + "…"
        }

        "a secret that crosses the cut is not shown in part" {
            val clarification = AwaitingClarification.newBuilder().setResumeToken("s3cr3t".repeat(200)).build()
            val virtualKey = Option.newBuilder().setId("key ttrk-" + "abc123".repeat(50)).build()

            (10..60).forEach { cap ->
                formatPayload(clarification, cap = cap) shouldNotContain "s3c"
                formatPayload(virtualKey, cap = cap) shouldNotContain "abc"
            }
            // the mask is shorter than the key, so the line ends before the cap; it still says that it is cut
            formatPayload(virtualKey, cap = 60) shouldContain "ttrk-<redacted>\"…(cut at 60 characters"
        }

        "a secret field is masked, with values shown and without" {
            val clarification =
                AwaitingClarification
                    .newBuilder()
                    .addOptions(Option.newBuilder().setId("a").setLabel("quoted \" label"))
                    .setResumeToken("abc.\"def\".ghi")
                    .build()

            listOf(true, false).forEach { show ->
                val logged = formatPayload(clarification, showValues = show)
                logged shouldNotContain "abc"
                logged shouldContain "resume_token: \"<redacted>\""
                logged shouldContain "label: \"quoted \\\" label\""
            }
        }

        "with the switch on, every value is shown, in protobuf's own one-line text" {
            val run =
                RunRequest
                    .newBuilder()
                    .setSource("SELECT 1 -- příliš \"žluťoučký\"\n")
                    .setSourceLanguage(Language.SQL)
                    .setContext(PARAMETERS)
                    .build()
            val empty = PlanNode.newBuilder().setSubquery(SubqueryNode.getDefaultInstance()).build()
            val bytes =
                ResultBatch
                    .newBuilder()
                    .setArrowIpc(ByteString.copyFrom(byteArrayOf(65, 34, 92, 0, 10, -1)))
                    .setIsFirst(true)
                    .build()

            listOf(run, FILTERED, WRITE, CALL, empty, bytes, PlanNode.getDefaultInstance()).forEach {
                formatPayload(it, showValues = true, cap = 100_000) shouldBe TextFormat.shortDebugString(it)
            }
        }

        "a message without values reads as protobuf's own one-line text" {
            val scan =
                PlanNode
                    .newBuilder()
                    .setTableScan(
                        TableScanNode
                            .newBuilder()
                            .setTable(QualifiedName.newBuilder().setSchemaCode(SchemaCode.DB).setName("customer"))
                            .addOutputColumns(ColumnRef.newBuilder().setName("city").setType("text")),
                    ).build()

            formatPayload(scan) shouldBe TextFormat.shortDebugString(scan)
        }

        "a field that this library does not know is masked" {
            val field =
                UnknownFieldSet.Field
                    .newBuilder()
                    .addLengthDelimited(ByteString.copyFromUtf8("Zanzibar"))
                    .build()
            val unknown = UnknownFieldSet.newBuilder().addField(130, field).build()
            val literal =
                Literal
                    .newBuilder()
                    .setType("text")
                    .setUnknownFields(unknown)
                    .build()
            val run =
                RunRequest
                    .newBuilder()
                    .setBypassCache(true)
                    .setUnknownFields(unknown)
                    .build()

            formatPayload(literal) shouldBe "type: \"text\" 130: <masked>"
            formatPayload(run) shouldBe "bypass_cache: true 130: <masked>"
            formatPayload(run, showValues = true) shouldBe TextFormat.shortDebugString(run)
        }

        "a call through both interceptors logs its request and its answer without a value" {
            val service =
                object : TranslateServiceGrpcKt.TranslateServiceCoroutineImplBase() {
                    override suspend fun unparseFromRelNode(request: UnparseRequest): UnparseResponse =
                        UnparseResponse
                            .newBuilder()
                            .setOutput("SELECT ?")
                            .setContext(request.context)
                            .build()
                }
            val request =
                UnparseRequest
                    .newBuilder()
                    .setPlan(FILTERED)
                    .setContext(PARAMETERS)
                    .build()

            val lines =
                linesOf(service) { channel ->
                    val stub = TranslateServiceGrpcKt.TranslateServiceCoroutineStub(channel)
                    stub.unparseFromRelNode(request).context shouldBe PARAMETERS
                }

            lines.filter { "<masked>" in it }.map { it.first() }.toSet() shouldBe setOf('→', '⇢', '⇠', '←')
            lines.forEach { line -> VALUES.forEach { line shouldNotContain it } }
        }

        "the caller gets the receipt whole, and the call log masks its statement" {
            val batch =
                ResultBatch
                    .newBuilder()
                    .setReceipt(ExecutionReceipt.newBuilder().setStatement("VALUES ('Zanzibar')"))
                    .build()
            val service =
                object : WorkerServiceGrpcKt.WorkerServiceCoroutineImplBase() {
                    override fun execute(request: ExecuteRequest): Flow<ResultBatch> = flowOf(batch)
                }

            val lines =
                linesOf(service) { channel ->
                    WorkerServiceGrpcKt
                        .WorkerServiceCoroutineStub(channel)
                        .execute(ExecuteRequest.getDefaultInstance())
                        .toList() shouldBe listOf(batch)
                }

            lines.count { "statement: <masked>" in it } shouldBe 2
            lines.forEach { it shouldNotContain "Zanzibar" }
        }

        "only true turns the values on" {
            showValuesFrom("true") shouldBe true
            showValuesFrom(" true ") shouldBe true
            listOf(null, "", "TRUE", "yes", "1", "false").forEach { showValuesFrom(it) shouldBe false }
        }
    }) {
    private companion object {
        /** The lines of the call log while [call] runs against [service], with an interceptor on either side. */
        suspend fun linesOf(
            service: BindableService,
            call: suspend (Channel) -> Unit,
        ): List<String> {
            val name = InProcessServerBuilder.generateName()
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .intercept(IncomingCallLoggingInterceptor())
                    .addService(service)
                    .build()
                    .start()
            val channel =
                InProcessChannelBuilder
                    .forName(name)
                    .directExecutor()
                    .intercept(OutgoingCallLoggingInterceptor())
                    .build()
            val logger = LoggerFactory.getLogger("grpc") as Logger
            val previous = logger.level
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            logger.level = Level.DEBUG
            try {
                call(channel)
                return appender.list.map { it.formattedMessage }
            } finally {
                logger.detachAppender(appender)
                logger.level = previous
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
                server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
            }
        }

        val VALUES = listOf("Zanzibar", "4711", "0.875", "2031-05-17")

        val CITY: Literal =
            Literal
                .newBuilder()
                .setStringValue("Zanzibar")
                .setType("text")
                .build()
        val COUNT: Literal =
            Literal
                .newBuilder()
                .setIntValue(4711)
                .setType("int")
                .build()

        fun binding(
            name: String,
            type: String,
            value: Value.Builder,
        ): ParameterBinding =
            ParameterBinding
                .newBuilder()
                .setName(name)
                .setType(type)
                .setValue(value)
                .build()

        val PARAMETERS: PipelineContext =
            PipelineContext
                .newBuilder()
                .setCorrelationId("c-1")
                .addParameters(binding("city", "text", Value.newBuilder().setStringValue("Zanzibar")))
                .addParameters(binding("count", "int", Value.newBuilder().setIntValue(4711)))
                .addParameters(binding("rate", "float", Value.newBuilder().setFloatValue(0.875)))
                .addParameters(binding("active", "bool", Value.newBuilder().setBoolValue(true)))
                .addParameters(binding("since", "datetime", Value.newBuilder().setDatetimeValue("2031-05-17")))
                .addParameters(binding("none", "text", Value.newBuilder().setIsNull(true)))
                .build()

        val FILTERED: PlanNode =
            PlanNode
                .newBuilder()
                .setFilter(
                    FilterNode
                        .newBuilder()
                        .setInput(
                            PlanNode.newBuilder().setTableScan(
                                TableScanNode.newBuilder().setTable(QualifiedName.newBuilder().setName("customer")),
                            ),
                        ).setCondition(
                            Expression.newBuilder().setFunction(
                                FunctionCall
                                    .newBuilder()
                                    .setOperation("eq")
                                    .addOperands(
                                        Expression
                                            .newBuilder()
                                            .setColumnRef(ColumnRef.newBuilder().setName("city")),
                                    ).addOperands(Expression.newBuilder().setLiteral(CITY)),
                            ),
                        ),
                ).build()

        val WRITE: PlanNode =
            PlanNode
                .newBuilder()
                .setRowWrites(
                    RowWrites.newBuilder().addRows(
                        RowWrite
                            .newBuilder()
                            .setOp(RowWriteOp.INSERT)
                            .addValues(
                                ColumnValue
                                    .newBuilder()
                                    .setName("city")
                                    .setValue(Expression.newBuilder().setLiteral(CITY)),
                            ),
                    ),
                ).build()

        val CALL: PlanNode =
            PlanNode
                .newBuilder()
                .setProcedureCall(
                    ProcedureCall
                        .newBuilder()
                        .setProcedure("dbo.note")
                        .addArgs(ProcedureArg.newBuilder().setName("p_city").setValue(CITY)),
                ).build()
    }
}
