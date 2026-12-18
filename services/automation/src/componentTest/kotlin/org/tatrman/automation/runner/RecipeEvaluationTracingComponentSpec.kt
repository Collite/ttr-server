// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanBuilder
import io.opentelemetry.api.trace.Tracer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.Logger
import org.slf4j.spi.LoggingEventBuilder
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.ledger.*
import org.tatrman.automation.obs.RecipeEvaluationTelemetry
import org.tatrman.automation.queue.RunDelivery
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class RecipeEvaluationTracingComponentSpec :
    StringSpec({
        LedgerTestDb.ready()
        beforeEach { LedgerTestDb.reset() }

        "a new owner archives the lost claim silently and observes only a started replacement UUID" {
            LocalEvaluationObservations().use { observations ->
                val f = DurableRuntimeFixture()
                val original = f.start(recipeEvaluation = observations.telemetry)
                val request = f.request.copy(idempotencyKey = "traced-recovery")
                try {
                    val old =
                        UUID.fromString(
                            original.sessions
                                .open("release_order", request, f.caller)
                                .response.runId,
                        )
                    val queue = RunQueue(f.clock, f.config.budgets.batchDefault)
                    queue.enqueue(old, original.owner)
                    queue.claim(RunDelivery(old, original.owner)) shouldBe true
                    original.shutdown()
                    f.base.now = f.base.now.plusSeconds(131)
                    val restarted = f.start(recipeEvaluation = observations.telemetry)
                    try {
                        restarted.owner shouldNotBe original.owner
                        withTimeout(5000) {
                            while (transaction { RunEvaluations.selectAll().single()[RunEvaluations.archivedAt] } ==
                                null
                            ) {
                                delay(10)
                            }
                        }
                        f.ledger.findRun(old)!!.status shouldBe RunStatus.ABANDONED
                        shouldThrow<AutomationException> { restarted.sessions.evaluate(old, f.caller) }.code shouldBe
                            ErrorCode.RUN_ABANDONED
                        f.reads.get() shouldBe 0
                        observations.spans.size shouldBe 0
                        observations.runIds.size shouldBe 0

                        val replacement =
                            UUID.fromString(
                                restarted.sessions
                                    .open("release_order", request, f.caller)
                                    .response.runId,
                            )
                        replacement shouldNotBe old
                        observations.spans.size shouldBe 0
                        requireNotNull(restarted.sessions.evaluate(replacement, f.caller))
                        restarted.closer.close(replacement, f.caller).status shouldBe "closed"
                        restarted.sessions
                            .open("release_order", request, f.caller)
                            .response.runId shouldBe
                            replacement.toString()
                        restarted.closer.close(replacement, f.caller).status shouldBe "closed"
                        f.reads.get() shouldBe 2
                        observations.assertSuccess(replacement)
                        transaction {
                            val ticket = RunEvaluations.selectAll().where { RunEvaluations.run eq old }.single()
                            ticket[RunEvaluations.owner] shouldBe original.owner
                            ticket[RunEvaluations.claimedAt] shouldNotBe null
                        }
                    } finally {
                        restarted.shutdown()
                    }
                } finally {
                    original.shutdown()
                    f.close()
                }
            }
        }

        for ((mode, state) in listOf("dry" to "closed", "wet" to "closed", "held" to "waiting")) {
            "evaluation observation leaves the $mode result, journal, staging and repeated Close identical" {
                suspend fun execute(traced: Boolean): JsonObject {
                    LedgerTestDb.reset()
                    val terminal = CopyOnWriteArrayList<TerminalRun>()
                    val (f, _, _) =
                        wetRuntimeFixture(
                            tempdir(prefix = "recipe-trace-parity-").toPath(),
                            initial = if (mode == "held") "placed" else "held",
                            wire = if (mode == "held") "release_confirmed" else "release",
                            terminalRun = terminal::add,
                        )
                    try {
                        return LocalEvaluationObservations().use { observations ->
                            val runtime = f.start(recipeEvaluation = observations.telemetry.takeIf { traced })
                            val request =
                                f.request.copy(
                                    dryRun =
                                        if (mode ==
                                            "dry"
                                        ) {
                                            true
                                        } else {
                                            null
                                        },
                                    idempotencyKey = "traced-parity",
                                )
                            try {
                                val id =
                                    UUID.fromString(
                                        runtime.sessions
                                            .open("release_order", request, f.caller)
                                            .response.runId,
                                    )
                                runtime.status.read(id, f.caller).status shouldBe "open"
                                observations.spans.size shouldBe 0
                                val verdict = requireNotNull(runtime.sessions.evaluate(id, f.caller))
                                val batch = runtime.status.batch(id, f.caller)
                                val staged = stagedEvidence(id)
                                staged.isNotEmpty() shouldBe true
                                terminal.size shouldBe 0
                                val close = runtime.closer.close(id, f.caller)
                                close.status shouldBe state
                                runtime.closer.close(id, f.caller) shouldBe close
                                runtime.sessions
                                    .open("release_order", request, f.caller)
                                    .response.runId shouldBe
                                    id.toString()
                                val finalLedger = runtime.status.read(id, f.caller)
                                finalLedger.status shouldBe state
                                terminal.map { it.status } shouldBe
                                    if (state == "closed") listOf(RunStatus.CLOSED) else emptyList()
                                if (traced) observations.assertSuccess(id) else observations.spans.size shouldBe 0
                                buildJsonObject {
                                    put("verdict", Json.encodeToJsonElement(verdict))
                                    put("preview", Json.encodeToJsonElement(batch))
                                    put("staged", staged)
                                    put("close", Json.encodeToJsonElement(close))
                                    put("batch", Json.encodeToJsonElement(runtime.status.batch(id, f.caller)))
                                    put("status", Json.encodeToJsonElement(finalLedger))
                                    put(
                                        "protocol",
                                        Json
                                            .encodeToJsonElement(
                                                runtime.protocol.read(id, f.caller),
                                            ).withoutElapsedTimes(),
                                    )
                                    put("writes", f.rowWrites.get())
                                    put(
                                        "terminal",
                                        Json.encodeToJsonElement(terminal.map { listOf(it.kind, it.status.wire) }),
                                    )
                                }.toString()
                                    .replace(id.toString(), "<run>")
                                    .replace(batch.batch, "<batch>")
                                    .let { Json.parseToJsonElement(it).jsonObject }
                            } finally {
                                runtime.shutdown()
                            }
                        }
                    } finally {
                        f.close()
                        dropWetRuntime()
                    }
                }

                val baseline = execute(traced = false)
                val traced = execute(traced = true)
                traced.forEach { (field, value) -> value shouldBe baseline[field] }
            }
        }
    })

