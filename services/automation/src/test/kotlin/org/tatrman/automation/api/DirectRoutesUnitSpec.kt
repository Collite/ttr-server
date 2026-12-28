// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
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
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.workflow.DirectRuns
import org.tatrman.automation.workflow.RunView
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.util.UUID

/** Who reaches a direct call, and what is answered; the calls themselves are a stand-in. */
class DirectRoutesUnitSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val run = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val asked = mutableListOf<String>()
        val refused = mutableListOf<String>()
        beforeEach {
            asked.clear()
            refused.clear()
        }

        class Calls(
            private val result: String?,
        ) : DirectRuns {
            override fun call(
                caller: Caller,
                operation: String,
                body: String,
            ) = RunView(run, null).also { asked += "call ${caller.principal} $operation $body" }

            override fun raw(
                caller: Caller,
                body: String,
            ) = RunView(run, null).also { asked += "raw ${caller.principal} $body" }

            override fun refused(
                caller: Caller,
                path: String,
                code: String,
            ) {
                refused += "${caller.principal} $path $code"
            }

            override suspend fun ended(run: RunView): RunView {
                asked += "ended"
                return run.copy(result = result?.let { Json.parseToJsonElement(it).jsonObject })
            }
        }

        fun api(
            result: String? = null,
            audience: String? = TestRealm.AUDIENCE,
            raw: Boolean = true,
            paused: Boolean = false,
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
                routing { authenticate(AUTOMATION_AUTH) { directRoutes(Calls(result), audience, raw) { paused } } }
            }
            block()
        }

        fun token(
            vararg own: String,
            of: String = TestRealm.AUDIENCE,
            realmRoles: List<String> = emptyList(),
        ) = realm.service("chat", realmRoles, clientRoles = mapOf(of to own.toList()))

        suspend fun ApplicationTestBuilder.ask(
            path: String,
            token: String?,
            prefer: String? = null,
        ): HttpResponse =
            client.post(path) {
                token?.let { bearerAuth(it) }
                prefer?.let { header("Prefer", it) }
            }

        suspend fun HttpResponse.code() =
            Json
                .parseToJsonElement(bodyAsText())
                .jsonObject
                .getValue("error")
                .jsonObject["code"]
                .toString()
                .trim('"')

        val paths = mapOf(CALL to "guarded-write", RAW to "raw-write")

        "each route is opened by its own role of the service's client only" {
            api {
                for ((path, own) in paths) {
                    val other = paths.values.single { it != own }
                    for ((what, token) in mapOf(
                        "none" to token(),
                        "the other's" to token(other),
                        "a realm role" to token(realmRoles = listOf(own)),
                        "another client's" to token(own, of = "studio"),
                    )) {
                        withClue("$path: $what") {
                            val answer = ask(path, token)
                            answer.status shouldBe HttpStatusCode.Forbidden
                            answer.code() shouldBe "identity"
                        }
                    }
                }
                asked shouldBe emptyList()
                // Each of the four tries at each route, and no call that was let in.
                refused.groupingBy { it }.eachCount() shouldBe paths.keys.associate { "chat $it identity" to 4 }
                refused.clear()
                ask(CALL, token("guarded-write")).status shouldBe HttpStatusCode.Accepted
                ask(RAW, token("raw-write")).status shouldBe HttpStatusCode.Accepted
                refused shouldBe emptyList()
                asked shouldContainExactly listOf("call chat note_block ", "ended", "raw chat ", "ended")
            }
        }

        "without the service's own client nobody holds a role" {
            api(audience = null) {
                for ((path, own) in paths) ask(path, token(own)).status shouldBe HttpStatusCode.Forbidden
                asked shouldBe emptyList()
                refused shouldContainExactly paths.keys.map { "chat $it identity" }
            }
        }

        "the start says that nobody holds a role, and only then" {
            directCallsClosed(null) shouldBe
                "auth.audience is not set, so nobody holds guarded-write or raw-write: every direct call is answered 403"
            directCallsClosed("automation") shouldBe null
        }

        "the raw route can be switched off alone" {
            api(raw = false) {
                ask(RAW, token("raw-write")).status shouldBe HttpStatusCode.NotFound
                ask(CALL, token("guarded-write")).status shouldBe HttpStatusCode.Accepted
            }
        }

        "a paused service refuses both before the token is read" {
            api(paused = true) {
                for ((path, own) in paths) {
                    for (token in listOf(null, "none", token(own))) {
                        val answer = ask(path, token)
                        answer.status shouldBe HttpStatusCode.ServiceUnavailable
                        answer.code() shouldBe "paused"
                        answer.headers[HttpHeaders.RetryAfter] shouldBe "30"
                    }
                }
                asked shouldBe emptyList()
            }
        }

        "what has ended is answered with its effect, and its numbers as they were written" {
            val effect =
                """{"step": "call", "operation": "note_block", "effect": "done_confirmed", "amount": 1200.10}"""
            api("""{"runId": "$run", "status": "done", "effects": [$effect]}""") {
                val answer = ask(CALL, token("guarded-write"))
                answer.status shouldBe HttpStatusCode.OK
                answer.bodyAsText() shouldBe
                    """{"runId":"$run","status":"done","effect":{"effect":"done_confirmed","amount":1200.10}}"""
            }
        }

        "a step that was never entered has no effect to tell" {
            api("""{"runId": "$run", "status": "failed", "effects": []}""") {
                ask(RAW, token("raw-write")).bodyAsText() shouldBe """{"runId":"$run","status":"failed"}"""
            }
        }

        "what has not ended, or is not waited for, is read at its own address" {
            val done = """{"runId": "$run", "status": "done", "effects": []}"""
            for ((result, prefer, waits) in listOf(
                Triple(null, null, true),
                Triple(done, "respond-async", false),
                Triple(done, "wait=5, Respond-Async; x=1", false),
                Triple(done, "wait=5", true),
            )) {
                withClue("$prefer") {
                    asked.clear()
                    api(result) {
                        val answer = ask(RAW, token("raw-write"), prefer)
                        ("ended" in asked) shouldBe waits
                        if (result == null || !waits) {
                            answer.status shouldBe HttpStatusCode.Accepted
                            answer.bodyAsText() shouldBe """{"runId":"$run"}"""
                            answer.headers[HttpHeaders.Location] shouldBe "/automation/requests/$run"
                        } else {
                            answer.status shouldBe HttpStatusCode.OK
                        }
                    }
                }
            }
        }
    })

private const val CALL = "/automation/operations/note_block/call"
private const val RAW = "/automation/raw/procedure"
