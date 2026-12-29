// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.query

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.Logged
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.queryRoutes
import org.tatrman.automation.bundle.BundleKind
import org.tatrman.automation.bundle.Checkout
import org.tatrman.automation.bundle.RecipeLoader
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Claim
import org.tatrman.automation.ledger.IllegalRunTransition
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.RunStatus
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.seconds

/** The test resources of services/translate, seen from this module; an input of the test task. */
private const val TRANSLATE = "../translate/src/test/resources"

/** What the caller of `POST /automation/query` reads when it fails. The query service's every message names a host and a schema. */
class QueryRouteTextsSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val token = realm.person()
        val run = UUID.fromString("6f0c2c1e-0000-4000-8000-000000000001")
        val bundle =
            RecipeLoader(AuthorMap(emptyMap())).load(
                Checkout(
                    Path.of("src/test/resources/bundles/hartland"),
                    "master",
                    "0123456789abcdef",
                    "po",
                    "po@example.org",
                ),
                BundleKind.SERVED,
            )
        val outside = "db1.internal:5432 says: relation secret_schema.orders"

        fun refusal(
            code: String,
            text: String = outside,
            place: Pair<Int, Int> = 0 to 0,
            file: String = "",
        ): ResponseMessage =
            ResponseMessage
                .newBuilder()
                .setSeverity(Severity.ERROR)
                .setCode(code)
                .setHumanMessage(text)
                .setLine(place.first)
                .setColumn(place.second)
                .setSourceFile(file)
                .build()

        class Service(
            val compiled: suspend () -> ResponseMessage? = { null },
            val ran: suspend () -> ResponseMessage? = { null },
        ) : QueryRun {
            var asked = 0
            var source = ""

            override suspend fun compile(request: RunRequest): CompileResponse {
                asked++
                source = request.source
                return CompileResponse.newBuilder().apply { compiled()?.let { addMessages(it) } }.build()
            }

            override fun run(request: RunRequest): Flow<ResultBatch> =
                flow { emit(ResultBatch.newBuilder().apply { ran()?.let { addMessages(it) } }.build()) }
        }

        class Reply(
            val status: Int,
            val text: String,
            /** What the ledger was told of the run, once it had one. */
            val kept: List<JsonElement?>,
            val logged: List<String>,
        ) {
            val error = Json.parseToJsonElement(text).jsonObject["error"]!!.jsonObject
            val code = error["code"]!!.jsonPrimitive.content
            val message = error["message"]!!.jsonPrimitive.content
            val detail = error["detail"] as? JsonObject
        }

        fun ask(
            body: String,
            service: QueryRun = Service(),
            routes: Map<String, String> = mapOf("demo/erp_db" to "us-erp"),
            budget: Duration = Duration.ofSeconds(20),
            door: Door? = null,
            unwritten: Exception? = null,
        ): Reply {
            val kept = mutableListOf<JsonElement?>()
            val ledger = mockk<Ledger>()
            every { ledger.claimRun(any()) } returns Claim.Claimed(run, startedAt = Instant.EPOCH)
            every { ledger.finishAdHocRun(any(), any(), any()) } answers {
                kept += thirdArg<JsonElement?>()
                unwritten?.let { throw it }
            }
            val tokens = ServiceTokens(emptyMap(), { error("no token is needed") })
            val step =
                QueryStep(
                    { bundle },
                    door ?: QueryDoor(service, routes, tokens),
                    NoGolem,
                    ledger,
                    tokens,
                    routes.keys,
                    QueryLimits(budget = budget),
                )
            lateinit var reply: Reply
            Logged().use { log ->
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(StatusPages) { installAutomationErrors() }
                        val verifier =
                            JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), TestRealm.ISSUER, TestRealm.AUDIENCE)
                        install(Authentication) { AutomationBearerProvider.register(this, CallerVerifier(verifier)) }
                        routing { authenticate(AUTOMATION_AUTH) { queryRoutes(step, { bundle }, ledger) { false } } }
                    }
                    val response =
                        client.post("/automation/query") {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    reply =
                        Reply(response.status.value, response.bodyAsText(), kept, log.of(QueryStep::class.java))
                }
            }
            return reply
        }

        val statement = """{"statement":"SELECT customer.sk FROM customer"}"""

        fun silent(reply: Reply) {
            for (word in listOf("db1", "5432", "secret_schema")) reply.text shouldNotContain word
        }

        "a statement that is refused is told by its code and the service's sentence" {
            for (code in listOf("validation_failed", "access_denied", "code_nobody_knows")) {
                withClue(code) {
                    val reply = ask(statement, Service(compiled = { refusal(code) }))
                    reply.status shouldBe 400
                    reply.code shouldBe "statement"
                    reply.message shouldBe FailureTexts.of(code)
                    reply.detail.toString() shouldBe """{"code":"$code"}"""
                    silent(reply)
                }
            }
        }

        "a refusal while the query runs is told the same way, and keeps its status" {
            val reply = ask(statement, Service(ran = { refusal("worker_execution_failed") }))
            reply.status shouldBe 502
            reply.code shouldBe "door-refused"
            reply.message shouldBe "worker_execution_failed: the database raised an error"
            reply.detail.toString() shouldBe """{"code":"worker_execution_failed"}"""
            silent(reply)
        }

        "a query service that cannot be reached" {
            val away = Status.UNAVAILABLE.withDescription(outside)
            for (failure in listOf(StatusException(away), StatusRuntimeException(away))) {
                val reply = ask(statement, Service(compiled = { throw failure }))
                reply.status shouldBe 502
                reply.code shouldBe "door-refused"
                reply.message shouldBe "UNAVAILABLE: the query service could not be reached"
                reply.detail.toString() shouldBe """{"code":"UNAVAILABLE"}"""
                silent(reply)
            }
        }

        "no answer in time" {
            val reply = ask(statement, Service(ran = { awaitCancellation() }), budget = Duration.ofMillis(300))
            reply.status shouldBe 502
            reply.code shouldBe "door-refused"
            reply.message shouldBe "deadline-exceeded: no answer came in time"
            reply.detail.toString() shouldBe """{"code":"deadline-exceeded"}"""
        }

        "a code that is no plain word is not repeated" {
            val reply = ask(statement, Service(compiled = { refusal("db1.internal is away") }))
            reply.status shouldBe 400
            reply.message shouldBe "step-broken: an unexpected error ended the step"
            reply.detail.toString() shouldBe """{"code":"step-broken"}"""
            silent(reply)
        }

        "the text from outside is in the log with the run, and the run keeps the code only" {
            val reply = ask(statement, Service(compiled = { refusal("validation_failed") }))
            val line = reply.logged.single()
            line shouldContain outside
            line shouldContain "$run"
            line shouldContain "validation_failed"
            reply.kept.map { "$it" } shouldBe listOf("""{"code":"statement"}""")
        }

        "the end of a failed run that cannot be written has a line of its own, and the caller reads the same" {
            val said = Service(compiled = { refusal("validation_failed") })
            val written = ask(statement, said)
            for ((failure, line) in mapOf(
                SQLException("$outside is lost", "08006") to "java.sql.SQLException sqlstate=08006",
                IllegalStateException(outside) to "java.lang.IllegalStateException sqlstate=(none)",
            )) {
                val reply = ask(statement, said, unwritten = failure)
                reply.text shouldBe written.text
                reply.status shouldBe 400
                reply.logged shouldBe
                    written.logged + "the end of the failed query run $run could not be written: $line"
            }
        }

        "a failed run that the sweep has ended already has no such line" {
            val swept = IllegalRunTransition(run, RunStatus.ABANDONED, RunStatus.FAILED)
            val reply = ask(statement, Service(compiled = { refusal("validation_failed") }), unwritten = swept)
            reply.logged.single() shouldContain "validation_failed"
        }

        "a text of several lines, which can repeat the statement, is one line of the log" {
            val several = "Encountered \"FORM\" at line 1.\r\nWas expecting:\n    \"FROM\"\n12:00:00 WARN made up"
            val line = ask(statement, Service(compiled = { refusal("parse_failed", several) })).logged.single()
            line.lines().size shouldBe 1
            line shouldContain """Encountered "FORM" at line 1. Was expecting: "FROM" 12:00:00 WARN made up"""
        }

        "no character in the text can break its line or change how it reads" {
            // Escape, two of the second control block, the two separators, and one that turns the direction of the text.
            for (sign in listOf(0x1B, 0x85, 0x9B, 0x2028, 0x2029, 0x202E)) {
                withClue(sign.toString(16)) {
                    val text = "near ${Char(sign)}made up"
                    val line = ask(statement, Service(compiled = { refusal("parse_failed", text) })).logged.single()
                    line shouldContain "parse_failed: near made up"
                }
            }
        }

        "the line of a mistake in the caller's statement is given, and never a column" {
            for (code in listOf("validation_failed", "parse_failed", "code_nobody_knows")) {
                val reply = ask(statement, Service(compiled = { refusal(code, place = 1 to 8) }))
                reply.status shouldBe 400
                reply.message shouldBe FailureTexts.of(code)
                reply.detail.toString() shouldBe """{"code":"$code","line":1}"""
                silent(reply)
            }
        }

        "a line that nobody gave is left out" {
            val places = mapOf((0 to 0) to "", (3 to 0) to ""","line":3""", (0 to 7) to "", (-1 to -1) to "")
            for ((place, shown) in places) {
                withClue("$place") {
                    val reply = ask(statement, Service(compiled = { refusal("parse_failed", place = place) }))
                    reply.detail.toString() shouldBe """{"code":"parse_failed"$shown}"""
                }
            }
        }

        "a line in a file is none in the statement" {
            val reply =
                ask(statement, Service(compiled = { refusal("parse_failed", place = 1 to 8, file = "erp/hr.ttrm") }))
            reply.detail.toString() shouldBe """{"code":"parse_failed"}"""
        }

        "a failure that does not refuse the statement has no line" {
            val reply = ask(statement, Service(ran = { refusal("worker_execution_failed", place = 1 to 8) }))
            reply.status shouldBe 502
            reply.detail.toString() shouldBe """{"code":"worker_execution_failed"}"""
        }

        "a named query has no line, since the caller did not write its text" {
            val service = Service(compiled = { refusal("validation_failed", place = 2 to 8) })
            val reply = ask("""{"query":"revenue_per_customer"}""", service)
            service.asked shouldBe 1
            reply.status shouldBe 400
            reply.detail.toString() shouldBe """{"code":"validation_failed"}"""
        }

        // The cases and the lines are those of the translator: StatementLineSpec of services/translate measures them.
        for (case in Json.parseToJsonElement(Path.of("$TRANSLATE/statement-lines.json").readText()).jsonArray) {
            val fields = case.jsonObject
            val line = fields.getValue("line").jsonPrimitive.int
            val told = fields.getValue("told").jsonPrimitive.int
            val given = fields.getValue("given").jsonPrimitive.boolean
            "the line is ${if (given) "given" else "left out"}: ${fields.getValue("what").jsonPrimitive.content}" {
                for (end in listOf("\n", "\r\n", "\r")) {
                    val sent =
                        fields
                            .getValue("statement")
                            .jsonPrimitive.content
                            .replace("\n", end)
                    val body =
                        buildJsonObject {
                            put("statement", sent)
                            putJsonObject("parameters") {
                                for (name in fields.getValue("parameters").jsonArray) {
                                    put(name.jsonPrimitive.content.replace("\n", end), "a")
                                }
                            }
                        }
                    val service = Service(compiled = { refusal("validation_failed", place = told to 8) })
                    val reply = ask(body.toString(), service)
                    service.source shouldBe sent
                    val shown = if (given) ""","line":$line""" else ""
                    reply.detail.toString() shouldBe """{"code":"validation_failed"$shown}"""
                }
            }
        }

        "a statement made to be slow is answered at once" {
            val many = 200_000
            for (part in listOf("{", "\n", " ", "TOP\n", "WITH ", "{ ", "LIMIT ", "TOP ")) {
                for (start in listOf("TOP", "WITH", "{")) {
                    val body = buildJsonObject { put("statement", "SELECT $start" + part.repeat(many)) }
                    val service = Service(compiled = { refusal("parse_failed", place = 1 to 1) })
                    withTimeout(10.seconds) { ask(body.toString(), service) }.status shouldBe 400
                }
            }
        }

        "only a number can come with the code, whatever the door says" {
            fun door(detail: String) =
                object : Door {
                    override suspend fun read(read: DoorRead): ReadResult = error("not asked")

                    override suspend fun query(query: DoorQuery): QueryAnswer =
                        throw AutomationException(ErrorCode.STATEMENT, outside, Json.parseToJsonElement(detail))
                }
            val texts = """{"code":"parse_failed","line":"db1.internal","column":8,"hint":"secret_schema"}"""
            val reply = ask(statement, door = door(texts))
            reply.detail.toString() shouldBe """{"code":"parse_failed"}"""
            silent(reply)
        }

        "a request without a storage does not hear which ones there are" {
            val service = Service()
            val two = mapOf("demo/erp_db" to "us-erp", "demo/hr_db" to "us-hr", "demo/automation_db" to "us-automation")
            val several = ask(statement, service, two)
            several.status shouldBe 400
            several.code shouldBe "bad-request"
            several.message shouldBe "name a storage: world demo has more than one"
            val none = ask(statement, service, mapOf("demo/automation_db" to "us-automation"))
            none.status shouldBe 400
            none.message shouldBe "name a storage: world demo has none that is read without its name"
            for (reply in listOf(several, none)) {
                for (word in listOf("erp", "hr_db", "automation")) reply.text shouldNotContain word
            }
            service.asked shouldBe 0
        }

        "an unknown storage has a code and its sentence" {
            val reply = ask("""{"statement":"SELECT 1","storage":"hr_db"}""")
            reply.status shouldBe 502
            reply.code shouldBe "door-refused"
            reply.message shouldBe "storage-unmapped: it is not set up which storage this call goes to"
            reply.detail.toString() shouldBe """{"code":"storage-unmapped"}"""
            reply.text shouldNotContain "erp"
        }

        "what the service itself says of the request stays whole, and nothing is logged of it" {
            val own =
                mapOf(
                    """{"statement":"SELECT 1","asOf":"2026-11-02"}""" to
                        "a query reads the current data; asOf is not supported",
                    """{"statement":"SELECT 1","deployment":"no-such"}""" to "no deployment no-such is served",
                    """{"statement":"SELECT 1","world":"no-such"}""" to "no world no-such is served",
                    """{"statement":"SELECT 1","limit":0}""" to "limit must be in 1..10000",
                    """{"statement":" "}""" to "the statement is empty",
                    """{"statement":"SELECT {x}","parameters":{"x":[1]}}""" to "parameter x is not a scalar",
                    """{"query":"no_such"}""" to "no query no_such is served",
                    """{"golem":{"agent":"a","question":"q"}}""" to "no Golem (iris-bff) is configured",
                )
            for ((body, message) in own) {
                withClue(body) {
                    val reply = ask(body)
                    reply.message shouldBe message
                    reply.logged.shouldBeEmpty()
                }
            }
        }

        "a mistake in the statement has a sentence of its own" {
            val sentences =
                mapOf(
                    "parse_failed" to "the statement could not be read as SQL",
                    "validation_failed" to
                        "the statement does not fit the model: a name in it is unknown there, or a type does not fit",
                    "parameter_unknown" to "the statement has a parameter that was not given",
                    "parameter_in_string_literal" to "a parameter stands inside a quoted text of the statement",
                    "parameter_unbound" to "a parameter of the statement has no value",
                    "rel_conversion_failed" to
                        "the statement fits the model, but an expression or a value in it could not be converted",
                    "join_unconditioned" to "a join in the statement has no condition, and the model gives none",
                    "parse_pipeline_failed" to "the statement could not be translated",
                    "translator_rejected" to "the statement could not be translated",
                    "unknown_world" to "the query service does not serve the world this call goes to",
                )
            for ((code, sentence) in sentences) {
                withClue(code) {
                    ask(statement, Service(compiled = { refusal(code) })).message shouldBe "$code: $sentence"
                }
            }
        }
    })
