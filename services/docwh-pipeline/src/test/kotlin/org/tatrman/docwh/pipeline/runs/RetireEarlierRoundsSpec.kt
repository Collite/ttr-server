// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.ProcessingGraph
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.pgmq.Queues
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.WorkItem

/**
 * A subject's earlier live rounds are retired: a later round's answered subject step supersedes, in the warehouse and in
 * the pipeline, the same family's run of every earlier live round of the subject (D1), and a promoted job supersedes
 * every earlier live round, not only the newest (D2). `record-etl` loads nothing and is never sent.
 */
class RetireEarlierRoundsSpec :
    StringSpec({
        val subject = "HL-1001"
        val scope = StepRow.subject(subject)
        val round1 = Planner.subjectPlanId(subject, Planner.LIVE_GENERATION, 1)
        val round2 = Planner.subjectPlanId(subject, Planner.LIVE_GENERATION, 2)

        fun second() =
            Registrations.of("review-002.cs") {
                document = document.toBuilder().setSubjectId(subject).build()
            }

        fun Harness.runOf(
            plan: String,
            family: String = "consolidate-review",
        ) = step(plan, family, scope).runId!!

        /** Answers the queued items of [family] that [which] picks (docproc's answer), leaving the others queued. */
        fun Harness.answerOnly(
            family: String,
            which: (WorkItem) -> Boolean,
        ): Int {
            var n = 0
            for (q in listOf(Queues.work(family, hi = true), Queues.work(family))) {
                for (m in state.read(q, 0, 100)) {
                    val item = DxReadJson.decodeFromString(WorkItem.serializer(), m.body)
                    if (!which(item)) continue
                    val c = docproc(item)
                    store.loadAnnotations(item.runId, item.visibility, emptyList(), null)
                    state.tx {
                        send(Queues.DONE, DxJson.encodeToString(Completion.serializer(), c))
                        delete(q, m.msgId)
                    }
                    n++
                }
            }
            drain()
            return n
        }

        /** [Harness.runToEnd] with [held]'s items left queued, unanswered. */
        fun Harness.runExcept(held: String) {
            val families =
                pack.processors.values
                    .filter { it.host != "pipeline" && it.family != held }
                    .map { it.family }
            repeat(50) {
                var n = hosted.pollOnce() + consumer.pollOnce()
                families.forEach { n += work(it) }
                n += consumer.pollOnce()
                clock.advance(60)
                dispatcher.tick(state)
                if (n == 0) return
            }
            error("runExcept: still busy")
        }

        "a later live round's answer retires the earlier round: warehouse and pipeline, consolidate-review only" {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(second())
            h.runToEnd()
            val r1 = h.runOf(round1)
            val r2 = h.runOf(round2)
            h.store.superseded shouldContain (r1 to r2)
            h.state.tx { run(r1)!! }.supersededBy shouldBe r2
            h.step(round1, "consolidate-review", scope).state shouldBe StepState.STEP_SUPERSEDED
            h.store.runStates(listOf(r1, r2)).mapValues { it.value.state } shouldBe
                mapOf(r1 to "SUPERSEDED", r2 to "ACTIVE")
            // record-etl loads nothing: never sent, its rows are rebuilt by the round itself
            val etl = listOf(h.runOf(round1, "records-review"), h.runOf(round2, "records-review"))
            h.store.superseded.flatMap { listOf(it.first, it.second) } shouldNotContainAny etl
        }

        "out of order: round 1 answered after round 2 is retired at once by round 2, never the reverse" {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.runExcept("consolidate-review")
            h.register(second())
            h.runExcept("consolidate-review")
            val r1 = h.runOf(round1)
            val r2 = h.runOf(round2)
            h.answerOnly("consolidate-review") { it.runId == r2 } shouldBe 1
            h.answerOnly("consolidate-review") { it.runId == r1 } shouldBe 1
            h.store.superseded shouldContain (r1 to r2)
            h.store.superseded shouldNotContain (r2 to r1)
            h.store.runStates(listOf(r1, r2)).mapValues { it.value.state } shouldBe
                mapOf(r1 to "SUPERSEDED", r2 to "ACTIVE")
        }

        // record-etl reads the subject's ACTIVE Records when it runs, then replaces the subject's world rows with them
        // (record_etl.py: delete by subject_id, insert): the world view is the ACTIVE consolidate-review runs the last
        // records-review read. A round retired on arrival has nothing left to load: its successors are skipped.
        "out of order: a round retired on arrival skips its records-review; the world rows end with round 2's view" {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.runExcept("consolidate-review")
            h.register(second())
            h.runExcept("consolidate-review")
            val r1 = h.runOf(round1)
            val r2 = h.runOf(round2)
            val etl = mutableListOf<String>()
            var world = emptySet<String>()
            val answer: (WorkItem) -> Completion = { item ->
                if (item.family == "records-review") {
                    etl += item.runId
                    world =
                        h.store
                            .runStates(listOf(r1, r2))
                            .filterValues { it.state == "ACTIVE" }
                            .keys
                }
                h.docproc(item)
            }
            h.answerOnly("consolidate-review") { it.runId == r2 } shouldBe 1
            h.work("records-review", answer) shouldBe 1
            h.drain()
            h.answerOnly("consolidate-review") { it.runId == r1 } shouldBe 1
            h.runToEnd(answer)
            h.step(round1, "records-review", scope).state shouldBe StepState.STEP_SKIPPED
            etl.filter { it.startsWith("$round1.") } shouldBe emptyList()
            world shouldBe setOf(r2)
        }

        // In flight when its round is retired, an earlier round's records-review has read that round's Records already:
        // were it to write after the later round's, the world rows would show the retired view until the next round.
        // The later round's record-etl step waits until the earlier round's has finished.
        "a later round's records-review waits for an earlier round's records-review still in flight" {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.runExcept("records-review")
            h.register(second())
            h.runExcept("records-review")
            h.queued("records-review").map { it.runId.substringBefore(".records-review") } shouldBe listOf(round1)
            h.step(round2, "records-review", scope).state shouldBe StepState.STEP_WAITING
            val etl = mutableListOf<String>()
            h.runToEnd { item ->
                if (item.family == "records-review") etl += item.runId.substringBefore(".records-review")
                h.docproc(item)
            }
            etl shouldBe listOf(round1, round2)
            h.step(round2, "records-review", scope).state shouldBe StepState.STEP_DONE
        }

        // The Store half is done first: an attempt of the completion's transaction that ran it and then rolled back
        // (a retried block, a redelivery after a failed commit) leaves round 1 SUPERSEDED in the Store only. The
        // completion that commits must still record the pipeline half, or a promotion would pair round 1 again.
        "a retried completion records the pipeline half though the Store has superseded round 1 already" {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(second())
            h.runExcept("consolidate-review")
            val r1 = h.runOf(round1)
            val r2 = h.runOf(round2)
            // what the rolled-back attempt of round 2's completion did in the Store
            h.store.loadAnnotations(r2, RunVisibility.ACTIVE, emptyList(), null)
            h.store.supersede(r1, r2)
            h.answerOnly("consolidate-review") { it.runId == r2 } shouldBe 1
            h.runToEnd()
            h.state.tx { run(r1)!! }.supersededBy shouldBe r2
            h.step(round1, "consolidate-review", scope).state shouldBe StepState.STEP_SUPERSEDED
            h.lifecycle.retireEarlierRounds(null, dryRun = true) shouldBe emptyList()
            val j = Harness(Reprocessing.bumped("consolidate-review"), shared = h)
            val job = j.lifecycle.approve(j.lifecycle.reprocess("consolidate-review", "", null, "").jobId)
            j.runToEnd()
            j.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
        }

        "a failed later round retires nothing" {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(second())
            h.runToEnd {
                if (it.family == "consolidate-review" && it.runId.startsWith(round2)) {
                    Completion(it.runId, it.stepId, CompletionStatus.FAILED, error = "boom", permanent = true)
                } else {
                    h.docproc(it)
                }
            }
            val r1 = h.runOf(round1)
            h.store.superseded.map { it.first } shouldNotContain r1
            h.store
                .runStates(listOf(r1))
                .getValue(r1)
                .state shouldBe "ACTIVE"
        }

        // Why the pack loader refuses a compile at any unit but `document` (manifest/compile-unit): pages carry no run
        // (the warehouse's `pages` has no run_id) and are loaded once per compile step (`page_loads.load_key`), so each
        // DONE compile step of a live round is one set of pages that nothing retires. Built past the loader, a
        // subject-level compile shows it: two live rounds of a subject, two DONE compile steps, two sets of pages.
        "why a subject-level compile is refused: two live rounds of a subject leave two sets of its pages" {
            TestPack.refused(
                TestPack.with("processors/compile.yaml") { it.replace("unit: document", "unit: subject") },
                "manifest/compile-unit",
            )
            val base = TestPack.pack
            val doc = base.processors.getValue("compile")
            val perSubject =
                ProcessorDef(
                    doc.manifest.copy(graph = doc.manifest.graph.copy(unit = "subject")),
                    doc.versionHash,
                    doc.consumes,
                    doc.produces,
                    doc.unitType,
                    doc.predicate,
                    doc.whenTypes,
                )
            val defs = base.processors + ("compile" to perSubject)
            val pack =
                Pack(
                    base.root,
                    base.name,
                    base.version,
                    base.registry,
                    defs,
                    base.feeds.mapValues { (feed, g) ->
                        ProcessingGraph.of(feed, g.processors.map { it.family }, defs, base.registry)
                    },
                    base.warnings,
                    base.marts,
                    base.frozenRegistration,
                )
            val stub = HostedKind { i, _ -> HostedResult(Harness.succeeded(i)) }
            val h = Harness(pack, extraKinds = mapOf("compile" to stub, "embed" to stub))
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(second())
            h.runToEnd()
            val compiles =
                h.state
                    .tx { plansOfSubject(subject, Planner.LIVE_GENERATION, PlanRow.KIND_SUBJECT) }
                    .flatMap { p -> h.state.tx { steps(p.planId) } }
                    .filter { it.family == "compile" && it.state == StepState.STEP_DONE }
            compiles.map { it.planId }.toSet() shouldBe setOf(round1, round2)
        }

        "the repair retires what an earlier release left live; a dry run changes nothing, a repeat nothing more" {
            // two live rounds run under a release that retired nothing: round 1's run is still ACTIVE
            val h = Harness(consumerRetires = false)
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(second())
            h.runToEnd()
            val r1 = h.runOf(round1)
            val r2 = h.runOf(round2)

            val dry = h.lifecycle.retireEarlierRounds(null, dryRun = true)
            dry.map { Triple(it.subjectId, it.runId, it.by) } shouldBe listOf(Triple(subject, r1, r2))
            dry.single().family shouldBe "consolidate-review"
            dry.single().round shouldBe 1
            h.store.superseded shouldNotContain (r1 to r2)
            h.state.tx { run(r1)!! }.supersededBy shouldBe null

            h.lifecycle.retireEarlierRounds(listOf(subject), dryRun = false).map { it.runId to it.by } shouldBe
                listOf(r1 to r2)
            h.store.superseded shouldContain (r1 to r2)
            h.state.tx { run(r1)!! }.supersededBy shouldBe r2
            h.step(round1, "consolidate-review", scope).state shouldBe StepState.STEP_SUPERSEDED
            h.store.runStates(listOf(r1, r2)).mapValues { it.value.state } shouldBe
                mapOf(r1 to "SUPERSEDED", r2 to "ACTIVE")

            h.lifecycle.retireEarlierRounds(null, dryRun = false) shouldBe emptyList()
            h.lifecycle.retireEarlierRounds(listOf("HL-9999"), dryRun = true) shouldBe emptyList()
        }

        "a promoted job retires every earlier live round, not only the newest" {
            // two live rounds run under a release that retired nothing: both rounds' runs are ACTIVE in the warehouse
            val h1 = Harness(consumerRetires = false)
            h1.register(Registrations.of("review-001.en"))
            h1.runToEnd()
            h1.register(second())
            h1.runToEnd()
            val r1 = h1.runOf(round1)
            val r2 = h1.runOf(round2)
            h1.store
                .runStates(listOf(r1, r2))
                .values
                .map { it.state }
                .distinct() shouldBe listOf("ACTIVE")

            val h = Harness(Reprocessing.bumped("consolidate-review"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("consolidate-review", "", null, "").jobId)
            h.runToEnd()
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            h.store.superseded.mapNotNull { it.first } shouldContainAll listOf(r1, r2)
            h.store
                .runStates(listOf(r1, r2))
                .values
                .map { it.state }
                .distinct() shouldBe listOf("SUPERSEDED")
            h.state.tx { run(r1)!! }.supersededBy shouldBe h.state.tx { run(r2)!! }.supersededBy
        }
    })

private infix fun List<String?>.shouldNotContainAny(xs: List<String>) = xs.forEach { this shouldNotContain it }
