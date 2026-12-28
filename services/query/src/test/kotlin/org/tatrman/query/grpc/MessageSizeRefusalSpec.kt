// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import io.grpc.Status
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.toList
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.DetectSchemaResponse
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SchemaDecision
import org.tatrman.validate.v1.ValidateResponse
import java.time.Duration

/**
 * Translate or validate refused a message for its size: the answer says so in the words of the exception, wherever in a
 * question it happened. Any other failure keeps the sentence it had.
 */
class MessageSizeRefusalSpec :
    StringSpec({
        val tooLarge = Status.RESOURCE_EXHAUSTED.withDescription("gRPC message exceeds maximum size 100: 101")
        val said = "RESOURCE_EXHAUSTED: gRPC message exceeds maximum size 100: 101"

        /** The error that ends the question when the [failing]th call to translate or to validate meets [status]. */
        class Asked(
            private val schema: SchemaCode,
            private val failing: Pair<String, Int>,
            private val status: Status,
        ) {
            private val calls = mutableListOf<String>()

            private fun <T> met(
                service: String,
                answer: T,
            ): T {
                calls += service
                if (service == failing.first && calls.count { it == service } == failing.second) {
                    throw status.asException()
                }
                return answer
            }

            private val service =
                QueryServiceImpl(
                    TranslatorClient { r ->
                        val plan =
                            if (r.sourceLanguage ==
                                Language.REL_NODE
                            ) {
                                r.plan()
                            } else {
                                PlanNode.getDefaultInstance()
                            }
                        met(
                            "translate",
                            ParseResponse
                                .newBuilder()
                                .setPlan(plan)
                                .setContext(r.context)
                                .build(),
                        )
                    }.namingTheModel(),
                    TranslatorDetectClient {
                        met(
                            "detect",
                            DetectSchemaResponse
                                .newBuilder()
                                .setDecision(SchemaDecision.CONFIRMED)
                                .setEffectiveSchema(schema)
                                .build(),
                        )
                    }.namingTheModel(),
                    TranslatorTranslateClient { error("nobody asks for a text") },
                    ValidatorClient { r ->
                        met(
                            "validate",
                            ValidateResponse
                                .newBuilder()
                                .setPlan(r.plan)
                                .setContext(r.context)
                                .build(),
                        )
                    },
                    DispatcherClient { error("nothing is dispatched") },
                    CompiledPlanCache(10, Duration.ofMinutes(1)),
                    RetryPolicy(maxAttempts = 1),
                    rowWritesPrincipals = setOf("writer"),
                )

            suspend fun run(request: RunRequest) =
                service
                    .run(request)
                    .toList()
                    .single()
                    .messagesList
                    .single()
                    .let { it.code to it.humanMessage }

            suspend fun compile(request: RunRequest) =
                service
                    .compile(request)
                    .messagesList
                    .single()
                    .let { it.code to it.humanMessage }
        }

        val sql = request(Language.SQL, "select 1")
        val rows =
            PlanNode.newBuilder().setRowWrites(
                RowWrites.newBuilder().addRows(RowWrite.newBuilder().setTarget(NAME)),
            )
        val writes = request(Language.REL_NODE, rows.build().text())
        val call = PlanNode.newBuilder().setProcedureCall(ProcedureCall.newBuilder().setProcedure("sales.release"))
        val procedure = request(Language.REL_NODE, call.build().text())

        val translator = "translator_unavailable"
        val validator = "validator_unavailable"
        val places =
            listOf(
                Place(
                    "SQL on the database",
                    sql,
                    SchemaCode.DB,
                    "translate" to 1,
                    translator,
                    "Failed to parse DB path",
                ),
                Place(
                    "SQL on the database",
                    sql,
                    SchemaCode.DB,
                    "validate" to 1,
                    validator,
                    "Failed to validate DB path",
                ),
                Place("SQL on entities", sql, SchemaCode.ER, "translate" to 1, translator, "Failed to parse ER path"),
                Place("SQL on entities", sql, SchemaCode.ER, "validate" to 1, validator, "Failed to validate ER plan"),
                Place("SQL on entities", sql, SchemaCode.ER, "translate" to 2, translator, "Failed to translate to DB"),
                Place("SQL on entities", sql, SchemaCode.ER, "validate" to 2, validator, "Failed to validate DB plan"),
                Place("SQL", sql, SchemaCode.DB, "detect" to 1, "detector_unavailable", null),
                Place(
                    "writes",
                    writes,
                    SchemaCode.ER,
                    "translate" to 1,
                    translator,
                    "row_writes translation unavailable",
                ),
                Place("writes", writes, SchemaCode.ER, "validate" to 1, validator, "row_writes validation unavailable"),
                Place(
                    "writes",
                    writes,
                    SchemaCode.ER,
                    "translate" to 2,
                    translator,
                    "row_writes translation unavailable",
                ),
                Place("writes", writes, SchemaCode.ER, "validate" to 2, validator, "row_writes validation unavailable"),
                Place(
                    "a procedure",
                    procedure,
                    SchemaCode.DB,
                    "translate" to 1,
                    translator,
                    "procedure_call translation unavailable",
                ),
                Place(
                    "a procedure",
                    procedure,
                    SchemaCode.DB,
                    "validate" to 1,
                    validator,
                    "procedure_call validation unavailable",
                ),
            )

        for (place in places) {
            "${place.what}, ${place.failing}: a refusal for size is told in its own words" {
                withClue("compile") {
                    Asked(place.schema, place.failing, tooLarge).compile(place.request) shouldBe (place.code to said)
                }
                withClue("run") {
                    Asked(place.schema, place.failing, tooLarge).run(place.request) shouldBe (place.code to said)
                }
            }
        }

        "every other failure keeps its sentence, also one with the same status or the same words" {
            for (other in listOf(
                Status.INTERNAL.withDescription("db1.internal is away"),
                Status.RESOURCE_EXHAUSTED.withDescription("db1.internal has no capacity left"),
                Status.UNKNOWN.withDescription("gRPC message exceeds maximum size 100: 101"),
            )) {
                for (place in places.filter { it.sentence != null }) {
                    withClue("${place.what} ${place.failing} $other") {
                        Asked(place.schema, place.failing, other).compile(place.request) shouldBe
                            (place.code to place.sentence)
                    }
                }
            }
        }
    })

/** Where a question ends: at the [failing]th call to a service, under [code]; [sentence] is what Compile says of it. */
private class Place(
    val what: String,
    val request: RunRequest,
    val schema: SchemaCode,
    val failing: Pair<String, Int>,
    val code: String,
    val sentence: String?,
)

private val NAME: QualifiedName =
    QualifiedName
        .newBuilder()
        .setSchemaCode(SchemaCode.ER)
        .setName("orders")
        .build()

private fun PlanNode.text() = toByteArray().toString(Charsets.ISO_8859_1)

private fun org.tatrman.translate.v1.ParseRequest.plan() = PlanNode.parseFrom(source.toByteArray(Charsets.ISO_8859_1))

private fun request(
    language: Language,
    source: String,
): RunRequest =
    RunRequest
        .newBuilder()
        .setSourceLanguage(language)
        .setSourceSchema(SchemaCode.ER)
        .setSource(source)
        .setContext(PipelineContext.newBuilder().setUserId("writer").setCorrelationId("size-test"))
        .build()
