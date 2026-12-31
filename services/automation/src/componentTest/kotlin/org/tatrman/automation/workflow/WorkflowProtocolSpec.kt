// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.protocolRoutes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.exec
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.RunOpen
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The protocol of a workflow run by the route, as the real engine, journal and seal have stored it. */
class WorkflowProtocolSpec :
    StringSpec({
        val realm = TestRealm()
        val operator = realm.person(username = "operator", roles = listOf("ops"))
        val starter = realm.service("demo-client")
        afterSpec { realm.close() }

        val window = Duration.ofDays(30)
        val clock = MutableClock(Instant.now())
        beforeEach {
            LedgerTestDb.ready()
            clock.now = Instant.now()
        }
        val ledger = Ledger(Duration.ofMinutes(30), clock, window)

        suspend fun api(block: suspend ApplicationTestBuilder.() -> Unit) =
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    val keys = HttpJwksKeySource(realm.jwksUrl)
                    val verifier = CallerVerifier(JwksBearerVerifier(keys, issuer = TestRealm.ISSUER))
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    install(StatusPages) { installAutomationErrors() }
                    routing {
                        authenticate(AUTOMATION_AUTH) {
                            protocolRoutes(ProtocolRecorder(ledger), setOf("ops"), ownRoles(verifier))
                        }
                    }
                }
                block()
            }

        suspend fun ApplicationTestBuilder.read(
            run: UUID,
            token: String = operator,
        ): HttpResponse = client.get("/automation/runs/$run/protocol") { bearerAuth(token) }

        suspend fun HttpResponse.document(): JsonObject {
            val text = bodyAsText()
            withClue(text) { status shouldBe HttpStatusCode.OK }
            return Json.parseToJsonElement(text).jsonObject
        }

        fun JsonObject.entries(): Map<String, List<Entry>> =
            getValue("sections").jsonObject.mapValues { (_, entries) ->
                entries.jsonArray.map {
                    val entry = it.jsonObject
                    entry.keys shouldBe setOf("seq", "at", "payload")
                    Entry(entry.getValue("seq").jsonPrimitive.int, entry.text("at"), entry.getValue("payload"))
                }
            }

        /** What the ledger has of the run, read past the service. */
        fun WorkflowRig.stored(run: UUID): Map<String, List<Entry>> =
            rows(
                "SELECT section, seq, at, payload::text FROM automation.run_protocol WHERE run = ? ORDER BY seq",
                run,
            ) {
                val at = it.getObject(3, OffsetDateTime::class.java).toInstant().toString()
                it.getString(1) to Entry(it.getInt(2), at, Json.parseToJsonElement(it.getString(4)))
            }.groupBy({ it.first }, { it.second })

        /** A call, and a decision whose record has a text from outside and a number that no float holds. */
        val steps =
            linkedMapOf(
                "release" to
                    Step("call", write = true, retryable = true, operation = "demo.orders.release") {
                        StepAnswer.Done(buildJsonObject { put("rows", 1) })
                    },
                "verdict" to
                    Step("decide", write = false) {
                        StepAnswer.Done(
                            evaluation =
                                Json
                                    .parseToJsonElement("""{"cause": "no rights on $HOST", "amount": $DIGITS}""")
                                    .jsonObject,
                            verdicts =
                                Verdicts(
                                    "still_blocked",
                                    listOf(
                                        VerdictRow(
                                            JsonObject(mapOf("block_id" to JsonPrimitive(1))),
                                            0,
                                            "active",
                                            "the block is active",
                                            JsonObject(emptyMap()),
                                        ),
                                    ),
                                ),
                        )
                    },
            )

        suspend fun sealedRun(block: suspend (WorkflowRig, UUID) -> Unit) =
            WorkflowRig.rig(StandIns(steps)) { rig ->
                val run = rig.request("r")
                rig.sealed(run).text("status") shouldBe "done"
                block(rig, run)
            }

        "an operator reads the seven sections of a sealed run in their order, with every entry as it is stored" {
            sealedRun { rig, run ->
                rig.cancel(run)
                api {
                    val response = read(run)
                    val document = response.document()
                    document.keys shouldBe setOf("run", "schema", "sections")
                    document.text("run") shouldBe "$run"
                    document.text("schema") shouldBe "protocol/v2"
                    document
                        .getValue("sections")
                        .jsonObject.keys
                        .toList() shouldContainExactly SECTIONS
                    val entries = document.entries()
                    val stored = rig.stored(run)
                    entries shouldBe SECTIONS.associateWith { stored[it].orEmpty() }
                    stored.keys - SECTIONS.toSet() shouldBe emptySet()
                    entries.mapValues { it.value.size } shouldBe
                        SECTIONS.associateWith { mapOf("cancel" to 0, "step" to 2)[it] ?: 1 }
                    entries.getValue("step").map { it.payload.jsonObject.text("kind") } shouldBe
                        listOf("call", "decide")
                    entries.getValue("result").single().payload shouldBe rig.result(run)
                    entries
                        .getValue("addendum")
                        .single()
                        .payload.jsonObject
                        .text("what") shouldBe "cancel"
                    withClue("digit for digit") { response.bodyAsText() shouldContain "\"amount\":$DIGITS" }
                }
            }
        }

        "a run that has not ended is read too, and a section without an entry is an empty list" {
            WorkflowRig.rig(StandIns(steps), start = false) { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                val run = rig.request("r")
                rig.cancel(run)
                clock.now = Instant.now().plus(window.multipliedBy(2))
                api {
                    val entries = read(run).document().entries()
                    entries.keys.toList() shouldContainExactly SECTIONS
                    entries.filterValues { it.isEmpty() }.keys shouldBe setOf("step", "result", "addendum")
                    entries
                        .getValue("cancel")
                        .single()
                        .payload.jsonObject
                        .text("principal") shouldBe WorkflowRig.CALLER.principal
                }
            }
        }

        "without the role nobody learns anything of the run, not even who started it" {
            sealedRun { _, run ->
                api {
                    val unknown = UUID.randomUUID()
                    val refused =
                        listOf(
                            read(run, starter),
                            read(run, realm.person(username = "other")),
                            read(unknown, starter),
                            read(unknown),
                        ).map { it.status to it.bodyAsText() }
                    refused.distinct().single().let { (status, body) ->
                        status shouldBe HttpStatusCode.Forbidden
                        body shouldNotContain HOST
                        body shouldContain "\"identity\""
                    }
                    withClue("the text is there, for an operator") { read(run).bodyAsText() shouldContain HOST }
                }
            }
        }

        "the window is counted from the run's end, and what is noted after the seal does not move it" {
            sealedRun { rig, run ->
                val ended =
                    rig
                        .rows("SELECT ended_at FROM automation.runs WHERE id = ?", run) {
                            it.getObject(1, OffsetDateTime::class.java).toInstant()
                        }.single()
                Thread.sleep(5)
                rig.cancel(run)
                api {
                    clock.now = ended.plus(window).minus(1, ChronoUnit.MICROS)
                    read(run).status shouldBe HttpStatusCode.OK
                    clock.now = ended.plus(window)
                    val expired = read(run)
                    expired.status shouldBe HttpStatusCode.Gone
                    expired.bodyAsText() shouldContain "\"protocol-expired\""
                    read(run, starter).status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        "the ledger answers each kind of run in its own shape, whoever asks it" {
            sealedRun { _, run ->
                val document = ledger.readProtocol(run)
                document.schema shouldBe "protocol/v2"
                document.sections.keys.toList() shouldContainExactly SECTIONS
            }
        }

        "a run without a workflow is answered byte for byte as before" {
            LedgerTestDb.reset()
            clock.now = Instant.parse("2026-10-23T12:00:00Z")
            val run =
                ledger
                    .claimRun(
                        RunOpen(
                            "release_order",
                            callerSubject = "sub-maya",
                            openingProtocol = buildJsonObject { put("event", "opened") },
                        ),
                    ).runId
            val opened = """{"seq":1,"at":"2026-10-23T12:00:00Z","payload":{"event":"opened"}}"""
            val rest =
                listOf("islands", "decision", "actions", "writes", "people", "turns", "signals", "receipts")
                    .joinToString(",") { "\"$it\":[]" }
            api {
                read(run).bodyAsText() shouldBe
                    """{"run":"$run","sections":{"automation":[$opened],$rest},"schema":"protocol/v1"}"""
            }
        }

        "an answer that waited for the seal is noted with a time after it" {
            WorkflowRig.rig(StandIns(steps), start = false) { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                val run = rig.request("r")
                val journal = Journal(rig.db, "replica-0", rig.pause)
                val step = steps.getValue("release")
                journal.enter(run, "release", step, "instance")
                rig.waiting(run, { holder ->
                    holder.exec(
                        "UPDATE automation.runs SET status = 'failed', sealed_at = clock_timestamp(), " +
                            "ended_at = clock_timestamp(), result = '{\"status\": \"failed\"}'",
                    )
                }) { journal.finish(run, "release", step, 1, StepAnswer.Done()) }
                rig.rows(
                    "SELECT p.payload ->> 'what', p.at >= r.sealed_at FROM automation.run_protocol p " +
                        "JOIN automation.runs r ON r.id = p.run WHERE p.section = 'addendum'",
                ) { it.getString(1) to it.getBoolean(2) } shouldBe listOf("late_answer" to true)
            }
        }
    })

private data class Entry(
    val seq: Int,
    val at: String,
    val payload: JsonElement,
)

private val SECTIONS = listOf("request", "admission", "cancel", "pins", "step", "result", "addendum")

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "db1.internal"

/** 38 digits, as many as a decimal of the databases behind the service can have. */
private const val DIGITS = "12345678901234567890123456.789012345678"
