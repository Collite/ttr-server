// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import org.tatrman.automation.bundle.PreviewPerson
import java.time.Instant
import io.ktor.client.request.header
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLPathPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.Called
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.NoSuchRun
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.workflow.WhyNot
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.util.UUID

/** What the route asks, and in which order: the right to read, the protocol's window, and only then the decision. */
class WhyRoutesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val operator = realm.person("olga", listOf("ops"))
        val run = UUID.randomUUID()
        val key = """{"block_id": 1}"""
        val served = servedWith(CHAT)
        val ledger = mockk<Ledger>()
        val why = mockk<WhyNot>()
        beforeEach {
            clearMocks(ledger, why)
            every { ledger.isProtocolGetExpired(run) } returns false
            every { why.of(run, "decide", key) } returns JsonObject(emptyMap())
        }

        /** What the last answer was, as it was sent. */
        var sent = ""

        /** The status, and the code of an error. */
        fun ask(
            of: UUID = run,
            token: String = operator,
            user: String? = null,
            step: String = "decide",
        ): String {
            var answer = ""
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    val keys = HttpJwksKeySource(realm.jwksUrl)
                    val verifier = CallerVerifier(JwksBearerVerifier(keys, issuer = TestRealm.ISSUER))
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    routing {
                        authenticate(AUTOMATION_AUTH) {
                            val readers = DecisionReaders(setOf("ops"), RoleGate({ served }, verifier))
                            whyRoutes(why, ProtocolRecorder(ledger), readers)
                        }
                    }
                }
                val got =
                    client.get("/automation/runs/$of/steps/${step.encodeURLPathPart()}/why") {
                        bearerAuth(token)
                        user?.let { header(ON_BEHALF_OF, it) }
                        parameter("key", key)
                    }
                sent = got.bodyAsText()
                val error = Json.parseToJsonElement(sent).jsonObject["error"]
                answer = "${got.status.value} ${error?.jsonObject?.get("code") ?: ""}".trim()
            }
            return answer
        }

        "inside the protocol's window the decision is explained" {
            ask() shouldBe "200"
            verifyOrder {
                ledger.isProtocolGetExpired(run)
                why.of(run, "decide", key)
            }
        }

        "a step in a round of a loop is asked for by its whole path" {
            val path = "per_block[2]/lines/seen/verdicts"
            every { why.of(run, path, key) } returns JsonObject(emptyMap())
            ask(step = path) shouldBe "200"
            verify { why.of(run, path, key) }
        }

        "a decimal has every digit it has in the result" {
            val body =
                """{"key":{"amount":1234567890123456789012.34},"decisions":[{"values":{"owed":1.50,"limit":100.00}}]}"""
            every { why.of(run, "decide", key) } returns Json.parseToJsonElement(body).jsonObject
            ask() shouldBe "200"
            sent shouldBe body
        }

        "outside of it nothing is, and the decision is not looked up" {
            every { ledger.isProtocolGetExpired(run) } returns true
            ask() shouldBe "410 \"protocol-expired\""
            verify { why wasNot Called }
        }

        "the person of a trial reads it with their own token, and anybody else as if there were no run" {
            val chat = realm.service("chat", listOf("other"))
            val maya = realm.person("maya", listOf("other"))
            every { why.isTrialOf(any(), any(), any()) } returns false
            every { why.isTrialOf(run, "chat", PreviewPerson(TestRealm.ISSUER, "sub-maya")) } returns true
            ask(token = chat, user = maya) shouldBe "200"
            every { ledger.isProtocolGetExpired(run) } returns true
            ask(token = chat, user = maya) shouldBe "410 \"protocol-expired\""

            clearMocks(ledger)
            val strangers =
                listOf(
                    Triple(run, chat, realm.person("karel", listOf("other"))),
                    Triple(UUID.randomUUID(), chat, maya),
                )
            strangers
                .map { (of, token, user) -> ask(of, token, user) to sent }
                .distinct()
                .map { it.first } shouldBe listOf("404 \"request_unknown\"")
            val old = realm.person("maya", expiresAt = Instant.now().minusSeconds(600))
            listOf(run, UUID.randomUUID()).map { ask(it, chat, old) to sent }.distinct().map { it.first } shouldBe
                listOf("401 \"unauthenticated\"")
            ask(token = chat) shouldBe "403 \"identity\""
            // The role of who asks for somebody else does not count, and who may not ask for anybody is told so.
            ask(token = realm.service("chat", listOf("ops")), user = maya, of = UUID.randomUUID()) shouldBe
                "404 \"request_unknown\""
            ask(token = chat, user = realm.service("chat")) shouldBe "403 \"user_not_allowed\""
            ask(token = realm.service("shy", listOf("ops")), user = maya) shouldBe "403 \"client_unknown\""
            verify { ledger wasNot Called }
        }

        "without the role neither is asked, and a run that is not there is answered the same" {
            ask(token = realm.person("maya", listOf("other"))) shouldBe "403 \"identity\""
            verify { listOf(ledger, why) wasNot Called }
            val unknown = UUID.randomUUID()
            every { ledger.isProtocolGetExpired(unknown) } throws NoSuchRun(unknown)
            ask(unknown) shouldBe "403 \"identity\""
            verify { why wasNot Called }
        }
    })
