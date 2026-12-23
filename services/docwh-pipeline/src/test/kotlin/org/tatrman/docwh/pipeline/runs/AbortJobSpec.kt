// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.kinds.KindRefusedException
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.operator.Caller
import org.tatrman.docwh.pipeline.operator.OperationException
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.RetryPlanRequest
import org.tatrman.docwh.pipeline.v1.RetryStepRequest
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.Usage
import org.tatrman.dx.protocol.WorkItem
import org.tatrman.pgmq.Queues

/**
 * `AbortJob` stops the job's work: the steps no worker holds are cancelled with their messages, a held one runs to its
 * end and starts nothing, and an approval or a promotion still going on stops at the next document. What the job has
 * promoted, and the live plans, are left alone.
 */
class AbortJobSpec :
    StringSpec({
        val chunk = "chunk-recursive"
        val chunkQueue = Queues.work(chunk)

        /** The two sheets (with [third], three) run live, then a job over chunk-recursive v2, approved. */
        fun approved(third: Boolean = false): Pair<Harness, String> {
            val h1 = Harness()
            Reprocessing.sheets(h1, third)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            return h to
                h.lifecycle
                    .approve(
                        h.lifecycle.reprocess(chunk, "2", null, "").jobId,
                    ).jobId
        }

        fun rows(
            h: Harness,
            jobId: String,
        ): List<AffectedRow> = h.lifecycle.affectedSet(jobId).second

        /** The steps of [jobId]'s own plans that are its to run: the reused ones left out. */
        fun stepsOf(
            h: Harness,
            jobId: String,
        ): List<StepRow> = rows(h, jobId).mapNotNull { it.planId }.flatMap { h.steps(it) }.filter { !it.reused }

        fun List<StepRow>.shouldBeCancelled() {
            shouldNotBeEmpty()
            map { it.state to it.error?.startsWith("job/aborted") }.toSet() shouldBe
                setOf(StepState.STEP_FAILED to true)
        }

        /** A worker takes one message of [family] and holds it. */
        fun take(
            h: Harness,
            family: String = chunk,
        ): WorkItem =
            DxReadJson.decodeFromString(
                WorkItem.serializer(),
                h.state
                    .read(Queues.work(family), 60, 1)
                    .single()
                    .body,
            )

        fun answer(
            h: Harness,
            c: Completion,
        ) {
            h.postDone(DxJson.encodeToString(Completion.serializer(), c))
            h.drain()
        }

        fun cost(h: Harness): Double =
            h.meters.meters
                .filter { it.id.name.startsWith("pipeline_run_cost") }
                .sumOf { m -> m.measure().sumOf { it.value } }

        /** The harness's operations with all a retry and a withdrawal need. */
        fun ops(h: Harness) =
            Operations(
                PackState.Loaded(h.pack),
                h.catalog,
                h.registration,
                h.state,
                h.lifecycle,
                h.planner,
                h.dispatcher,
                store = h.store,
            )

        val person = Caller("ops-person", operator = true, mart = null)

        "an abort cancels the waiting, the ready and the queued steps, and their messages are gone" {
            val (h, job) = approved()
            stepsOf(h, job).map { it.state }.toSet() shouldBe setOf(StepState.STEP_QUEUED, StepState.STEP_WAITING)
            h.lifecycle.abort(job).status shouldBe JobStatus.JOB_ABORTED
            stepsOf(h, job).shouldBeCancelled()
            h.queued(chunk).shouldBeEmpty()

            // READY: a step held back for the warehouse, as the tick finds it
            val (held, second) = approved()
            val ready = stepsOf(held, second).first { it.state == StepState.STEP_WAITING }
            held.state.tx { putStep(ready.copy(state = StepState.STEP_READY, remaining = 0)) }
            held.lifecycle.abort(second)
            held.runToEnd()
            stepsOf(held, second).shouldBeCancelled()
        }

        "an abort right after the approval of three documents: no first step runs" {
            val (h, job) = approved(third = true)
            rows(h, job).size shouldBe 3
            h.lifecycle.abort(job)
            h.work(chunk) shouldBe 0
            h.runToEnd()
            h.store.runState.keys
                .filter { ".g1" in it || "/g1" in it }
                .shouldBeEmpty()
            stepsOf(h, job).shouldBeCancelled()
        }

        "a step a worker holds runs to its end, its cost is recorded and no successor starts" {
            val (h, job) = approved()
            val item = take(h)
            val total = stepsOf(h, job).size
            h.lifecycle.abort(job).detail!! shouldStartWith
                "aborted: ${total - 1} steps cancelled, 1 held by a worker"
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_QUEUED
            answer(h, Harness.succeeded(item).copy(usage = Usage(costUsd = 0.25)))
            h.state.tx { step(item.stepId)!! }.state shouldBe StepState.STEP_DONE
            cost(h) shouldBe 0.25
            h.runToEnd()
            stepsOf(h, job).filter { it.stepId != item.stepId }.shouldBeCancelled()
        }

        "a held step that fails after the abort is not tried again" {
            val (h, job) = approved()
            val item = take(h)
            h.lifecycle.abort(job)
            answer(h, Completion(item.runId, item.stepId, CompletionStatus.FAILED, error = "boom"))
            h.queued(chunk).map { it.runId } shouldBe listOf(item.runId) // the held message itself, no second attempt
            h.state.tx { run(item.runId)!! }.error shouldBe "boom"
            stepsOf(h, job).shouldBeCancelled()
        }

        "a document the job has promoted keeps its steps: its lemmatize at ACTIVE still runs" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.bumped("lemmatize"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("lemmatize", "", null, "").jobId).jobId
            val (first, second) = rows(h, job)
            h.runToEnd { item ->
                if (item.stepId.startsWith(second.planId!!)) {
                    Completion(item.runId, item.stepId, CompletionStatus.FAILED, error = "boom", permanent = true)
                } else {
                    h.docproc(item)
                }
            }
            h.lifecycle.promoteJob(job).done shouldBe 1
            h.queued("lemmatize").shouldNotBeEmpty()
            h.lifecycle.abort(job).status shouldBe JobStatus.JOB_ABORTED
            h.runToEnd()
            h
                .steps(
                    first.planId!!,
                ).filter { it.family == "lemmatize" }
                .map { it.state to it.visibility }
                .toSet() shouldBe
                setOf(StepState.STEP_DONE to "ACTIVE")
        }

        "a document the job has promoted keeps its steps: its compile at ACTIVE still runs in the hosted worker" {
            val h1 = Harness()
            h1.register(Registrations.of("review-001.en"))
            h1.register(Registrations.of("review-002.cs"))
            h1.runToEnd()
            val compiled = mutableListOf<WorkItem>()
            var failing = ""
            lateinit var h: Harness
            h =
                Harness(
                    Reprocessing.bumped("compile"),
                    shared = h1,
                    extraKinds =
                        mapOf(
                            "embed" to HostedKind { item, _ -> HostedResult(h.recorded(item)) },
                            "compile" to
                                HostedKind { item, _ ->
                                    if (item.planId == failing) throw KindRefusedException("compile/test", "refused")
                                    compiled += item
                                    HostedResult(h.recorded(item))
                                },
                        ),
                )
            val job = h.lifecycle.approve(h.lifecycle.reprocess("compile", "", null, "").jobId).jobId
            val (first, second) = rows(h, job).filter { !it.isSubject }
            failing = second.planId!!
            h.runToEnd()
            h.lifecycle.promoteJob(job).done shouldBe 1
            compiled.clear()
            h.lifecycle.abort(job).status shouldBe JobStatus.JOB_ABORTED
            h.runToEnd()
            compiled.map { it.planId to it.visibility } shouldBe listOf(first.planId to RunVisibility.ACTIVE)
            h.steps(first.planId!!).single { it.family == "compile" }.state shouldBe StepState.STEP_DONE
        }

        "the job's subject plan is cancelled with its documents" {
            val h1 = Harness()
            val subject = h1.register(Registrations.of("review-001.en")).document.subjectId
            h1.runToEnd()
            val h = Harness(Reprocessing.bumped("consolidate-review"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("consolidate-review", "", null, "").jobId).jobId
            h.lifecycle.abort(job)
            h.clock.advance(600)
            h.runToEnd()
            val plan = h.state.tx { plansOfSubject(subject, "g1", PlanRow.KIND_SUBJECT) }.single()
            h.steps(plan.planId).shouldBeCancelled()
        }

        "the live plans of the same documents are untouched" {
            val (h, job) = approved()
            val live = h.state.tx { documents().associate { it.planId to steps(it.planId).toSet() } }
            h.lifecycle.abort(job)
            h.runToEnd()
            h.state.tx { documents().associate { it.planId to steps(it.planId).toSet() } } shouldBe live
        }

        "a cancelled run is closed: the document can be withdrawn" {
            val (h, job) = approved()
            val documentId = rows(h, job).first().documentId
            shouldThrow<OperationException> { ops(h).withdrawDocument(person, documentId, "gdpr") }.slug shouldBe
                "document/runs-in-flight"
            h.lifecycle.abort(job)
            ops(h).withdrawDocument(person, documentId, "gdpr") shouldContain "withdrawn"
        }

        "the detail names both counts; the abort of an estimated job names none" {
            val (h, job) = approved()
            val total = stepsOf(h, job).size
            h.lifecycle.abort(job).detail shouldBe
                "aborted: $total steps cancelled, 0 held by a worker (what has started runs to its end, and its cost " +
                "is recorded); a boot does not open this change again; Reprocess opens it explicitly"
            val estimated = h.lifecycle.reprocess(chunk, "2", null, "").jobId
            h.lifecycle.abort(estimated).detail!!.let {
                it shouldNotContain "cancelled"
                it shouldContain "does not open this change again"
            }
        }

        "the same abort again changes nothing, and finishes one that was cut off after the job's status" {
            val (h, job) = approved()
            var cut = true
            val dying =
                object : ProcessingState by h.state {
                    override fun <T> tx(block: StateTx.() -> T): T {
                        if (cut && h.state.tx { job(job)!!.status } == JobStatus.JOB_ABORTED) error("cut off")
                        return h.state.tx(block)
                    }
                }
            val lifecycle = RunLifecycle(h.pack, h.planner, h.dispatcher, dying, h.store)
            shouldThrow<IllegalStateException> { lifecycle.abort(job) }
            h.queued(chunk).shouldNotBeEmpty()
            cut = false
            val done = lifecycle.abort(job)
            stepsOf(h, job).shouldBeCancelled()
            h.clock.advance(5)
            lifecycle.abort(job) shouldBe done
        }

        "the next start finishes an abort that was cut off, and leaves a finished one alone" {
            val (h, job) = approved()
            h.state.tx { putJob(job(job)!!.copy(status = JobStatus.JOB_ABORTED, detail = "cut off")) }
            h.lifecycle.finishAborts()
            stepsOf(h, job).shouldBeCancelled()
            h.queued(chunk).shouldBeEmpty()
            val done = h.lifecycle.job(job)
            h.clock.advance(5)
            h.lifecycle.finishAborts()
            h.lifecycle.job(job) shouldBe done
        }

        "every round of a subject is cancelled, not only the one the job's row names" {
            val h1 = Harness()
            val subject = h1.register(Registrations.of("review-001.en")).document.subjectId
            h1.runToEnd()
            val h = Harness(Reprocessing.bumped("consolidate-review"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("consolidate-review", "", null, "").jobId).jobId
            h.state.tx {
                val first = plansOfSubject(subject, "g1", PlanRow.KIND_SUBJECT).single()
                val id = first.planId + "-2"
                putPlan(first.copy(planId = id, round = first.round + 1))
                steps(first.planId).forEach { s ->
                    putStep(s.copy(planId = id, stepId = s.stepId.replace(first.planId, id)))
                }
            }
            h.lifecycle.abort(job)
            val rounds = h.state.tx { plansOfSubject(subject, "g1", PlanRow.KIND_SUBJECT) }
            rounds.size shouldBe 2
            rounds.forEach { h.steps(it.planId).shouldBeCancelled() }
        }

        "an abort while the last document is refused: nothing says promoted" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.reprocess(chunk, "2", null, "").jobId
            // every document's plan is gone: each is skipped, none planned
            h.state.tx { documents().forEach { putDocument(it.copy(planId = "gone")) } }
            val racing =
                object : ProcessingState by h.state {
                    override fun <T> tx(block: StateTx.() -> T): T =
                        h.state.tx(block).also {
                            if (h.lifecycle.job(job).status == JobStatus.JOB_APPROVED &&
                                rows(h, job).all { r -> r.state == AffectedRow.SKIPPED }
                            ) {
                                h.lifecycle.abort(job)
                            }
                        }
                }
            RunLifecycle(h.pack, h.planner, h.dispatcher, racing, h.store).approve(job).let {
                it.status shouldBe JobStatus.JOB_ABORTED
                it.detail!! shouldStartWith "aborted: 0 steps cancelled"
            }
        }

        "an abort at any moment while a PARTIAL subject is looked at: the abort's detail stays" {
            var last = false
            var moment = 0
            while (!last) {
                moment++
                val h1 = Harness()
                h1.register(Registrations.of("review-001.en"))
                h1.runToEnd()
                val h = Harness(Reprocessing.bumped("consolidate-review"), shared = h1)
                val job = h.lifecycle.approve(h.lifecycle.reprocess("consolidate-review", "", null, "").jobId).jobId
                h.runToEnd { item ->
                    if (item.family == "consolidate-review") {
                        Completion(item.runId, item.stepId, CompletionStatus.FAILED, error = "boom", permanent = true)
                    } else {
                        h.docproc(item)
                    }
                }
                // the abort lands before the promotion's transaction number [moment]
                var transactions = 0
                val racing =
                    object : ProcessingState by h.state {
                        override fun <T> tx(block: StateTx.() -> T): T {
                            if (++transactions == moment) h.lifecycle.abort(job)
                            return h.state.tx(block)
                        }
                    }
                runCatching { RunLifecycle(h.pack, h.planner, h.dispatcher, racing, h.store).promoteJob(job) }
                last = transactions < moment
                if (!last) {
                    h.lifecycle.job(job).let {
                        it.status shouldBe JobStatus.JOB_ABORTED
                        it.detail!! shouldStartWith "aborted:"
                    }
                }
            }
            (moment > 5) shouldBe true
        }

        "a late completion of a cancelled run records its cost and moves no step" {
            val (h, job) = approved()
            val item = take(h)
            h.clock.advance(61) // the worker outlived its hold on the message
            h.lifecycle.abort(job).detail!! shouldContain
                "steps cancelled (1 read before, whose runs may still go on), 0 held"
            stepsOf(h, job).shouldBeCancelled()
            answer(h, Harness.succeeded(item).copy(usage = Usage(costUsd = 0.25)))
            stepsOf(h, job).shouldBeCancelled()
            h.state.tx { run(item.runId)!! }.status shouldBe CompletionStatus.SUCCEEDED
            cost(h) shouldBe 0.25
        }

        "a restart sends no cancelled step again" {
            val (h, job) = approved()
            h.lifecycle.abort(job)
            val next = Harness(Reprocessing.chunkV2, shared = h)
            next.recovery.run()
            next.runToEnd()
            next.queued(chunk).shouldBeEmpty()
            stepsOf(next, job).shouldBeCancelled()
        }

        "an abort while the approval is planning: the documents not planned yet stay unplanned" {
            val h1 = Harness()
            Reprocessing.sheets(h1, third = true)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.reprocess(chunk, "2", null, "").jobId
            var aborted = false
            val racing =
                object : ProcessingState by h.state {
                    override fun <T> tx(block: StateTx.() -> T): T =
                        h.state.tx(block).also {
                            if (!aborted && rows(h, job).any { r -> r.state == AffectedRow.PLANNED }) {
                                aborted = true
                                h.lifecycle.abort(job)
                            }
                        }
                }
            RunLifecycle(h.pack, h.planner, h.dispatcher, racing, h.store).approve(job).status shouldBe
                JobStatus.JOB_ABORTED
            rows(h, job).map { it.state } shouldBe
                listOf(AffectedRow.PLANNED, AffectedRow.PENDING, AffectedRow.PENDING)
            h.runToEnd()
            h.lifecycle.job(job).status shouldBe JobStatus.JOB_ABORTED
            stepsOf(h, job).shouldBeCancelled()
        }

        "an abort while the warehouse switches a document: that one is promoted, the next is not" {
            val (h, job) = approved()
            h.runToEnd()
            h.store.supersedeFails = { _, _ ->
                h.store.supersedeFails = null
                h.lifecycle.abort(job)
                null
            }
            shouldThrow<LifecycleException> { h.lifecycle.promoteJob(job) }.slug shouldBe "job/aborted"
            rows(h, job).map { it.state } shouldBe listOf(AffectedRow.PROMOTED, AffectedRow.PLANNED)
            h.lifecycle.job(job).let {
                it.status shouldBe JobStatus.JOB_ABORTED
                it.done shouldBe 1
            }
        }

        "an abort while the job's last document is switched: the job stays aborted" {
            val h1 = Harness()
            h1.register(Registrations.of("sheet-001.en"))
            h1.runToEnd()
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess(chunk, "2", null, "").jobId).jobId
            h.runToEnd()
            h.store.supersedeFails = { _, _ ->
                h.store.supersedeFails = null
                h.lifecycle.abort(job)
                null
            }
            h.lifecycle.promoteJob(job).status shouldBe JobStatus.JOB_ABORTED
            rows(h, job).single().state shouldBe AffectedRow.PROMOTED
        }

        "a retry of a step or a plan of an aborted job is refused job/aborted; of its promoted document it is not" {
            val (h, job) = approved()
            val (first, second) = rows(h, job)
            h.runToEnd { item ->
                if (item.stepId.startsWith(second.planId!!)) {
                    Completion(item.runId, item.stepId, CompletionStatus.FAILED, error = "boom", permanent = true)
                } else {
                    h.docproc(item)
                }
            }
            h.lifecycle.promoteJob(job).done shouldBe 1
            h.lifecycle.abort(job)
            val failed = h.steps(second.planId!!).first { it.state == StepState.STEP_FAILED }
            shouldThrow<OperationException> {
                ops(h).retryStep(person, RetryStepRequest.newBuilder().setStepId(failed.stepId).build())
            }.slug shouldBe "job/aborted"
            shouldThrow<OperationException> {
                ops(h).retryPlan(person, RetryPlanRequest.newBuilder().setPlanId(second.planId).build())
            }.slug shouldBe "job/aborted"
            h.queued(chunk).shouldBeEmpty()
            // a step of the promoted document, failed since
            val live = h.steps(first.planId!!).first { it.family == chunk && !it.reused }
            h.state.tx { putStep(live.copy(state = StepState.STEP_FAILED, error = "boom")) }
            ops(h).retryStep(person, RetryStepRequest.newBuilder().setStepId(live.stepId).build())
            h.queued(chunk).single().stepId shouldBe live.stepId
        }
    })
