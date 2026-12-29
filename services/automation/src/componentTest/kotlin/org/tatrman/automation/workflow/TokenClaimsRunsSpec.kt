// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.ON_BEHALF_OF
import org.tatrman.automation.api.directRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.row

/** A run's caller and user, by what their tokens hold. */
class TokenClaimsRunsSpec :
    StringSpec({
        lateinit var runs: ProcedureRuns
        beforeEach {
            WorkflowRig.reset()
            runs = ProcedureRuns()
        }
        afterEach { runs.close() }

        val desk = listOf(ProcedureRuns.DESK)
        val roles = mapOf(TestRealm.AUDIENCE to listOf("guarded-write"))

        fun client(
            username: String? = "service-account-chat",
            claim: String? = "chat",
        ) = runs.realm.service("chat", desk, clientRoles = roles, username = username, claim = claim)

        fun ada() = runs.realm.person("ada", desk, clientId = "chat", clientRoles = roles, claim = "chat")

        fun api(block: suspend ApplicationTestBuilder.(BundleReplica) -> Unit) =
            runs.served { r ->
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(Authentication) { AutomationBearerProvider.register(this, runs.verifier) }
                        install(StatusPages) {
                            installAutomationErrors()
                            installRequestErrors()
                        }
                        routing {
                            authenticate(AUTOMATION_AUTH) {
                                directRoutes(runs.direct(r), TestRealm.AUDIENCE, true, r.rig.pause::holds)
                                requestRoutes(r.rig.runs, r.rig.pause::holds)
                            }
                        }
                    }
                    block(r)
                }
            }

        suspend fun ApplicationTestBuilder.call(
            token: String,
            id: String = "r-1",
        ) = post(
            token,
            "/automation/operations/release_order_block/call",
            """{"args": {"block_id": 7}, "requestId": "$id"}""",
        )

        suspend fun ApplicationTestBuilder.request(
            token: String,
            user: String,
        ) = post(
            token,
            "/automation/requests",
            """{"workflow": "write_release", "deployment": "release_for_user", "requestId": "w-1", "key": {"block": 7}}""",
            user,
        )

        suspend fun HttpResponse.code() =
            (Json.parseToJsonElement(bodyAsText()).jsonObject["error"] as? JsonObject)?.text("code")

        fun BundleReplica.callers() =
            rig.rows("SELECT caller_principal FROM automation.runs ORDER BY started_at") { it.getString(1) }

        "a person's user name with a client id: a person" {
            runs.query.answers(row(0))
            api { r ->
                call(ada()).status shouldBe HttpStatusCode.OK
                r.callers() shouldContainExactly listOf("ada")
                runs.query.sent
                    .single()
                    .user shouldBe "ada"
                val same = call(client())
                same.status to same.code() shouldBe (HttpStatusCode.Conflict to "request_id_conflict")
            }
        }

        "a client id with the user name of its service account: the client" {
            runs.query.answers(row(0))
            api { r ->
                call(client()).status shouldBe HttpStatusCode.OK
                r.callers() shouldContainExactly listOf("chat")
                runs.query.sent
                    .single()
                    .user shouldBe "chat"
            }
        }

        "a person's user name with a client id, as the user's token: a person" {
            runs.query.answers(row(0))
            api { r ->
                val answer = request(client(), ada())
                withClue(answer.bodyAsText()) { answer.status shouldBe HttpStatusCode.Accepted }
                r.rig.rows("SELECT user_principal FROM automation.runs") { it.getString(1) } shouldBe listOf("ada")
            }
        }

        "a user name and a client id that do not fit together, or one of them missing: refused" {
            api { r ->
                for (token in listOf(client(claim = null), client(claim = "portal"), client(username = null))) {
                    for (answer in listOf(call(token), request(token, ada()), request(client(), token))) {
                        answer.status to answer.code() shouldBe (HttpStatusCode.Unauthorized to "unauthenticated")
                    }
                }
                r.callers() shouldBe emptyList()
                runs.query.asked shouldBe emptyList()
            }
        }
    })

private suspend fun ApplicationTestBuilder.post(
    token: String,
    path: String,
    body: String,
    user: String? = null,
): HttpResponse =
    client.post(path) {
        bearerAuth(token)
        user?.let { header(ON_BEHALF_OF, it) }
        setBody(body)
    }
