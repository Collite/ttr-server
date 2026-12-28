// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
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
        ): String {
            var answer = ""
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) { installAutomationErrors() }
                    install(Authentication) {
                        val keys = HttpJwksKeySource(realm.jwksUrl)
                        val verifier = CallerVerifier(JwksBearerVerifier(keys, issuer = TestRealm.ISSUER))
                        AutomationBearerProvider.register(this, verifier)
                    }
                    routing { authenticate(AUTOMATION_AUTH) { whyRoutes(why, ProtocolRecorder(ledger), setOf("ops")) } }
                }
                val got =
                    client.get("/automation/runs/$of/steps/decide/why") {
                        bearerAuth(token)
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

        "without the role neither is asked, and a run that is not there is answered the same" {
            ask(token = realm.person("maya", listOf("other"))) shouldBe "403 \"identity\""
            verify { listOf(ledger, why) wasNot Called }
            val unknown = UUID.randomUUID()
            every { ledger.isProtocolGetExpired(unknown) } throws NoSuchRun(unknown)
            ask(unknown) shouldBe "403 \"identity\""
            verify { why wasNot Called }
        }
    })