private fun stagedEvidence(id: UUID): JsonArray =
    transaction {
        JsonArray(
            RunOutputs
                .selectAll()
                .where { RunOutputs.run eq id }
                .map { row ->
                    buildJsonObject {
                        put("island", row[RunOutputs.island])
                        put("port", row[RunOutputs.port])
                        put("rows", row[RunOutputs.rows])
                        put("bytes", row[RunOutputs.bytes])
                        put("digest", row[RunOutputs.sha256])
                    }
                }.sortedBy { it.toString() },
        )
    }

private fun JsonElement.withoutElapsedTimes(): JsonElement =
    when (this) {
        is JsonArray -> JsonArray(map { it.withoutElapsedTimes() })
        is JsonObject ->
            JsonObject(
                filterKeys { it != "durationMs" }.mapValues { (_, value) ->
                    value.withoutElapsedTimes()
                },
            )
        else -> this
    }

private class LocalEvaluationObservations : AutoCloseable {
    val spans = CopyOnWriteArrayList<Map<String, String>>()
    val runIds = CopyOnWriteArrayList<String>()
    private val tracer = mockk<Tracer>()
    private val logger = mockk<Logger>()
    val telemetry = RecipeEvaluationTelemetry(tracer, logger)

    init {
        val builder = mockk<SpanBuilder>()
        every { tracer.spanBuilder("automation.run") } returns builder
        every { builder.startSpan() } answers {
            val attributes = mutableMapOf<String, String>()
            val span = mockk<Span>()
            every { span.setAttribute(any<String>(), any<String>()) } answers {
                attributes[firstArg()] = secondArg()
                span
            }
            every { span.storeInContext(any()) } answers { firstArg() }
            every { span.end() } answers {
                spans.add(attributes.toMap())
                Unit
            }
            span
        }
        every { logger.atInfo() } answers {
            val event = mockk<LoggingEventBuilder>(relaxed = true)
            var runId: String? = null
            every { event.addKeyValue(any<String>(), any<String>()) } answers {
                if (firstArg<String>() == "runId") runId = secondArg()
                event
            }
            every { event.log(any<String>(), any<UUID>(), any<String>()) } answers {
                runIds.add(requireNotNull(runId))
                Unit
            }
            event
        }
    }

    fun assertSuccess(id: UUID) {
        spans.single() shouldBe mapOf("run.phase" to "evaluate", "run.outcome" to "succeeded")
        runIds shouldBe listOf(id.toString())
    }

    override fun close() = Unit
}
