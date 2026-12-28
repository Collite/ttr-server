// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.protocol

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.protocolRoutes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.RunOpen
import org.tatrman.automation.ledger.RunStatus
import org.tatrman.automation.ledger.Runs
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

class ProtocolExpirySpec :
    StringSpec({
        LedgerTestDb.ready()
        val realm = TestRealm()
        val owner = "sub-maya"
        val token = realm.person(username = "operator", roles = listOf("ops"))
        val ended = Instant.parse("2026-03-10T12:34:56.123456Z")
        val clock = MutableClock(ended)
        val ledger = Ledger(Duration.ofMinutes(30), clock)

        beforeEach {
            LedgerTestDb.reset()
            clock.now = ended
        }
        afterSpec { realm.close() }

        fun run(
            status: RunStatus,
            end: Instant?,
        ): UUID {
            val id =
                ledger
                    .claimRun(
                        RunOpen(
                            "release_order",
                            callerSubject = owner,
                            openingProtocol = buildJsonObject { put("event", "opened") },
                        ),
                    ).runId
            transaction {
                Runs.update({ Runs.id eq id }) {
                    it[Runs.status] = status.wire
                    it[endedAt] = end?.atOffset(ZoneOffset.UTC)
                }
            }
            return id
        }

        "the default window uses the stored end and leaves old unfinished protocols readable" {
            clock.now = ended.minus(Duration.ofDays(401))
            val terminal = listOf(RunStatus.CLOSED, RunStatus.FAILED, RunStatus.ABANDONED).map { run(it, ended) }
            val retained =
                listOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED, RunStatus.CLOSED).map { run(it, null) }
            val expected = (terminal + retained).associateWith { ledger.readProtocol(it, owner) }
            val deadline = ended.plus(Duration.ofDays(400))

            testApplication {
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
                    routing { authenticate(AUTOMATION_AUTH) { protocolRoutes(ProtocolRecorder(ledger), setOf("ops")) } }
                }
                for ((now, status) in listOf(
                    deadline.minus(1, ChronoUnit.MICROS) to HttpStatusCode.OK,
                    deadline to HttpStatusCode.Gone,
                    deadline.plus(1, ChronoUnit.MICROS) to HttpStatusCode.Gone,
                )) {
                    clock.now = now
                    for (id in terminal + retained) {
                        val response = client.get("/automation/runs/$id/protocol") { bearerAuth(token) }
                        response.status shouldBe if (id in retained) HttpStatusCode.OK else status
                        if (response.status == HttpStatusCode.OK) {
                            Json.decodeFromString<ProtocolDocument>(response.bodyAsText()) shouldBe
                                expected.getValue(id)
                        }
                    }
                }
            }
        }
    })
