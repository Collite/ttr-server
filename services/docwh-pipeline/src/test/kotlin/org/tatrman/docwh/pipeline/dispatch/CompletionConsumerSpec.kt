// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.dispatch

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.WorkItem
import org.tatrman.pgmq.Queues

/**
 * The completion consumer over the in-memory loop (mini-rag, sheet-001): each status, the retry
 * rule (a permanent FAILED is never retried), the refusal of an `*_UNSPECIFIED` value, an unknown run, a double post, a rolled-back transaction, and
 * the dispatcher holding a family that produces a pack type until the warehouse has the registry.
 */
class CompletionConsumerSpec :
    StringSpec({
        /** sheet-001 registered and split: its section steps queued. Answers the plan id. */
        fun Harness.split(): String {
            val planId = register(Registrations.of("sheet-001.en")).planId
            drainHosted()
            return planId
        }

        fun Harness.firstChunk(): WorkItem = queued("chunk-recursive").minBy { it.stepId }

        fun completion(
            item: WorkItem,
            status: CompletionStatus,
            error: String? = null,
            verdicts: List<String> = emptyList(),
        ) = Completion(
            runId = item.runId,
            stepId = item.stepId,
            status = status,
            annotationIds = listOf(9),
            error = error,
            verdictIds = verdicts,
        )

        fun Harness.answer(
            item: WorkItem,
            c: Completion,
        ) {
            work(item.family) { if (it.stepId == item.stepId) c else Harness.succeeded(it) }
            drain()
        }

        fun embedOf(
            h: Harness,
            item: WorkItem,
        ): StepRow =
            h.state.tx { step(Planner.stepId(item.planId, "embed-chunks", StepRow.section(item.unitIds.single())))!! }

        "SUCCEEDED → the step DONE, its run recorded, its successors evaluated and dispatched" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            h.answer(item, completion(item, CompletionStatus.SUCCEEDED))
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_DONE
            val run = h.state.tx { run(item.runId)!! }
            run.status shouldBe CompletionStatus.SUCCEEDED
            run.annotations shouldBe 1
            run.finishedAt shouldBe h.clock.now
            embedOf(h, item).state shouldBe StepState.STEP_QUEUED
        }

        "a completion's cost counts into pipeline_run_cost_usd{family}" {
            val h = Harness()
            h.register(Registrations.of("sheet-001.en"))
            h.drainHosted()
            h.work(
                "chunk-recursive",
            ) {
                Harness.succeeded(it).copy(
                    usage =
                        org.tatrman.dx.protocol
                            .Usage(costUsd = 0.005),
                )
            }
            h.drain()
            val sections = h.store.sectionsOf("sheet:HL-1001:en").size
            h.meters.counter("pipeline_run_cost_usd", "family", "chunk-recursive").count() shouldBe
                (sections * 0.005 plusOrMinus 1e-9)
        }

        "FAILED within budget.retries → the next attempt (<step>/<attempt+1>); beyond → STEP_FAILED, plan PARTIAL" {
            val h = Harness()
            val planId = h.split()
            val item = h.firstChunk()
            h.answer(item, completion(item, CompletionStatus.FAILED, "boom"))
            val second = h.queued("chunk-recursive").single { it.stepId == item.stepId }
            second.attempt shouldBe 2
            second.runId shouldBe "${item.stepId}/2"
            h.state.tx { run(item.runId)!! }.status shouldBe CompletionStatus.FAILED
            h.answer(second, completion(second, CompletionStatus.FAILED, "boom"))
            val third = h.queued("chunk-recursive").single { it.stepId == item.stepId }
            third.attempt shouldBe 3 // retries: 2 = two attempts after the first
            h.answer(third, completion(third, CompletionStatus.FAILED, "boom"))
            val failed = h.state.tx { step(item.stepId)!! }
            failed.state shouldBe StepState.STEP_FAILED
            failed.error shouldBe "boom"
            h.queued("chunk-recursive").none { it.stepId == item.stepId } shouldBe true
            // the other branches go on; the failed one's successor stays blocked; the plan ends PARTIAL
            for (f in listOf("chunk-recursive", "chunk-sentence", "lemmatize", "classify-sheet")) h.work(f)
            h.drain()
            h.drainHosted() // the other sections' embeds
            embedOf(h, item).state shouldBe StepState.STEP_WAITING
            h.plan(planId).status shouldBe PlanStatus.PLAN_PARTIAL
        }

        "a permanent FAILED fails the step at its first attempt, whatever budget.retries — no next attempt" {
            val h = Harness()
            val planId = h.split()
            val item = h.firstChunk()
            // Docproc holds this chunk's work item, unanswered, while every other branch finishes — its
            // message off the queue, the others' visible again past their vt — so the refusal is the plan's last answer
            // and only its own way through the planner can end the plan
            for (q in listOf(Queues.work("chunk-recursive", hi = true), Queues.work("chunk-recursive"))) {
                h.state
                    .read(q, 60, 100)
                    .filter { DxReadJson.decodeFromString(WorkItem.serializer(), it.body).stepId == item.stepId }
                    .forEach { m -> h.state.tx { delete(q, m.msgId) } }
            }
            h.clock.advance(61)
            for (f in listOf("chunk-recursive", "chunk-sentence", "lemmatize", "classify-sheet")) h.work(f)
            h.drain()
            h.drainHosted()
            h.plan(planId).status shouldBe PlanStatus.PLAN_RUNNING // the held chunk is still out
            val refusal = "consolidate/single-subject-required: 2 records"
            h.postDone(
                DxJson.encodeToString(
                    Completion.serializer(),
                    completion(item, CompletionStatus.FAILED, refusal).copy(permanent = true),
                ),
            )
            h.drain()
            val failed = h.state.tx { step(item.stepId)!! }
            failed.state shouldBe StepState.STEP_FAILED
            failed.attempt shouldBe 1
            failed.error shouldBe refusal
            h.state.tx { run(item.runId)!! }.status shouldBe CompletionStatus.FAILED
            h.queued("chunk-recursive").none { it.stepId == item.stepId } shouldBe true
            // the same path as an exhausted step: its successor stays blocked, and the plan ends PARTIAL
            embedOf(h, item).state shouldBe StepState.STEP_WAITING
            h.plan(planId).status shouldBe PlanStatus.PLAN_PARTIAL
        }

        "ABSTAINED is an answer: DONE, its verdict ids on the run; REUSED is DONE too" {
            val h = Harness()
            h.split()
            val (a, b) = h.queued("chunk-recursive").sortedBy { it.stepId }.take(2)
            h.answer(a, completion(a, CompletionStatus.ABSTAINED, verdicts = listOf("77")))
            // checked before anything else answers: an abstention is final, not a failure to retry
            h.state.tx { step(a.stepId)!! }.let {
                it.state shouldBe StepState.STEP_DONE
                it.attempt shouldBe 1
            }
            h.queued("chunk-recursive").none { it.stepId == a.stepId } shouldBe true
            h.state.tx { run(a.runId)!! }.verdictIds shouldBe listOf("77")
            h.answer(b, completion(b, CompletionStatus.REUSED))
            h.state.tx { step(b.stepId)!! }.state shouldBe StepState.STEP_DONE
        }

        "an absent or unknown status (*_UNSPECIFIED) fails the message: plan untouched, archived past retries" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            h.postDone("""{"runId":"${item.runId}","stepId":"${item.stepId}","annotationIds":[1]}""") // no status
            // a value a newer producer added
            h.postDone("""{"runId":"${item.runId}","stepId":"${item.stepId}","status":"MAYBE"}""")
            h.consumer.pollOnce() shouldBe 2
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_QUEUED
            h.state.tx { run(item.runId)!! }.status shouldBe null
            h.state.messages(Queues.DONE) shouldHaveSize 2 // failed = left for redelivery
            repeat(DEFAULT_MAX_DELIVERIES) {
                h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
                h.consumer.pollOnce()
            }
            h.state.messages(Queues.DONE) shouldHaveSize 0
            h.state.archived(Queues.DONE) shouldHaveSize 2
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_QUEUED
        }

        "a completion of an unknown run is archived; one of a superseded attempt records its run only" {
            val h = Harness()
            h.split()
            h.postDone(
                DxJson.encodeToString(
                    Completion.serializer(),
                    Completion("nope/1", "nope", CompletionStatus.SUCCEEDED),
                ),
            )
            h.drain()
            h.state.archived(Queues.DONE) shouldHaveSize 1
            // attempt 1 failed and attempt 2 is queued; attempt 1's late success does not finish the step
            val item = h.firstChunk()
            h.answer(item, completion(item, CompletionStatus.FAILED, "x"))
            h.postDone(DxJson.encodeToString(Completion.serializer(), completion(item, CompletionStatus.SUCCEEDED)))
            h.drain()
            h.state.tx { step(item.stepId)!! }.let {
                it.state shouldBe StepState.STEP_QUEUED
                it.attempt shouldBe 2
            }
        }

        "the same completion delivered twice is applied once: no double decrement, one successor" {
            val pack =
                org.tatrman.docwh.pipeline.manifest.PackLoader.load(
                    org.tatrman.docwh.pipeline.manifest.TestPack.with("processors/embed-chunks.yaml") {
                        it.replace("unit: section", "unit: document")
                    },
                )
            val h = Harness(pack)
            val planId = h.split()
            val embed = Planner.stepId(planId, "embed-chunks", StepRow.DOCUMENT)
            val before = h.state.tx { step(embed)!! }.remaining
            val item = h.firstChunk()
            val body = DxJson.encodeToString(Completion.serializer(), completion(item, CompletionStatus.SUCCEEDED))
            h.postDone(body)
            h.postDone(body)
            h.drain()
            h.state.tx { step(embed)!! }.remaining shouldBe before - 1
            h.state.messages(Queues.DONE) shouldHaveSize 0
            // a third copy, delivered later, is dropped by its run id: the run row keeps the first application
            val applied = h.state.tx { run(item.runId)!! }
            h.clock.advance(120)
            h.postDone(
                DxJson.encodeToString(
                    Completion.serializer(),
                    completion(item, CompletionStatus.SUCCEEDED, error = "late"),
                ),
            )
            h.drain()
            h.state.tx { run(item.runId)!! } shouldBe applied
            h.state.tx { step(embed)!! }.remaining shouldBe before - 1
        }

        "a throw inside the transaction rolls it all back; the message comes back after vt and applies once" {
            var explode = false
            val h = Harness(registryReady = { if (explode) error("injected") else true })
            h.split()
            val item = h.firstChunk()
            explode = true
            h.answer(item, completion(item, CompletionStatus.SUCCEEDED)) // the dispatch of its successor throws
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_QUEUED
            h.state.tx { run(item.runId)!! }.status shouldBe null
            h.state.tx { applyOnce(item.runId) } shouldBe true // its applied_completions row was rolled back too
        }

        "the redelivery after a rollback advances the plan exactly once" {
            var explode = false
            val h = Harness(registryReady = { if (explode) error("injected") else true })
            h.split()
            val item = h.firstChunk()
            explode = true
            h.answer(item, completion(item, CompletionStatus.SUCCEEDED))
            explode = false
            h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
            h.drain()
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_DONE
            h.queued("embed-chunks").count { it.unitIds == item.unitIds } shouldBe 1
        }

        "a family producing a pack type is held READY until the warehouse has the registry" {
            var synced = false
            val h = Harness(registryReady = { synced })
            val req = Registrations.of("review-001.en")
            val planId = h.register(req).planId
            h.drainHosted()
            // run the document-level line up to normalize-review (it produces Statement[review], a pack type)
            repeat(4) {
                h.work("import") { i ->
                    i.unitIds.forEach { u ->
                        h.store.seed(u, "Import.review", "{}")
                    }
                    Harness.succeeded(i)
                }
                h.work("classify-sections") { i ->
                    i.unitIds.forEach { u ->
                        h.store.seed(u, "SectionKind", """{"kind":"review_body"}""")
                    }
                    Harness.succeeded(i)
                }
                h.work("cz-mentions") { i ->
                    i.unitIds.forEach { u ->
                        h.store.seed(u, "Mention", """{"kind":"item"}""")
                    }
                    Harness.succeeded(i)
                }
                for (f in listOf(
                    "chunk-recursive",
                    "chunk-sentence",
                    "lemmatize",
                    "llm-mentions",
                    "link-mentions",
                    "review-extract",
                )) {
                    h.work(f)
                }
                h.drain()
            }
            val normalize = Planner.stepId(planId, "normalize-review", StepRow.DOCUMENT)
            h.state.tx { step(normalize)!! }.state shouldBe StepState.STEP_READY
            h.queued("normalize-review") shouldHaveSize 0
            h.dispatcher.tick(h.state)
            // normalize-review and review-extract ×2 produce Statement[review]
            h.meters
                .get("pipeline_dispatch_blocked")
                .gauge()
                .value() shouldBe 3.0
            synced = true
            h.dispatcher.tick(h.state)
            h.state.tx { step(normalize)!! }.state shouldBe StepState.STEP_QUEUED
            h
                .queued("normalize-review")
                .single()
                .consume.types
                .toString() shouldContain "Import.review"
        }

        // ── a completion that can never be applied ──────────────────────────────────────────────

        /** sheet-001 in a pack whose section embed has a `when:` (so a chunk's completion reads the warehouse). */
        fun whenHarness(): Harness =
            Harness(
                org.tatrman.docwh.pipeline.manifest.PackLoader.load(
                    org.tatrman.docwh.pipeline.manifest.TestPack.with("processors/embed-chunks.yaml") {
                        it.replace("when: \"\"", "when: \"exists(Section)\"")
                    },
                ),
            )

        "past max-deliveries an answered completion is DONE, its successor left to the tick — which fails it" {
            val h = whenHarness()
            val planId = h.split()
            val item = h.firstChunk()
            h.work("classify-sheet") // its successor's when: reads the section too — decided before the refusals
            h.drain()
            h.store.refuseAnnotationsOf = setOf(item.unitIds.single()) // embed(item's section)'s when: read → 400
            for (f in listOf("chunk-recursive", "chunk-sentence", "lemmatize")) h.work(f)
            h.drain()
            h.drainHosted() // the other sections' embeds
            repeat(DEFAULT_MAX_DELIVERIES - 1) {
                h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
                h.drain()
            }
            // read max-deliveries times: still redelivered, the step still in flight
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_QUEUED
            h.state.messages(Queues.DONE) shouldHaveSize 1
            h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
            h.drain()
            h.state.messages(Queues.DONE) shouldHaveSize 0
            h.state.archived(Queues.DONE) shouldHaveSize 1
            // The worker answered (its chunks are live) — the source is DONE, its run SUCCEEDED
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_DONE
            h.state.tx { run(item.runId)!! }.status shouldBe CompletionStatus.SUCCEEDED
            // the successor's decision is the tick's: due now, decided per step, failing itself past the bound
            embedOf(h, item).let {
                it.state shouldBe StepState.STEP_WAITING
                it.remaining shouldBe 0
                it.notBefore shouldBe h.clock.now
            }
            repeat(DEFAULT_MAX_DELIVERIES + 1) {
                h.dispatcher.tick(h.state)
                h.clock.advance(31)
            }
            embedOf(h, item).let {
                it.state shouldBe StepState.STEP_FAILED
                it.error!! shouldStartWith "dispatch/unrecoverable: StoreException: GET /annotations → 400"
            }
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_DONE
            h.plan(planId).status shouldBe PlanStatus.PLAN_PARTIAL
        }

        "a transient warehouse outage past max-deliveries leaves the SUCCEEDED source DONE; the tick decides on" {
            val h = whenHarness()
            val planId = h.split()
            val item = h.firstChunk()
            for (f in listOf("chunk-sentence", "lemmatize", "classify-sheet")) h.work(f)
            h.drain()
            h.work("chunk-recursive")
            // docwh-store is down (503 — transient) for longer than max-deliveries × vt (~5 minutes)
            h.store.failTimes(10_000, StoreException(503, "store/http-503", "unavailable"))
            repeat(DEFAULT_MAX_DELIVERIES + 1) {
                h.drain()
                h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
            }
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_DONE
            h.state.tx { run(item.runId)!! }.status shouldBe CompletionStatus.SUCCEEDED
            // the warehouse is back: the tick decides the successors, the plan completes
            h.store.failNext = null
            h.runToEnd()
            h.plan(planId).status shouldBe PlanStatus.PLAN_COMPLETE
        }

        "the poison path of a superseded attempt's completion records its run only — the current attempt runs on" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            // the step moved on to attempt 2 while attempt 1's completion was never applied (a re-sent run)
            h.state.tx {
                val step = step(item.stepId)!!
                putStep(step.copy(attempt = 2, runId = "${item.stepId}/2"))
                putRun(run(item.runId)!!.copy(runId = "${item.stepId}/2"))
            }
            // attempt 1's late success can never be applied (its run write throws)
            val faulty =
                org.tatrman.docwh.pipeline.InterceptedState(h.state) { tx ->
                    object : org.tatrman.docwh.pipeline.state.StateTx by tx {
                        override fun putRun(r: org.tatrman.docwh.pipeline.state.RunRow) {
                            if (r.runId == item.runId && r.status == CompletionStatus.SUCCEEDED) error("injected")
                            tx.putRun(r)
                        }
                    }
                }
            val consumer = CompletionConsumer(faulty, h.pack, h.planner, h.dispatcher, h.metrics)
            h.postDone(DxJson.encodeToString(Completion.serializer(), completion(item, CompletionStatus.SUCCEEDED)))
            // the poison path records an answered run as answered, so it throws too: past 2 × max-deliveries the
            // message is archived alone
            repeat(2 * DEFAULT_MAX_DELIVERIES) {
                consumer.pollOnce()
                h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
            }
            h.state.archived(Queues.DONE).shouldBeEmpty()
            consumer.pollOnce()
            h.state.archived(Queues.DONE) shouldHaveSize 1
            h.state.messages(Queues.DONE).shouldBeEmpty()
            h.state.tx { run(item.runId)!! }.status shouldBe null
            h.state.tx { step(item.stepId)!! }.let {
                it.state shouldBe StepState.STEP_QUEUED
                it.attempt shouldBe 2
            }
        }

        "an apply rolled back once and redelivered counts the run's cost once" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            var thrown = false
            val flaky =
                org.tatrman.docwh.pipeline.InterceptedState(h.state) { tx ->
                    object : org.tatrman.docwh.pipeline.state.StateTx by tx {
                        override fun delete(
                            queue: String,
                            msgId: Long,
                        ): Boolean {
                            if (queue == Queues.DONE && !thrown) {
                                thrown = true
                                error("injected: the commit's last write")
                            }
                            return tx.delete(queue, msgId)
                        }
                    }
                }
            val consumer = CompletionConsumer(flaky, h.pack, h.planner, h.dispatcher, h.metrics)
            h.postDone(
                DxJson.encodeToString(
                    Completion.serializer(),
                    completion(
                        item,
                        CompletionStatus.SUCCEEDED,
                    ).copy(
                        usage =
                            org.tatrman.dx.protocol
                                .Usage(costUsd = 0.25),
                    ),
                ),
            )
            consumer.pollOnce()
            thrown shouldBe true
            h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
            consumer.pollOnce()
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_DONE
            h.meters.counter("pipeline_run_cost_usd", "family", "chunk-recursive").count() shouldBe
                (0.25 plusOrMinus 1e-9)
        }

        "a retry supersedes the failed attempt the warehouse holds live; one it lacks needs nothing" {
            for (loaded in listOf(true, false)) {
                val h = Harness()
                h.split()
                val item = h.firstChunk()
                val unit = item.unitIds.single()
                // attempt 1 loaded its chunk ACTIVE, then failed for good (an undecodable completion, a post())
                if (loaded) {
                    h.store.loadAnnotations(
                        item.runId,
                        org.tatrman.dx.protocol.RunVisibility.ACTIVE,
                        listOf(
                            org.tatrman.docwh.pipeline.clients.StoreAnnotation(
                                unitId = unit,
                                type = "Chunk",
                                producer = "chunk-recursive",
                            ),
                        ),
                    )
                }
                val q = Queues.work("chunk-recursive", hi = true)
                h.state
                    .read(q, 0, 100)
                    .filter { DxReadJson.decodeFromString(WorkItem.serializer(), it.body).runId == item.runId }
                    .forEach { m -> h.state.tx { delete(q, m.msgId) } }
                h.state.tx {
                    putStep(step(item.stepId)!!.copy(state = StepState.STEP_FAILED, error = "boom"))
                    putRun(run(item.runId)!!.copy(status = CompletionStatus.FAILED))
                }
                h.state.tx { h.dispatcher.dispatch(this, h.planner.retry(this, item.stepId)!!) }
                val second = h.queued("chunk-recursive").single { it.stepId == item.stepId }
                second.attempt shouldBe 2
                h.work("chunk-recursive")
                h.drain()
                h.state.tx { step(item.stepId)!! }.let {
                    it.state shouldBe StepState.STEP_DONE
                    it.attempt shouldBe 2
                }
                if (loaded) {
                    h.store.superseded shouldBe listOf<Pair<String?, String>>(item.runId to second.runId)
                    h.store
                        .listAnnotations(unitId = unit, types = listOf("Chunk"))
                        .map { it.runId }
                        .filter { it == item.runId }
                        .shouldBeEmpty()
                } else {
                    h.store.superseded.shouldBeEmpty()
                }
            }
        }

        "a second retry still retires the first failed attempt — only attempt 3's chunk is live" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            val unit = item.unitIds.single()
            val q = Queues.work("chunk-recursive", hi = true)

            fun failCurrent() {
                val runId = h.state.tx { step(item.stepId)!!.runId!! }
                h.state
                    .read(q, 0, 100)
                    .filter { DxReadJson.decodeFromString(WorkItem.serializer(), it.body).runId == runId }
                    .forEach { m -> h.state.tx { delete(q, m.msgId) } }
                h.state.tx {
                    putStep(step(item.stepId)!!.copy(state = StepState.STEP_FAILED, error = "boom"))
                    putRun(run(runId)!!.copy(status = CompletionStatus.FAILED))
                }
            }
            // attempt 1 loaded its chunk ACTIVE, then failed for good; attempt 2 failed before it loaded anything
            h.store.loadAnnotations(
                item.runId,
                org.tatrman.dx.protocol.RunVisibility.ACTIVE,
                listOf(
                    org.tatrman.docwh.pipeline.clients
                        .StoreAnnotation(unitId = unit, type = "Chunk", producer = "chunk-recursive"),
                ),
            )
            failCurrent()
            h.state.tx { h.dispatcher.dispatch(this, h.planner.retry(this, item.stepId)!!) }
            failCurrent()
            h.state.tx { h.dispatcher.dispatch(this, h.planner.retry(this, item.stepId)!!) }
            val third = h.queued("chunk-recursive").single { it.stepId == item.stepId }
            third.attempt shouldBe 3
            h.work("chunk-recursive")
            h.drain()
            h.state.tx { step(item.stepId)!!.state } shouldBe StepState.STEP_DONE
            h.store.superseded shouldBe listOf<Pair<String?, String>>(item.runId to third.runId)
            // attempt 3 (the stand-in loads nothing) is registered ACTIVE; attempt 1's chunk is no longer live
            h.store.runState
                .getValue(third.runId)
                .first shouldBe "ACTIVE"
            h.store.runState
                .getValue(item.runId)
                .first shouldBe "SUPERSEDED"
            h.store
                .listAnnotations(unitId = unit, types = listOf("Chunk"))
                .shouldBeEmpty()
        }

        "the family's own retry retires an attempt that loaded output before it answered FAILED" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            val unit = item.unitIds.single()
            h.store.loadAnnotations(
                item.runId,
                org.tatrman.dx.protocol.RunVisibility.ACTIVE,
                listOf(
                    org.tatrman.docwh.pipeline.clients
                        .StoreAnnotation(unitId = unit, type = "Chunk", producer = "chunk-recursive"),
                ),
            )
            h.answer(item, completion(item, CompletionStatus.FAILED, "boom"))
            val second = h.queued("chunk-recursive").single { it.stepId == item.stepId }
            second.attempt shouldBe 2
            h.work("chunk-recursive")
            h.drain()
            // nothing else is superseded: the other sections' first attempts have no earlier one
            h.store.superseded shouldBe listOf<Pair<String?, String>>(item.runId to second.runId)
            h.store.runState
                .getValue(item.runId)
                .first shouldBe "SUPERSEDED"
            h.store
                .listAnnotations(unitId = unit, types = listOf("Chunk"))
                .shouldBeEmpty()
        }

        "an attempt that loaded nothing is registered empty first, then retires the earlier one" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            h.store.loadAnnotations(
                item.runId,
                org.tatrman.dx.protocol.RunVisibility.ACTIVE,
                listOf(
                    org.tatrman.docwh.pipeline.clients
                        .StoreAnnotation(unitId = item.unitIds.single(), type = "Chunk", producer = "chunk-recursive"),
                ),
            )
            h.answer(item, completion(item, CompletionStatus.FAILED, "boom"))
            val second = h.queued("chunk-recursive").single { it.stepId == item.stepId }
            // docproc records a run only when it loaded something: attempt 2 is unknown to the warehouse
            h.work("chunk-recursive") {
                if (it.stepId == item.stepId) Harness.succeeded(it).copy(annotationIds = emptyList()) else h.docproc(it)
            }
            h.store.runState[second.runId] shouldBe null
            h.drain()
            h.state.tx { step(item.stepId)!!.state } shouldBe StepState.STEP_DONE
            h.store.superseded shouldBe listOf<Pair<String?, String>>(item.runId to second.runId)
            // registered at its generation, the live g0
            h.store.runState.getValue(second.runId) shouldBe ("ACTIVE" to "g0")
        }

        "an answer past the bound still retires the earlier attempt once the warehouse is back" {
            val h = Harness()
            h.split()
            val item = h.firstChunk()
            val unit = item.unitIds.single()
            val q = Queues.work("chunk-recursive", hi = true)
            h.store.loadAnnotations(
                item.runId,
                org.tatrman.dx.protocol.RunVisibility.ACTIVE,
                listOf(
                    org.tatrman.docwh.pipeline.clients
                        .StoreAnnotation(unitId = unit, type = "Chunk", producer = "chunk-recursive"),
                ),
            )
            h.state
                .read(q, 0, 100)
                .filter { DxReadJson.decodeFromString(WorkItem.serializer(), it.body).runId == item.runId }
                .forEach { m -> h.state.tx { delete(q, m.msgId) } }
            h.state.tx {
                putStep(step(item.stepId)!!.copy(state = StepState.STEP_FAILED, error = "boom"))
                putRun(run(item.runId)!!.copy(status = CompletionStatus.FAILED))
            }
            h.state.tx { h.dispatcher.dispatch(this, h.planner.retry(this, item.stepId)!!) }
            val second = h.queued("chunk-recursive").single { it.stepId == item.stepId }
            h.work("chunk-recursive")
            // the warehouse is down for every apply of attempt 2's answer: the in-transaction retire throws each time
            h.store.failTimes(DEFAULT_MAX_DELIVERIES + 1, StoreException(503, "store/http-503", "unavailable"))
            repeat(DEFAULT_MAX_DELIVERIES + 1) {
                h.drain()
                h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
            }
            // the poison path made the step DONE; after its commit, the warehouse back, attempt 1 is retired
            h.state.tx { step(item.stepId)!!.state } shouldBe StepState.STEP_DONE
            h.state.archived(Queues.DONE) shouldHaveSize 1
            h.store.superseded shouldBe listOf<Pair<String?, String>>(item.runId to second.runId)
        }

        "PostgreSQL failures are transient by psycopg's OperationalError classes, as docproc's" {
            val transient = listOf("08006", "40001", "40P01", "53300", "55P03", "57P01", "57P03", "58030")
            val answers = listOf("42P01", "23505", "22001", "XX000")
            transient.forEach { isTransient(java.sql.SQLException("x", it)) shouldBe true }
            answers.forEach { isTransient(java.sql.SQLException("x", it)) shouldBe false }
            isTransient(RuntimeException(java.sql.SQLException("terminating connection", "57P01"))) shouldBe true
        }
    })
