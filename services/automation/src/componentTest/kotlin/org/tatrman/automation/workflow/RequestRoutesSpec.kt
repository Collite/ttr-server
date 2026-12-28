// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.workflow.WorkflowRig.Companion.rig
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** The request API over HTTP with verified tokens, a real PostgreSQL and the real engine; the steps are stand-ins. */
class RequestRoutesSpec :
    StringSpec({
        val realm = TestRealm()
        val client = realm.service("demo-client")
        val other = realm.service("other-client")
        afterSpec { realm.close() }

        fun api(
            workflows: Workflows,
            block: suspend ApplicationTestBuilder.(WorkflowRig) -> Unit,
        ) = rig(workflows) { rig ->
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(Authentication) {
                        AutomationBearerProvider.register(
                            this,
                            CallerVerifier(
                                JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER),
                            ),
                        )
                    }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    routing { authenticate(AUTOMATION_AUTH) { requestRoutes(rig.runs) { false } } }
                }
                block(rig)
            }
        }

        suspend fun ApplicationTestBuilder.request(
            body: String,
            token: String = client,
        ): HttpResponse =
            this.client.post("/automation/requests") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(body)
            }

        suspend fun ApplicationTestBuilder.read(
            location: String,
            token: String = client,
        ): HttpResponse = this.client.get(location) { bearerAuth(token) }

        suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        suspend fun HttpResponse.error(): String = json().getValue("error").jsonObject.text("code")

        fun body(
            id: String,
            key: String = """{"order": 44442, "block": "b-1"}""",
            more: String = "",
        ) = """{"workflow": "$WORKFLOW", "key": $key, "requestId": "$id"$more}"""

        fun steps(gate: CountDownLatch) =
            StandIns(
                linkedMapOf(
                    "read_type" to read(),
                    "release" to
                        write {
                            gate.await()
                            StepAnswer.Done()
                        },
                    "read_tail" to read(),
                ),
            )

        "a request is acknowledged with 202 and a Location, reads as running, and ends sealed" {
            val gate = CountDownLatch(1)
            api(steps(gate)) { rig ->
                val accepted = request(body("r-1"))
                accepted.status shouldBe HttpStatusCode.Accepted
                val run = accepted.json().text("runId")
                val location = accepted.headers[HttpHeaders.Location]
                location shouldBe "/automation/requests/$run"
                accepted.json() shouldBe Json.parseToJsonElement("""{"runId": "$run", "status": "running"}""")

                val running = read(location!!)
                running.status shouldBe HttpStatusCode.OK
                running.json() shouldBe accepted.json()

                gate.countDown()
                rig.sealed(UUID.fromString(run))
                val result = read(location).json()
                result.text("schema") shouldBe "result/v1"
                result.text("status") shouldBe "done"
                result.text("requestId") shouldBe "r-1"
                result.text("workflow") shouldBe WORKFLOW
                result["key"] shouldBe Json.parseToJsonElement("""{"order": 44442, "block": "b-1"}""")
                result["failure"] shouldBe JsonNull
                result["effects"] shouldBe
                    Json.parseToJsonElement(
                        """[{"step": "release", "operation": "demo.orders.release", "effect": "done_confirmed"}]""",
                    )
            }
        }

        "the same id and content is the same run: 202 while it runs, 200 with the result when it is sealed" {
            val gate = CountDownLatch(1)
            api(steps(gate)) { rig ->
                val run = request(body("r-1")).json().text("runId")
                // Names in another order and another spelling of the number; the origin is not part of the content.
                val again = request(body("r-1", """{"block": "b-1", "order": 4.4442e4}""", """, "origin": "retry" """))
                again.status shouldBe HttpStatusCode.Accepted
                again.json().text("runId") shouldBe run
                gate.countDown()
                val result = rig.sealed(UUID.fromString(run))
                val sealed = request(body("r-1"))
                sealed.status shouldBe HttpStatusCode.OK
                sealed.json() shouldBe result
                rig.rows("SELECT count(*) FROM automation.runs") { it.getInt(1) } shouldBe listOf(1)
            }
        }

        "another content under a known id is refused, also after the run has failed" {
            api(StandIns(mapOf("read_type" to read { StepAnswer.Failed("no such order", FailureCode.OWN) }))) { rig ->
                val run = request(body("r-1")).json().text("runId")
                rig.sealed(UUID.fromString(run)).text("status") shouldBe "failed"
                val conflict = request(body("r-1", """{"order": 44443, "block": "b-1"}"""))
                conflict.status shouldBe HttpStatusCode.Conflict
                conflict.error() shouldBe "request_id_conflict"
                // A failed run does not free its id: another try is a new request.
                request(body("r-1")).status shouldBe HttpStatusCode.OK
            }
        }

        "an unknown workflow is refused and creates nothing" {
            for (workflows in listOf(steps(CountDownLatch(0)), Served())) {
                api(workflows) { rig ->
                    for (name in listOf("\"workflow\": \"demo.orders.other\"", "\"recipe\": \"$WORKFLOW\"")) {
                        val refused = request("""{$name, "key": {}, "requestId": "r-1"}""")
                        refused.status shouldBe HttpStatusCode.NotFound
                        refused.error() shouldBe "workflow_unknown"
                    }
                    rig.rows("SELECT count(*) FROM automation.runs") { it.getInt(1) } shouldBe listOf(0)
                    rig.rows("SELECT count(*) FROM engine.act_ru_execution") { it.getInt(1) } shouldBe listOf(0)
                }
            }
        }

        "a run is its client's: another client neither reads it nor shares its request ids" {
            api(steps(CountDownLatch(0))) { rig ->
                val run = request(body("r-1")).json().text("runId")
                val theirs = request(body("r-1"), other)
                theirs.status shouldBe HttpStatusCode.Accepted
                theirs.json().text("runId") shouldNotBe run
                for (id in listOf(run, UUID.randomUUID().toString(), "1-1-1-1-1", "x")) {
                    val unknown = read("/automation/requests/$id", other)
                    unknown.status shouldBe HttpStatusCode.NotFound
                    unknown.error() shouldBe "request_unknown"
                }
                val anonymous = realm.person()
                request(body("r-2"), anonymous).error() shouldBe "client_unknown"
                this.client.get("/automation/requests/$run").status shouldBe HttpStatusCode.Unauthorized
                rig.sealed(UUID.fromString(run))
            }
        }

        "twenty requests with one id at once make one run" {
            api(steps(CountDownLatch(0))) { rig ->
                val answers =
                    coroutineScope { List(20) { async(Dispatchers.IO) { request(body("r-1")) } }.awaitAll() }
                answers.map { it.json().text("runId") }.toSet().size shouldBe 1
                rig.rows("SELECT count(*) FROM automation.runs") { it.getInt(1) } shouldBe listOf(1)
                rig
                    .sealed(
                        UUID.fromString(answers.first().json().text("runId")),
                    ).getValue("effects")
                    .jsonArray.size shouldBe
                    1
            }
        }

        "every spelling of a number that JSON has is accepted" {
            api(steps(CountDownLatch(0))) {
                listOf("1e0", "-0", "1.0", "true", "null").forEachIndexed { i, value ->
                    request(body("r$i", """{"order": $value}""")).status shouldBe HttpStatusCode.Accepted
                }
            }
        }

        "a body no workflow could take, or the ledger could not store, is refused with 400" {
            api(steps(CountDownLatch(0))) { rig ->
                val nul = "\\" + "u0000"
                for (bad in listOf(
                    """{"workflow": "$WORKFLOW", "requestId": "r"}""",
                    """{"key": {}, "requestId": "r"}""",
                    """{"workflow": "a", "recipe": "a", "key": {}, "requestId": "r"}""",
                    body(" "),
                    body("r".repeat(201)),
                    body("r", more = """, "origin": "${"o".repeat(501)}" """),
                    body("r$nul"),
                    body("r", """{"a": ["$nul"]}"""),
                    body("r", """{"order": 1e150000}"""),
                    body("r", """{"order": TRUE}"""),
                    body("r", """{"order": True}"""),
                    body("r", """{"order": 01}"""),
                    body("r", """{"order": +1}"""),
                    body("r", """{"order": .5}"""),
                    body("r", """{"order": 1.}"""),
                    body("r", "[1]"),
                )) {
                    val refused = request(bad)
                    refused.status shouldBe HttpStatusCode.BadRequest
                    refused.error() shouldBe "bad-request"
                }
                rig.rows("SELECT count(*) FROM automation.runs") { it.getInt(1) } shouldBe listOf(0)
            }
        }
    })
