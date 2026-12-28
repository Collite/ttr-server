// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.protocol

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.util.toMap
import io.mockk.*
import kotlinx.serialization.json.*
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.protocolRoutes
import org.tatrman.automation.identity.*
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.NoSuchRun
import org.tatrman.automation.ledger.ProtocolSection
import org.tatrman.automation.runner.BoundValue
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class ProtocolRoutesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val id = UUID.randomUUID()
        val token = realm.person(username = "operator", roles = listOf("ops"))
        val starter = realm.person()
        val document =
            ProtocolDocument(
                id.toString(),
                ProtocolSection.entries.associate { section ->
                    section.wire to
                        if (section == ProtocolSection.AUTOMATION) {
                            listOf(
                                ProtocolEntry(1, "2026-10-23T12:00:00Z", buildJsonObject { put("event", "opened") }),
                            )
                        } else {
                            emptyList()
                        }
                },
            )
        val workflow = UUID.randomUUID()
        val ofWorkflow =
            ProtocolDocument(
                workflow.toString(),
                mapOf(
                    "request" to
                        listOf(ProtocolEntry(1, "2026-10-23T12:00:00Z", buildJsonObject { put("client", "shop") })),
                    "cancel" to emptyList(),
                ),
                "protocol/v2",
            )
        val ledger = mockk<Ledger>()
        beforeEach {
            clearMocks(ledger)
            every { ledger.isProtocolGetExpired(any()) } answers {
                if (firstArg<UUID>() !in setOf(id, workflow)) throw NoSuchRun(firstArg())
                false
            }
            every { ledger.readProtocol(any()) } answers {
                when (firstArg<UUID>()) {
                    id -> document
                    workflow -> ofWorkflow
                    else -> throw NoSuchRun(firstArg())
                }
            }
        }

        suspend fun api(
            roles: Set<String> = setOf("ops"),
            block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                install(StatusPages) { installAutomationErrors() }
                install(Authentication) {
                    AutomationBearerProvider.register(
                        this,
                        CallerVerifier(
                            JwksBearerVerifier(
                                HttpJwksKeySource(realm.jwksUrl),
                                TestRealm.ISSUER,
                                TestRealm.AUDIENCE,
                            ),
                        ),
                    )
                }
                routing { authenticate(AUTOMATION_AUTH) { protocolRoutes(ProtocolRecorder(ledger), roles) } }
            }
            block()
        }

        "the authenticated reader serializes protocol/v1 and all nine ordered sections without an execution session" {
            repeat(2) {
                // A fresh Ktor application/recorder reads the same durable evidence after restart.
                api {
                    val response = client.get("/automation/runs/$id/protocol") { bearerAuth(token) }
                    response.status shouldBe HttpStatusCode.OK
                    val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                    body["schema"] shouldBe JsonPrimitive("protocol/v1")
                    body["sections"]!!.jsonObject.keys.toList() shouldBe ProtocolSection.entries.map { it.wire }
                    body["sections"]!!.jsonObject["receipts"] shouldBe JsonArray(emptyList())
                    response.bodyAsText().contains(token) shouldBe false
                }
            }
            verify(exactly = 2) { ledger.isProtocolGetExpired(id) }
            verify(exactly = 2) { ledger.readProtocol(id) }
            confirmVerified(ledger)
        }

        "verification and UUID validation happen before any ledger read" {
            api {
                client.get("/automation/runs/$id/protocol").status shouldBe HttpStatusCode.Unauthorized
                client.get("/automation/runs/not-a-uuid/protocol") { bearerAuth(token) }.status shouldBe
                    HttpStatusCode.BadRequest
            }
            verify { ledger wasNot Called }
        }

        "everybody without the role gets one answer, asked before the run is looked up" {
            api {
                val hidden = mutableListOf<String>()
                val headers = mutableListOf<Map<String, List<String>>>()
                for (bearer in listOf(starter, realm.person(username = "other"), realm.service("starter"))) {
                    for (run in listOf(id, workflow, UUID.randomUUID())) {
                        for (query in listOf("", "?render=raw", "?render=pt", "?render=unknown")) {
                            val response = client.get("/automation/runs/$run/protocol$query") { bearerAuth(bearer) }
                            response.status shouldBe HttpStatusCode.Forbidden
                            hidden += response.bodyAsText()
                            headers += response.headers.toMap()
                        }
                    }
                }
                verify { ledger wasNot Called }
                // An operator who asks for a run that nobody opened is told no more than the others.
                val unknown = client.get("/automation/runs/${UUID.randomUUID()}/protocol") { bearerAuth(token) }
                unknown.status shouldBe HttpStatusCode.Forbidden
                hidden += unknown.bodyAsText()
                headers += unknown.headers.toMap()
                headers.distinct().size shouldBe 1
                hidden.distinct().single().let(Json::parseToJsonElement) shouldBe
                    Json.parseToJsonElement(
                        """{"error":{"code":"identity","message":"the protocol is not available to this caller","detail":null}}""",
                    )
            }
        }

        "a caller needs one of the roles, and with no role set nobody reads" {
            api(setOf("ops", "on-call")) {
                val onCall = realm.person(roles = listOf("sales", "on-call"))
                client.get("/automation/runs/$id/protocol") { bearerAuth(onCall) }.status shouldBe HttpStatusCode.OK
            }
            api(emptySet()) {
                for (bearer in listOf(token, starter)) {
                    client.get("/automation/runs/$id/protocol") { bearerAuth(bearer) }.status shouldBe
                        HttpStatusCode.Forbidden
                }
            }
        }

        "a workflow run's protocol is answered to an operator as the ledger gives it" {
            api {
                for (query in listOf("", "?render=raw")) {
                    val response = client.get("/automation/runs/$workflow/protocol$query") { bearerAuth(token) }
                    response.status shouldBe HttpStatusCode.OK
                    response.bodyAsText() shouldBe
                        """{"run":"$workflow","sections":{"request":[{"seq":1,"at":"2026-10-23T12:00:00Z",""" +
                        """"payload":{"client":"shop"}}],"cancel":[]},"schema":"protocol/v2"}"""
                }
                val pt = client.get("/automation/runs/$workflow/protocol?render=pt") { bearerAuth(token) }
                pt.status shouldBe HttpStatusCode.NotImplemented
                pt.bodyAsText().contains("\"protocol-renderer-unavailable\"") shouldBe true
            }
        }

        "raw rendering works, PT refuses explicitly until configured and unknown rendering is a client error" {
            api {
                client.get("/automation/runs/$id/protocol?render=raw") { bearerAuth(token) }.status shouldBe
                    HttpStatusCode.OK
                val pt = client.get("/automation/runs/$id/protocol?render=pt") { bearerAuth(token) }
                pt.status shouldBe HttpStatusCode.NotImplemented
                Json.parseToJsonElement(pt.bodyAsText()).jsonObject["error"]!!.jsonObject["code"] shouldBe
                    JsonPrimitive("protocol-renderer-unavailable")
                client.get("/automation/runs/$id/protocol?render=unknown") { bearerAuth(token) }.status shouldBe
                    HttpStatusCode.BadRequest
            }
        }

        "expired raw reads return the standard refusal without loading the protocol document" {
            every { ledger.isProtocolGetExpired(id) } returns true
            api {
                val response = client.get("/automation/runs/$id/protocol?render=raw") { bearerAuth(token) }
                response.status shouldBe HttpStatusCode.Gone
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val error = body.getValue("error").jsonObject
                error.getValue("code") shouldBe JsonPrimitive("protocol-expired")
                error.getOrDefault("detail", JsonNull) shouldBe JsonNull
            }
            verify(exactly = 0) { ledger.readProtocol(any()) }
        }

        "declared parameter values retain nulls, exact decimals and canonical temporal values" {
            val params =
                ProtocolRecorder.parameters(
                    mapOf(
                        "amount" to BoundValue("decimal", BigDecimal("12345678901234567890.123456789")),
                        "as_of" to BoundValue("timestamptz", Instant.parse("2026-10-23T12:00:00Z")),
                        "optional" to BoundValue("text", null),
                    ),
                )
            Json
                .encodeToJsonElement(params)
                .jsonObject["amount"]!!
                .jsonObject["value"]
                .toString() shouldBe
                "12345678901234567890.123456789"
            params.getValue("as_of").value shouldBe JsonPrimitive("2026-10-23T12:00:00Z")
            params.getValue("optional").value shouldBe JsonNull
        }
    })
