// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import io.kotest.core.spec.style.StringSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.dispatch.DEFAULT_MAX_DELIVERIES
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.runs.Reprocessing
import org.tatrman.docwh.pipeline.state.RunQuery
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.pgmq.Queues

/**
 * The in-process worker of docwh-pipeline's own kinds: a transient warehouse failure leaves the work
 * item for redelivery; a kind's refusal ([KindRefusedException]) is posted permanent and its step fails at once, while a warehouse 4xx is a plain FAILED the planner may retry; a kind this release does not
 * host answers FAILED; a work item with an `*_UNSPECIFIED` value is never run.
 */
class HostedWorkerSpec :
    StringSpec({
        "a transient warehouse failure leaves the split for redelivery; the next delivery runs it" {
            val h = Harness()
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.store.failNext = StoreException(503, "store/http-503", "busy")
            h.hosted.pollOnce() shouldBe 1
            h.state.messages(Queues.DONE) shouldHaveSize 0 // no completion: the message waits out its vt
            h.state.messages(Queues.work("split", hi = true)) shouldHaveSize 1
            h.clock.advance(61)
            h.drainHosted()
            h.state.tx { step(Planner.stepId(planId, "split", StepRow.DOCUMENT))!! }.state shouldBe StepState.STEP_DONE
        }

        "a deterministic refusal is a FAILED completion: the planner sends the next attempt" {
            val h = Harness()
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.store.failNext = StoreException(422, "unit/tree", "refused")
            h.hosted.pollOnce()
            h.consumer.pollOnce()
            val split = h.state.tx { step(Planner.stepId(planId, "split", StepRow.DOCUMENT))!! }
            split.attempt shouldBe 2
            split.error shouldBe "refused" // the refusal's message, kept on the step
            h.queued("split").single().attempt shouldBe 2
        }

        "a hosted kind's KindRefusedException is posted permanent; its step FAILS at attempt 1" {
            val h =
                Harness(
                    extraKinds =
                        mapOf(
                            "split" to
                                HostedKind {
                                    _,
                                    _,
                                    ->
                                    throw KindRefusedException("split/format", "not parsable")
                                },
                        ),
                )
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.hosted.pollOnce() shouldBe 1
            DxReadJson.decodeFromString(Completion.serializer(), h.state.messages(Queues.DONE).single()).let {
                it.permanent shouldBe true
                it.error shouldBe "split/format: not parsable"
            }
            h.consumer.pollOnce()
            val split = h.state.tx { step(Planner.stepId(planId, "split", StepRow.DOCUMENT))!! }
            split.state shouldBe StepState.STEP_FAILED
            split.attempt shouldBe 1 // split's budget.retries is 2: none spent
            h.queued("split") shouldHaveSize 0
        }

        "of four messages read together, the ones not started when the job is aborted are never run" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            var job = ""
            val ran = mutableListOf<String>()
            lateinit var h: Harness
            h =
                Harness(
                    Reprocessing.chunkV2,
                    shared = h1,
                    extraKinds =
                        mapOf(
                            "embed" to
                                HostedKind { item, _ ->
                                    ran += item.runId
                                    h.lifecycle.abort(job)
                                    HostedResult(Harness.succeeded(item))
                                },
                        ),
                )
            job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId).jobId
            h.work("chunk-recursive")
            h.drain()
            val waiting = h.queued("embed-chunks").size
            (waiting > 4) shouldBe true
            h.hosted.pollOnce() shouldBe 4
            ran shouldHaveSize 1
            h.queued("embed-chunks") shouldHaveSize 0 // the abort removed the ones not read
            h.drain()
            h.state.tx { runs(RunQuery(family = "embed-chunks", visibility = "CANDIDATE", limit = 100)) }.let { runs ->
                runs shouldHaveSize waiting
                runs.count { it.status == CompletionStatus.SUCCEEDED } shouldBe 1
                runs.filter { it.status == CompletionStatus.FAILED }.all {
                    it.error!!.startsWith(
                        "job/aborted",
                    )
                } shouldBe
                    true
            }
        }

        "a kind this release does not host answers FAILED kind/not-in-this-release" {
            val h = Harness(extraKinds = emptyMap()) // no embed stub
            h.register(Registrations.of("sheet-001.en"))
            h.drainHosted()
            h.work("chunk-recursive")
            h.drain()
            h.hosted.pollOnce()
            h.consumer.pollOnce()
            val runs =
                h.state.tx {
                    runs(
                        org.tatrman.docwh.pipeline.state
                            .RunQuery(family = "embed-chunks"),
                    )
                }
            runs.first().error shouldBe "kind/not-in-this-release: embed"
        }

        "a work item carrying a value this release does not know is not run; FAILED once past max-deliveries" {
            val h = Harness()
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            val q = Queues.work("split", hi = true)
            val m = h.state.read(q, 0, 1).single()
            val body = m.body.replace("\"visibility\":\"ACTIVE\"", "\"visibility\":\"FUTURE\"")
            h.state.tx {
                delete(q, m.msgId)
                send(q, body)
            }
            repeat(DEFAULT_MAX_DELIVERIES) {
                h.hosted.pollOnce() shouldBe 1
                h.state.messages(Queues.DONE) shouldHaveSize 0
                h.clock.advance(61)
            }
            h.store.calls shouldBe emptyList() // never run
            h.hosted.pollOnce() // the 11th read: past max-deliveries (10) — another pod may have known the value
            h.consumer.pollOnce()
            val split = h.state.tx { step(Planner.stepId(planId, "split", StepRow.DOCUMENT))!! }
            split.error shouldBe "workitem/unspecified: visibility"
            split.attempt shouldBe 2
        }

        // ── Infrastructure failures are bounded by max-deliveries, a kind's own by retries + 1 ────

        fun splitOf(
            h: Harness,
            planId: String,
        ) = h.state.tx { step(Planner.stepId(planId, "split", StepRow.DOCUMENT))!! }

        for ((status, slug) in listOf(503 to "store/http-503", 401 to "store/http-401")) {
            "a store $status nine times, then 200: the split SUCCEEDS on its 10th delivery (≤ max-deliveries)" {
                val h = Harness()
                val planId = h.register(Registrations.of("sheet-001.en")).planId
                h.store.failTimes(9, StoreException(status, slug, "GET /sources → $status"))
                repeat(9) {
                    h.hosted.pollOnce() shouldBe 1
                    h.state.messages(Queues.DONE) shouldHaveSize 0
                    h.clock.advance(61)
                }
                h.drainHosted()
                splitOf(h, planId).let {
                    it.state shouldBe StepState.STEP_DONE
                    it.attempt shouldBe 1
                }
            }
        }

        "eleven 503s: the 11th delivery posts FAILED deliveries exhausted (the planner then retries the step)" {
            val h = Harness()
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.store.failTimes(11, StoreException(503, "store/http-503", "GET /sources → 503"))
            repeat(DEFAULT_MAX_DELIVERIES) {
                h.hosted.pollOnce() shouldBe 1
                h.clock.advance(61)
            }
            h.state.messages(Queues.DONE) shouldHaveSize 0
            h.hosted.pollOnce() shouldBe 1
            h.consumer.pollOnce() shouldBe 1
            val run = h.state.tx { run(Planner.stepId(planId, "split", StepRow.DOCUMENT) + "/1")!! }
            run.error!! shouldStartWith "deliveries exhausted: GET /sources → 503"
            splitOf(h, planId).attempt shouldBe 2
        }

        "a kind's own failure is redelivered retries + 1 times, then FAILED" {
            val h = Harness(extraKinds = mapOf("split" to HostedKind { _, _ -> error("kind bug") }))
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            repeat(3) {
                // split's retries: 2 → three deliveries
                h.hosted.pollOnce() shouldBe 1
                h.state.messages(Queues.DONE) shouldHaveSize 0
                h.clock.advance(61)
            }
            h.hosted.pollOnce()
            h.consumer.pollOnce()
            val run = h.state.tx { run(Planner.stepId(planId, "split", StepRow.DOCUMENT) + "/1")!! }
            run.error!! shouldStartWith "IllegalStateException: An unexpected error."
        }

        "a work item that does not decode, with its run and step readable: archived with a FAILED completion" {
            val h = Harness()
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            val q = Queues.work("split", hi = true)
            val m = h.state.read(q, 0, 1).single()
            val bad =
                JsonObject(Json.parseToJsonElement(m.body).jsonObject + ("attempt" to JsonPrimitive("one"))).toString()
            h.state.tx {
                delete(q, m.msgId)
                send(q, bad)
            }
            h.hosted.pollOnce() shouldBe 1
            h.state.archived(q) shouldHaveSize 1
            h.consumer.pollOnce() shouldBe 1
            splitOf(h, planId).let {
                it.attempt shouldBe 2 // the planner's retry rule took the FAILED completion
                it.error!! shouldStartWith "workitem/undecodable"
            }
        }

        "a hosted post() that throws every time is FAILED past max-deliveries; the kind is not re-run" {
            val runs = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
            val h =
                Harness(
                    extraKinds =
                        mapOf(
                            "embed" to
                                HostedKind { item, _ ->
                                    runs
                                        .getOrPut(
                                            item.runId,
                                        ) {
                                            java.util.concurrent.atomic
                                                .AtomicInteger()
                                        }.incrementAndGet()
                                    HostedResult(
                                        Harness.succeeded(item),
                                        effects = { error("plan ${item.planId} is gone") },
                                    )
                                },
                        ),
                )
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.drainHosted()
            for (f in listOf("chunk-recursive", "chunk-sentence", "lemmatize", "classify-sheet")) h.work(f)
            h.drain()
            val q = Queues.work("embed-chunks", hi = true)
            val embeds = h.state.messages(q).size
            repeat(3 * DEFAULT_MAX_DELIVERIES) {
                runCatching { h.hosted.pollOnce() }
                h.clock.advance(61)
            }
            h.state.messages(q) shouldHaveSize 0
            h.state.archived(q) shouldHaveSize embeds
            runs.values.maxOf { it.get() } shouldBe DEFAULT_MAX_DELIVERIES + 1
            h.drain()
            val errors = h.steps(planId).filter { it.family == "embed-chunks" }.mapNotNull { it.error }
            errors shouldHaveSize embeds
            errors.forEach { it shouldStartWith "post/unrecoverable: IllegalStateException: An unexpected error." }
        }
    })
