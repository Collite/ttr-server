// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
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
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.Pause
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.lang.reflect.Proxy
import javax.sql.DataSource

/** Who may switch the pause, what a change must say, and which calls a paused service refuses. No ledger is asked. */
class PauseRoutesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val nowhere =
            Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, _, _ ->
                error("the ledger was asked")
            } as DataSource

        fun api(
            roles: Set<String> = setOf("pausers"),
            paused: Boolean = true,
            draining: Boolean = false,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                install(Authentication) {
                    AutomationBearerProvider.register(
                        this,
                        CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER)),
                    )
                }
                install(StatusPages) {
                    installAutomationErrors()
                    installRequestErrors()
                }
                refusingWhile { draining }
                routing {
                    authenticate(AUTOMATION_AUTH) {
                        post("/automation/requests") { call.respondText("taken") }.refusedWhilePaused { paused }
                        get("/automation/requests/{runId}") { call.respondText("read") }
                        post("/automation/requests/{runId}/cancel") { call.respondText("cancelled") }
                        pauseRoutes(Pause(nowhere), roles)
                    }
                }
            }
            block()
        }

        suspend fun HttpResponse.refusal() = Triple(status, headers["Retry-After"], "\"paused\"" in bodyAsText())

        val refused = Triple(HttpStatusCode.ServiceUnavailable, "30", true)

        "a paused service refuses a request before its token is read, however its path is written" {
            api {
                for (path in listOf("/automation/requests", "/automation/%72equests", "/automation/requests?a=1")) {
                    withClue(path) {
                        client.post(path).refusal() shouldBe refused
                        client.post(path) { bearerAuth("not a token") }.refusal() shouldBe refused
                        client.post(path) { bearerAuth(realm.service()) }.refusal() shouldBe refused
                    }
                }
            }
            api(paused = false) {
                client.post("/automation/requests").status shouldBe HttpStatusCode.Unauthorized
                client.post("/automation/requests") { bearerAuth(realm.service()) }.bodyAsText() shouldBe "taken"
            }
        }

        "it answers the reads of a request, and what else lies under its path" {
            api {
                client.get("/automation/requests/1") { bearerAuth(realm.service()) }.bodyAsText() shouldBe "read"
                client.post("/automation/requests/1/cancel") { bearerAuth(realm.service()) }.bodyAsText() shouldBe
                    "cancelled"
            }
        }

        "a replica that is stopping says so first" {
            api(draining = true) {
                for (path in listOf("/automation/requests", "/automation/requests/1/cancel")) {
                    client.post(path).bodyAsText() shouldContain "\"draining\""
                }
            }
        }

        "without a role that may pause, and with no such role named, both routes are refused" {
            for (roles in listOf(setOf("pausers"), emptySet())) {
                api(roles) {
                    val token = realm.person(roles = listOf("ops"))
                    for (answer in listOf(
                        client.get("/automation/pause") { bearerAuth(token) },
                        client.put("/automation/pause") {
                            bearerAuth(token)
                            setBody("""{"paused": true}""")
                        },
                    )) {
                        answer.status shouldBe HttpStatusCode.Forbidden
                        answer.bodyAsText() shouldContain "\"identity\""
                    }
                    client.get("/automation/pause").status shouldBe HttpStatusCode.Unauthorized
                }
            }
        }

        "a change that does not say what it wants is a bad request" {
            val unstorable =
                buildJsonObject {
                    put("paused", true)
                    put("reason", "a${0.toChar()}b")
                }
            api {
                for (body in listOf(
                    "",
                    "[]",
                    "{}",
                    """{"paused": "true"}""",
                    """{"paused": null}""",
                    """{"paused": 1}""",
                    """{"paused": true, "reason": 7}""",
                    """{"paused": true, "reason": "${"x".repeat(501)}"}""",
                    "$unstorable",
                )) {
                    val answer =
                        client.put("/automation/pause") {
                            bearerAuth(realm.person(roles = listOf("pausers")))
                            setBody(body)
                        }
                    withClue(body) {
                        answer.status shouldBe HttpStatusCode.BadRequest
                        answer.bodyAsText() shouldContain "\"bad-request\""
                    }
                }
            }
        }
    })
