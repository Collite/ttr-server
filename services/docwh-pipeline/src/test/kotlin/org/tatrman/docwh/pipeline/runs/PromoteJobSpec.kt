// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.clients.StoreAnnotation
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.manifest.TestPack.write
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.RunQuery
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.WorkItem
import org.slf4j.LoggerFactory
import java.nio.file.Path
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * `PromoteJob`: per document, the warehouse's supersede for every re-run step and then one pipeline
 * transaction (runs flipped, the live steps SUPERSEDED, the document's current plan, the job's `done`); resumable after
 * a warehouse failure without superseding twice; `record-etl` re-dispatched at ACTIVE for the promoted subjects; and
 * Regression coverage includes unrecorded runs, subjects as part of the job, the stale backstop, demotions,
 * the no-go gate.
 */
class PromoteJobSpec :
    StringSpec({
        /** h1 runs the sheets on the PX pack; the answer is a reload with chunk-recursive v2, its job approved and run. */
        fun candidate(third: Boolean = false): Triple<Harness, Harness, String> {
            val h1 = Harness()
            Reprocessing.sheets(h1, third)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            return Triple(h1, h, job.jobId)
        }

        fun firstPlan(
            h: Harness,
            jobId: String,
        ): String =
            h.lifecycle
                .affectedSet(jobId)
                .second
                .first()
                .planId!!

        /** [s]'s family at [s]'s scope in [jobId]'s plan of the same document. */
        fun counterpartIn(
            h: Harness,
            jobId: String,
            s: StepRow,
        ): StepRow {
            val documentId = h.plan(s.planId).documentId
            val plan =
                h.lifecycle
                    .affectedSet(jobId)
                    .second
                    .first { it.documentId == documentId }
                    .planId!!
            return h.steps(plan).first { it.family == s.family && it.unitScope == s.unitScope }
        }

        /** The warehouse's ACTIVE runs of [s]'s family at [s]'s scope, every generation's: one, however each went live. */
        fun activeAt(
            h: Harness,
            s: StepRow,
        ): List<String?> {
            val documentId = h.plan(s.planId).documentId
            return h.state
                .tx {
                    runs(RunQuery(documentId = documentId, family = s.family, limit = 1000)).filter {
                        step(it.stepId)?.unitScope == s.unitScope
                    }
                }.map { it.runId }
                .filter { h.store.runState[it]?.first == "ACTIVE" }
        }

        /** PromoteRun of [s] refused `job/aborted`, naming [jobId]; [s]'s run left CANDIDATE. */
        fun shouldBeAborted(
            h: Harness,
            s: StepRow,
            jobId: String,
        ) {
            shouldThrow<LifecycleException> { h.lifecycle.promoteRun(s.runId!!) }.let {
                it.slug shouldBe "job/aborted"
                it.message!! shouldContain "${s.runId} is of $jobId, which was aborted"
            }
            h.store.runState
                .getValue(s.runId!!)
                .first shouldBe "CANDIDATE"
        }

        /** [jobId]'s row set back by hand to one not aborted (as the reused-run case sets the warehouse): the age check alone stands. */
        fun unAbort(
            h: Harness,
            jobId: String,
        ) = h.state.tx { putJob(job(jobId)!!.copy(status = JobStatus.JOB_RUNNING)) }

        class G1ThenG2(
            val h: Harness,
            val g1: StepRow,
            val g2: StepRow,
            val job2: String,
        )

        /** The starting state: job 1's g1 chunk run live through PromoteRun, job 1 aborted, job 2 run to the end. */
        fun g1ThenG2(): G1ThenG2 {
            val (_, h, first) = candidate()
            val g1 = h.steps(firstPlan(h, first)).first { it.family == "chunk-recursive" }
            h.lifecycle.promoteRun(g1.runId!!)
            h.lifecycle.abort(first)
            val second = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            return G1ThenG2(h, g1, counterpartIn(h, second.jobId, g1), second.jobId)
        }

        /** g1's run superseded by g2's, in the warehouse and the pipeline, and g2's chunk and embed runs the only ACTIVE. */
        fun G1ThenG2.supersededOnce() {
            h.store.runState
                .getValue(g1.runId!!)
                .first shouldBe "SUPERSEDED"
            h.state.tx { run(g1.runId!!)!!.supersededBy } shouldBe g2.runId
            activeAt(h, g2) shouldBe listOf(g2.runId)
            val embed = h.steps(g2.planId).single { it.family == "embed-chunks" && it.unitScope == g2.unitScope }
            activeAt(h, embed) shouldBe listOf(embed.runId)
        }

        "per document: supersede {old, new} per re-run step, runs flipped, live steps SUPERSEDED, done 2 → PROMOTED" {
            val (h1, h, jobId) = candidate()
            val live = h.state.tx { documents().associate { it.documentId to it.planId } }
            val promoted = h.lifecycle.promoteJob(jobId)
            promoted.status shouldBe JobStatus.JOB_PROMOTED
            promoted.done shouldBe 2
            for ((documentId, livePlan) in live) {
                val g1 = h.state.tx { document(documentId, "1")!!.planId }
                g1 shouldBe Planner.documentPlanId(documentId, "1", "g1")
                val pairs =
                    h.steps(g1).filter { !it.reused }.map { s ->
                        h.steps(livePlan).first { it.family == s.family && it.unitScope == s.unitScope }.runId to
                            s.runId!!
                    }
                pairs.map { it.second.substringBefore('.') }.toSet() shouldBe setOf(g1)
                h.store.superseded shouldContainAll pairs
                pairs.forEach { (old, new) ->
                    h.store.runState
                        .getValue(new)
                        .first shouldBe "ACTIVE"
                    h.store.runState
                        .getValue(old!!)
                        .first shouldBe "SUPERSEDED"
                    h.state.tx { run(new)!!.visibility } shouldBe "ACTIVE"
                    h.state.tx { run(old)!!.supersededBy } shouldBe new
                }
                h1
                    .steps(
                        livePlan,
                    ).filter { it.family in setOf("chunk-recursive", "embed-chunks") }
                    .map { it.state }
                    .toSet() shouldBe
                    setOf(StepState.STEP_SUPERSEDED)
                h1
                    .steps(livePlan)
                    .filter { it.family == "chunk-sentence" }
                    .map { it.state }
                    .toSet() shouldBe
                    setOf(StepState.STEP_DONE)
            }
            // PromoteJob again: nothing to do, nothing superseded twice
            val calls = h.store.superseded.size
            h.lifecycle.promoteJob(jobId).status shouldBe JobStatus.JOB_PROMOTED
            h.store.superseded.size shouldBe calls
        }

        "a store 5xx on document 3: 1–2 promoted, 3 untouched, JOB_RUNNING; a retry resumes at 3, no pair twice" {
            val (_, h, jobId) = candidate(third = true)
            val third = Planner.documentPlanId("sheet:HL-2040:cs", "1", "g1")
            var seen = 0
            h.store.supersedeFails = { _, new ->
                if (new.startsWith("$third.") && ++seen == 2) StoreException(503, "store/http-503", "down") else null
            }
            val e = shouldThrow<LifecycleException> { h.lifecycle.promoteJob(jobId) }
            e.slug shouldBe "job/promote-interrupted"
            e.kind shouldBe LifecycleException.Kind.UNAVAILABLE
            val job = h.lifecycle.job(jobId)
            job.status shouldBe JobStatus.JOB_RUNNING
            job.done shouldBe 2
            h.lifecycle
                .affectedSet(jobId)
                .second
                .associate { it.documentId to it.state } shouldBe
                mapOf(
                    "sheet:HL-1001:de" to "promoted",
                    "sheet:HL-1001:en" to "promoted",
                    "sheet:HL-2040:cs" to "planned",
                )
            h.state.tx { document("sheet:HL-2040:cs", "1")!!.planId } shouldBe
                Planner.documentPlanId("sheet:HL-2040:cs", "1", "g0")
            // the retry: document 3's first pair was flipped already — it is read through /runs/states, not sent again
            h.store.supersedeFails = null
            h.lifecycle.promoteJob(jobId).let {
                it.status shouldBe JobStatus.JOB_PROMOTED
                it.done shouldBe 3
            }
            h.store.superseded
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .shouldBeEmpty()
            h.state.tx { document("sheet:HL-2040:cs", "1")!!.planId } shouldBe third
        }

        "a candidate plan that is not COMPLETE is not promoted yet" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.lifecycle.promoteJob(job.jobId).let {
                it.done shouldBe 0
                it.status shouldBe JobStatus.JOB_RUNNING
            }
            h.store.superseded.shouldBeEmpty()
        }

        /** A copy of the PX pack with chunk-sentence's twin as a mentor in mini-rag; [v2] bumps it with chunk-recursive. */
        fun mentored(v2: Boolean = false): Path {
            val root = TestPack.copy()
            val twin =
                root
                    .resolve("processors/chunk-sentence.yaml")
                    .toFile()
                    .readText()
                    .replace("family: chunk-sentence", "family: chunk-sentence-mentor")
                    .replace("role: primary", "role: mentor")
            root
                .write("processors/chunk-sentence-mentor.yaml", twin)
                .edit(
                    "pack.yaml",
                ) { it.replace("chunk-sentence, lemmatize", "chunk-sentence, chunk-sentence-mentor, lemmatize") }
            if (v2) {
                for (family in listOf("chunk-recursive", "chunk-sentence-mentor")) {
                    root.edit("processors/$family.yaml") { it.replace("version: 1", "version: 2") }
                }
            }
            return root
        }

        fun Harness.failing(vararg families: String): (WorkItem) -> Completion =
            { item ->
                if (item.family in families) {
                    Completion(
                        item.runId,
                        item.stepId,
                        CompletionStatus.FAILED,
                        error = "answer/empty",
                        permanent = true,
                    )
                } else {
                    docproc(item)
                }
            }

        "a failed mentor step does not hold the document: promoted, the plan still PARTIAL" {
            val h1 = Harness(PackLoader.load(mentored()))
            Reprocessing.sheets(h1)
            val pack = PackLoader.load(mentored(v2 = true))
            val h = Harness(pack, shared = h1)
            val job =
                h.lifecycle.approve(
                    h.lifecycle
                        .detectChanges()
                        .single()
                        .jobId,
                )
            h.runToEnd(h.failing("chunk-sentence-mentor"))
            val g1 =
                h.lifecycle
                    .affectedSet(job.jobId)
                    .second
                    .map { it.planId!! }
            g1.size shouldBe 2
            g1.forEach { h.plan(it).status shouldBe PlanStatus.PLAN_PARTIAL }

            h.lifecycle.promoteJob(job.jobId).let {
                it.status shouldBe JobStatus.JOB_PROMOTED
                it.done shouldBe 2
            }
            h.state.tx { documents().map { it.planId } }.toSet() shouldBe g1.toSet()
            for (planId in g1) {
                h.plan(planId).status shouldBe PlanStatus.PLAN_PARTIAL
                val steps = h.steps(planId)
                steps.filter { it.family == "chunk-recursive" }.also { it.shouldNotBeEmpty() }.forEach {
                    activeAt(h, it) shouldBe listOf(it.runId)
                }
                steps.filter { it.family == "chunk-sentence-mentor" }.also { it.shouldNotBeEmpty() }.forEach {
                    it.state shouldBe StepState.STEP_FAILED
                    it.visibility shouldBe "SHADOW"
                    it.error shouldBe "answer/empty"
                    activeAt(h, it).shouldBeEmpty()
                }
            }
            // the failed mentor is at the pack's version: the next boot finds no change
            Harness(pack, shared = h).lifecycle.detectChanges().shouldBeEmpty()
        }

        "a failed step of a primary family holds the document, with a failed mentor beside it too" {
            for (failed in listOf(arrayOf("chunk-recursive"), arrayOf("chunk-recursive", "chunk-sentence-mentor"))) {
                val h1 = Harness(PackLoader.load(mentored()))
                Reprocessing.sheets(h1)
                val live = h1.state.tx { documents().associate { it.documentId to it.planId } }
                val h = Harness(PackLoader.load(mentored(v2 = true)), shared = h1)
                val job =
                    h.lifecycle.approve(
                        h.lifecycle
                            .detectChanges()
                            .single()
                            .jobId,
                    )
                h.runToEnd(h.failing(*failed))

                h.lifecycle.promoteJob(job.jobId).let {
                    it.status shouldBe JobStatus.JOB_RUNNING
                    it.done shouldBe 0
                }
                h.state.tx { documents().associate { it.documentId to it.planId } } shouldBe live
                h.store.superseded.shouldBeEmpty()
            }
        }

        "a subject's failed mentor step does not hold its round" {
            fun pack(v2: Boolean): Pack {
                val root = TestPack.copy()
                val twin =
                    root
                        .resolve("processors/consolidate-review.yaml")
                        .toFile()
                        .readText()
                        .replace("family: consolidate-review", "family: consolidate-review-mentor")
                        .replace("role: primary", "role: mentor")
                root
                    .write("processors/consolidate-review-mentor.yaml", twin)
                    .edit("pack.yaml") {
                        it.replace(
                            "    - consolidate-review\n",
                            "    - consolidate-review\n    - consolidate-review-mentor\n",
                        )
                    }
                if (v2) {
                    for (family in listOf("consolidate-review", "consolidate-review-mentor")) {
                        root.edit("processors/$family.yaml") { it.replace("version: 1", "version: 2") }
                    }
                }
                return PackLoader.load(root)
            }
            val h1 = Harness(pack(v2 = false))
            val subject = h1.register(Registrations.of("review-001.en")).document.subjectId
            h1.runToEnd()
            val h = Harness(pack(v2 = true), shared = h1)
            val job =
                h.lifecycle.approve(
                    h.lifecycle
                        .detectChanges()
                        .single()
                        .jobId,
                )
            h.runToEnd(h.failing("consolidate-review-mentor"))
            val round = h.state.tx { plansOfSubject(subject, "g1", PlanRow.KIND_SUBJECT) }.single()
            h.plan(round.planId).status shouldBe PlanStatus.PLAN_PARTIAL

            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            val steps = h.steps(round.planId).associateBy { it.family }
            h.state.tx { run(steps.getValue("consolidate-review").runId!!)!! }.visibility shouldBe "ACTIVE"
            steps.getValue("consolidate-review-mentor").state shouldBe StepState.STEP_FAILED
        }

        "a primary demoted to mentor is retired in the warehouse although its first mentor run failed" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val oldRuns =
                h1.state
                    .tx { documents().flatMap { steps(it.planId) } }
                    .filter { it.family == "chunk-sentence" }
                    .mapNotNull { it.runId }
            oldRuns.shouldNotBeEmpty()
            val demoted =
                PackLoader.load(
                    TestPack.copy().edit(
                        "processors/chunk-sentence.yaml",
                    ) { it.replace("role: primary", "role: mentor") },
                )
            val h = Harness(demoted, shared = h1)
            val job =
                h.lifecycle.approve(
                    h.lifecycle
                        .detectChanges()
                        .single()
                        .jobId,
                )
            h.runToEnd(h.failing("chunk-sentence"))
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            oldRuns
                .map {
                    h.store.runState
                        .getValue(it)
                        .first
                }.toSet() shouldBe setOf("SUPERSEDED")
        }

        "PromoteRun: one candidate run active, the live one superseded; the job's counters untouched" {
            val (_, h, jobId) = candidate()
            val g1 =
                h.lifecycle
                    .affectedSet(jobId)
                    .second
                    .first()
                    .planId!!
            val step = h.steps(g1).first { it.family == "chunk-recursive" }
            val run = h.lifecycle.promoteRun(step.runId!!)
            run.visibility shouldBe "ACTIVE"
            run.runId shouldBe step.runId
            h.store.runState
                .getValue(step.runId!!)
                .first shouldBe "ACTIVE"
            h.store.superseded shouldHaveSize 2 // the chunk run's live counterpart, and its embed run's
            h.lifecycle.job(jobId).done shouldBe 0
            shouldThrow<LifecycleException> { h.lifecycle.promoteRun(step.runId!!) }.slug shouldBe "run/not-candidate"
        }

        "an aborted job's g1 run is job/aborted once g2 is live; the stale check is the backstop (run/stale)" {
            val (_, h, first) = candidate()
            val g1 =
                h.lifecycle
                    .affectedSet(first)
                    .second
                    .first()
                    .planId!!
            val stale = h.steps(g1).first { it.family == "chunk-recursive" }
            h.lifecycle.abort(first)
            val second = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            second.generation shouldBe "g2"
            h.runToEnd()
            h.lifecycle.promoteJob(second.jobId).status shouldBe JobStatus.JOB_PROMOTED
            // g1 is CANDIDATE and DONE — it would promote over g2, out of the number order recovery ranks live runs by
            shouldBeAborted(h, stale, first)
            // the age check behind it: g1's job set by hand to one not aborted, its run is still older than the live one
            unAbort(h, first)
            shouldThrow<LifecycleException> { h.lifecycle.promoteRun(stale.runId!!) }.let {
                it.slug shouldBe "run/stale"
                it.message!! shouldContain "is g1; the live run ${counterpartIn(h, second.jobId, stale).runId} is g2"
            }
            h.store.runState
                .getValue(stale.runId!!)
                .first shouldBe "CANDIDATE"
        }

        "g2 live through PromoteRun alone — g1 is job/aborted, then run/stale; one ACTIVE run" {
            val (_, h, first) = candidate()
            val stale = h.steps(firstPlan(h, first)).first { it.family == "chunk-recursive" }
            h.lifecycle.abort(first)
            val second = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            val fresh = counterpartIn(h, second.jobId, stale)
            h.lifecycle.promoteRun(fresh.runId!!)
            // the document's plan is still g0's: the live run is found from the runs, not from that pointer
            val documentId = h.plan(fresh.planId).documentId
            h.state.tx { document(documentId, "1")!!.planId } shouldBe Planner.documentPlanId(documentId, "1", "g0")
            shouldBeAborted(h, stale, first)
            unAbort(h, first)
            shouldThrow<LifecycleException> { h.lifecycle.promoteRun(stale.runId!!) }.let {
                it.slug shouldBe "run/stale"
                it.message!! shouldContain "the live run ${fresh.runId} is g2"
            }
            h.store.runState
                .getValue(stale.runId!!)
                .first shouldBe "CANDIDATE"
            activeAt(h, stale) shouldBe listOf(fresh.runId)
        }

        "g1 live through PromoteRun, its job aborted — PromoteJob of g2 supersedes g1's run" {
            g1ThenG2().run {
                h.lifecycle.promoteJob(job2).status shouldBe JobStatus.JOB_PROMOTED
                supersededOnce()
            }
        }

        "g1 live through PromoteRun, its job aborted — PromoteRun of g2 supersedes g1's run" {
            g1ThenG2().run {
                h.lifecycle.promoteRun(g2.runId!!)
                supersededOnce()
            }
        }

        "a chunk run and the embed run of its unit are promoted together, whichever is asked for" {
            val (_, h, jobId) = candidate()
            val g1 =
                h.lifecycle
                    .affectedSet(jobId)
                    .second
                    .first()
                    .planId!!
            val live = h.state.tx { document(h.plan(g1).documentId, h.plan(g1).version)!!.planId } // not promoted yet

            fun stepsOf(family: String) = h.steps(g1).filter { it.family == family }.sortedBy { it.unitScope }

            fun liveRun(s: StepRow) =
                h.steps(live).first { it.family == s.family && it.unitScope == s.unitScope }.runId!!
            val (chunk, otherChunk) = stepsOf("chunk-recursive")
            val (embed, otherEmbed) = stepsOf("embed-chunks")
            embed.unitScope shouldBe chunk.unitScope

            h.lifecycle.promoteRun(chunk.runId!!).runId shouldBe chunk.runId
            for (s in listOf(chunk, embed)) {
                h.store.runState
                    .getValue(s.runId!!)
                    .first shouldBe "ACTIVE"
            }
            h.store.superseded
                .map { it.first }
                .toSet() shouldBe setOf(liveRun(chunk), liveRun(embed))
            h.state.tx { run(embed.runId!!)!! }.visibility shouldBe "ACTIVE"
            // the other unit: its embed run asked for, its chunk run comes with it
            h.lifecycle.promoteRun(otherEmbed.runId!!).runId shouldBe otherEmbed.runId
            h.store.runState
                .getValue(otherChunk.runId!!)
                .first shouldBe "ACTIVE"
            h.store.superseded
                .map { it.first }
                .toSet() shouldBe
                setOf(chunk, embed, otherChunk, otherEmbed).map { liveRun(it) }.toSet()
        }

        "the pair is refused as one — its embed step not done is run/not-done, naming that step" {
            val (_, h, jobId) = candidate()
            val g1 =
                h.lifecycle
                    .affectedSet(jobId)
                    .second
                    .first()
                    .planId!!
            val chunk = h.steps(g1).first { it.family == "chunk-recursive" }
            val embed = h.steps(g1).single { it.family == "embed-chunks" && it.unitScope == chunk.unitScope }
            h.state.tx { putStep(embed.copy(state = StepState.STEP_RUNNING)) }
            shouldThrow<LifecycleException> { h.lifecycle.promoteRun(chunk.runId!!) }.let {
                it.slug shouldBe "run/not-done"
                it.message shouldContain embed.stepId
            }
            h.store.superseded.shouldBeEmpty()
            h.store.runState
                .getValue(chunk.runId!!)
                .first shouldBe "CANDIDATE"
        }

        /** [pack]'s first sheet run live, then [candidate]'s job for [family] (at [version]) approved and run to the end. */
        fun generation(
            pack: Pack,
            candidate: Pack,
            family: String,
            version: String = "",
        ): Pair<Harness, String> {
            val h1 = Harness(pack)
            Reprocessing.sheets(h1)
            val h = Harness(candidate, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess(family, version, null, "").jobId)
            h.runToEnd()
            val g1 =
                h.lifecycle
                    .affectedSet(job.jobId)
                    .second
                    .first()
                    .planId!!
            return h to g1
        }

        fun Harness.liveOf(
            g1: String,
            s: StepRow,
        ): StepRow {
            val candidate = plan(g1)
            val live = state.tx { document(candidate.documentId, candidate.version)!!.planId }
            return steps(live).first { it.family == s.family && it.unitScope == s.unitScope }
        }

        "an embed-only generation's embed run promotes alone — its lent chunk step is the live run" {
            val (h, g1) = generation(TestPack.pack, Reprocessing.bumped("embed-chunks"), "embed-chunks")
            val embed = h.steps(g1).filter { it.family == "embed-chunks" }.minBy { it.unitScope }
            val chunk = h.steps(g1).single { it.family == "chunk-recursive" && it.unitScope == embed.unitScope }
            chunk.reused shouldBe true
            chunk.runId shouldBe h.liveOf(g1, chunk).runId // lent: the live step's run, ACTIVE

            h.lifecycle.promoteRun(embed.runId!!).visibility shouldBe "ACTIVE"
            h.state.tx { run(h.liveOf(g1, embed).runId!!)!! }.supersededBy shouldBe embed.runId
            h.state.tx { run(chunk.runId!!)!! }.let {
                it.visibility shouldBe "ACTIVE"
                it.supersededBy shouldBe null
            }
            h.store.superseded.map { it.first } shouldBe listOf(h.liveOf(g1, embed).runId)
        }

        "a mentor embed beside embed-chunks — PromoteRun(chunk run) leaves the SHADOW run untouched" {
            fun mentor(root: java.nio.file.Path) =
                root
                    .write(
                        "processors/embed-chunks-mentor.yaml",
                        root
                            .resolve("processors/embed-chunks.yaml")
                            .toFile()
                            .readText()
                            .replace("family: embed-chunks", "family: embed-chunks-mentor")
                            .replace("role: primary", "role: mentor"),
                    ).edit(
                        "pack.yaml",
                    ) { it.replace("lemmatize, embed-chunks]", "lemmatize, embed-chunks, embed-chunks-mentor]") }
            val pack = PackLoader.load(mentor(TestPack.copy()))
            val candidate =
                PackLoader.load(
                    mentor(
                        TestPack.copy(),
                    ).edit("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") },
                )
            val (h, g1) = generation(pack, candidate, "chunk-recursive")
            val chunk = h.steps(g1).filter { it.family == "chunk-recursive" }.minBy { it.unitScope }

            fun at(family: String) = h.steps(g1).single { it.family == family && it.unitScope == chunk.unitScope }
            val embed = at("embed-chunks")
            val shadow = at("embed-chunks-mentor")
            shadow.visibility shouldBe "SHADOW"

            h.lifecycle.promoteRun(chunk.runId!!).visibility shouldBe "ACTIVE"
            h.state.tx { run(embed.runId!!)!! }.visibility shouldBe "ACTIVE"
            h.state.tx { run(shadow.runId!!)!! }.visibility shouldBe "SHADOW"
            h.state.tx { step(shadow.stepId)!! }.visibility shouldBe "SHADOW"
            h.store.superseded
                .map { it.first }
                .toSet() shouldBe
                setOf(h.liveOf(g1, chunk).runId, h.liveOf(g1, embed).runId)
        }

        "a document embed over section chunks — PromoteRun(one section's chunk run) promotes them all" {
            fun document(root: java.nio.file.Path) =
                root.edit("processors/embed-chunks.yaml") { it.replace("unit: section", "unit: document") }
            val (h, g1) =
                generation(
                    PackLoader.load(document(TestPack.copy())),
                    PackLoader.load(document(Reprocessing.chunkV2Root())),
                    "chunk-recursive",
                    "2",
                )
            val chunks = h.steps(g1).filter { it.family == "chunk-recursive" }
            chunks.size shouldBe 8
            val embed = h.steps(g1).single { it.family == "embed-chunks" }
            embed.unitScope shouldBe StepRow.DOCUMENT

            h.lifecycle.promoteRun(chunks.first().runId!!).runId shouldBe chunks.first().runId
            for (s in chunks + embed) h.state.tx { run(s.runId!!)!! }.visibility shouldBe "ACTIVE"
            h.store.superseded
                .map { it.first }
                .toSet() shouldBe (chunks + embed).map { h.liveOf(g1, it).runId }.toSet()
            // chunk-sentence is no chunking embed-chunks reads: not promoted
            h.steps(g1).filter { it.family == "chunk-sentence" && !it.reused }.forEach {
                h.state.tx { run(it.runId!!)!! }.visibility shouldBe "CANDIDATE"
            }
        }

        "record-etl re-dispatched at ACTIVE for the promoted subject (a CANDIDATE one wrote its artefact only)" {
            val h1 = Harness()
            val review = h1.register(Registrations.of("review-001.en"))
            h1.runToEnd()
            h1.plan(review.planId).status shouldBe PlanStatus.PLAN_COMPLETE
            val h = Harness(Reprocessing.bumped("consolidate-review"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("consolidate-review", "", null, "").jobId)
            job.status shouldBe JobStatus.JOB_RUNNING
            h.runToEnd()
            val subject = review.document.subjectId
            val g1 = h.state.tx { plansOfSubject(subject, "g1", PlanRow.KIND_SUBJECT) }.single()
            h.steps(g1.planId).associate { it.family to it.visibility } shouldBe
                mapOf("consolidate-review" to "CANDIDATE", "records-review" to "CANDIDATE")
            h.plan(g1.planId).status shouldBe PlanStatus.PLAN_COMPLETE

            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            val etl = h.steps(g1.planId).first { it.family == "records-review" }
            etl.state shouldBe StepState.STEP_QUEUED
            etl.visibility shouldBe "ACTIVE"
            etl.attempt shouldBe 2
            h.queued("records-review").single().let {
                it.visibility shouldBe RunVisibility.ACTIVE
                it.runId shouldBe "${etl.stepId}/2"
            }
            h.steps(g1.planId).first { it.family == "consolidate-review" }.state shouldBe StepState.STEP_DONE
            h.runToEnd()
            h.plan(g1.planId).status shouldBe PlanStatus.PLAN_COMPLETE
        }

        "a record-etl whose sources wrote Verdicts only is SKIPPED — the subject's rows are kept" {
            val h = Harness()
            val review = h.register(Registrations.of("review-001.en"))
            h.runToEnd { item ->
                if (item.family == "consolidate-review") {
                    Completion(
                        item.runId,
                        item.stepId,
                        CompletionStatus.SUCCEEDED,
                        annotationIds = listOf(7),
                        verdictIds = listOf("7"),
                    )
                } else {
                    Harness.succeeded(item)
                }
            }
            val subject = h.state.tx { plansOfSubject(review.document.subjectId, "g0", PlanRow.KIND_SUBJECT) }.single()
            h.steps(subject.planId).first { it.family == "records-review" }.let {
                it.state shouldBe StepState.STEP_SKIPPED
                it.error shouldBe "record-etl/no-records"
            }
            h.queued("records-review").shouldBeEmpty()
        }

        "a step the candidate SKIPS retires its live output: an empty run supersedes it" {
            val h1 = Harness()
            val claim = h1.register(Registrations.of("claim-001.cs"))
            // classify-sections says claim_body on every section: cz-mentions runs there (its when: is true)
            h1.runToEnd { item ->
                if (item.family == "classify-sections") {
                    h1.store.loadAnnotations(
                        item.runId,
                        item.visibility,
                        item.unitIds.map {
                            StoreAnnotation(
                                unitId = it,
                                type = "SectionKind",
                                payloadJson = """{"kind":"claim_body"}""",
                                producer = "classify-sections",
                            )
                        },
                    )
                }
                Harness.succeeded(item)
            }
            val liveMentions = h1.steps(claim.planId).filter { it.family == "cz-mentions" }
            liveMentions.map { it.state }.toSet() shouldBe setOf(StepState.STEP_DONE)
            // classify-sections v2 calls every section "other": in g1 cz-mentions' when: is false
            val h = Harness(Reprocessing.bumped("classify-sections"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("classify-sections", "", null, "").jobId)
            h.runToEnd { item ->
                if (item.family == "classify-sections") {
                    h.store.loadAnnotations(
                        item.runId,
                        item.visibility,
                        item.unitIds.map {
                            StoreAnnotation(
                                unitId = it,
                                type = "SectionKind",
                                payloadJson = """{"kind":"other"}""",
                                producer = "classify-sections",
                            )
                        },
                        item.generation,
                    )
                }
                Harness.succeeded(item)
            }
            val g1 =
                h.lifecycle
                    .affectedSet(job.jobId)
                    .second
                    .single { !it.isSubject }
                    .planId!!
            h
                .steps(g1)
                .filter { it.family == "cz-mentions" }
                .map { it.state }
                .toSet() shouldBe
                setOf(StepState.STEP_SKIPPED)
            h.plan(g1).status shouldBe PlanStatus.PLAN_COMPLETE
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            for (old in liveMentions) {
                val retire =
                    h.store.superseded
                        .single { it.first == old.runId }
                        .second
                retire shouldStartWith "$g1.cz-mentions."
                retire.endsWith("/retire") shouldBe true
                h.store.runState
                    .getValue(old.runId!!)
                    .first shouldBe "SUPERSEDED"
            }
        }

        "a lemmatize job promotes — docproc records no lemmatize run; the re-armed step runs at ACTIVE" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.bumped("lemmatize"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("lemmatize", "", null, "").jobId)
            h.runToEnd()
            // docproc's lemmatize posts /load/lemmas: no runs_visibility row, in either generation
            h.store.runState.keys
                .filter { ".lemmatize." in it }
                .shouldBeEmpty()
            h.lifecycle.promoteJob(job.jobId).let {
                it.status shouldBe JobStatus.JOB_PROMOTED
                it.done shouldBe 2
            }
            h.store.superseded
                .filter { ".lemmatize." in it.second }
                .shouldBeEmpty()
            h.queued("lemmatize").shouldNotBeEmpty()
            h.queued("lemmatize").map { it.visibility }.toSet() shouldBe setOf(RunVisibility.ACTIVE)
            h.runToEnd()
            val current = h.state.tx { documents().flatMap { steps(it.planId) } }.filter { it.family == "lemmatize" }
            current.map { Triple(it.state, it.visibility, it.attempt) }.toSet() shouldBe
                setOf(Triple(StepState.STEP_DONE, "ACTIVE", 2))
        }

        "a run that loaded nothing is registered empty and flips; an unrecorded old run is not retired" {
            fun zero(h: Harness): (org.tatrman.dx.protocol.WorkItem) -> Completion =
                { item ->
                    if (item.family == "chunk-sentence") {
                        Harness.succeeded(item).copy(annotationIds = emptyList())
                    } else {
                        h.docproc(item)
                    }
                }
            // the live chunk-sentence loaded nothing (old unknown); the candidate loads output, and the reverse
            for (liveEmpty in listOf(true, false)) {
                val h1 = Harness()
                h1.register(Registrations.of("sheet-001.en"))
                if (liveEmpty) h1.runToEnd(zero(h1)) else h1.runToEnd()
                val h = Harness(Reprocessing.bumped("chunk-sentence"), shared = h1)
                val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-sentence", "", null, "").jobId)
                if (liveEmpty) h.runToEnd() else h.runToEnd(zero(h))
                h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
                val pairs = h.store.superseded.filter { ".chunk-sentence." in it.second }
                pairs.shouldNotBeEmpty()
                pairs.all { (old, _) -> (old == null) == liveEmpty } shouldBe true
                pairs
                    .map {
                        h.store.runState
                            .getValue(it.second)
                            .first
                    }.toSet() shouldBe setOf("ACTIVE")
            }
        }

        "PromoteJob before the debounced subject plan ran holds the job; then the subject is promoted" {
            val h1 = Harness()
            val review = h1.register(Registrations.of("review-001.en"))
            h1.runToEnd()
            val h = Harness(Reprocessing.bumped("consolidate-review"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("consolidate-review", "", null, "").jobId)
            val g1 = h.state.tx { plansOfSubject(review.document.subjectId, "g1", PlanRow.KIND_SUBJECT) }.single()
            h.plan(g1.planId).status shouldBe PlanStatus.PLAN_RUNNING
            // the document plan is all REUSED (COMPLETE at once) and is promoted; its subject is not done
            h.lifecycle.promoteJob(job.jobId).let {
                it.status shouldBe JobStatus.JOB_RUNNING
                it.done shouldBe 1
            }
            h.lifecycle
                .affectedSet(job.jobId)
                .second
                .single { it.isSubject }
                .state shouldBe "planned"
            h.runToEnd()
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            h.steps(g1.planId).first { it.family == "consolidate-review" }.let {
                it.visibility shouldBe "ACTIVE"
                h.store.runState
                    .getValue(it.runId!!)
                    .first shouldBe "ACTIVE"
            }
            // record-etl re-armed at ACTIVE
            h.steps(g1.planId).first { it.family == "records-review" }.let {
                it.visibility shouldBe "ACTIVE"
                it.attempt shouldBe 2
            }
            h.queued("records-review").single().visibility shouldBe RunVisibility.ACTIVE
        }

        "a subject flip that throws is retried by the next PromoteJob; a PARTIAL subject is named" {
            val h1 = Harness()
            val review = h1.register(Registrations.of("review-001.en"))
            h1.runToEnd()
            val h = Harness(Reprocessing.bumped("consolidate-review"), shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("consolidate-review", "", null, "").jobId)
            h.runToEnd()
            h.store.supersedeFails = { _, new ->
                if (new.startsWith("subject:")) StoreException(503, "store/http-503", "unavailable") else null
            }
            shouldThrow<LifecycleException> { h.lifecycle.promoteJob(job.jobId) }.slug shouldBe
                "job/promote-interrupted"
            h.lifecycle.job(job.jobId).status shouldBe JobStatus.JOB_RUNNING
            h.store.supersedeFails = null
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            val g1 = h.state.tx { plansOfSubject(review.document.subjectId, "g1", PlanRow.KIND_SUBJECT) }.single()
            h.steps(g1.planId).first { it.family == "consolidate-review" }.visibility shouldBe "ACTIVE"

            // a subject round that FAILED keeps its job RUNNING, the subject named in the job's detail
            val h2 =
                Harness(
                    Reprocessing.bumped("consolidate-review"),
                    shared =
                        Harness().also {
                            it.register(Registrations.of("review-001.en"))
                            it.runToEnd()
                        },
                )
            val job2 = h2.lifecycle.approve(h2.lifecycle.reprocess("consolidate-review", "", null, "").jobId)
            h2.runToEnd { item ->
                if (item.family == "consolidate-review") {
                    Completion(item.runId, item.stepId, CompletionStatus.FAILED, error = "boom")
                } else {
                    h2.docproc(item)
                }
            }
            h2.lifecycle.promoteJob(job2.jobId).let {
                it.status shouldBe JobStatus.JOB_RUNNING
                it.detail!! shouldStartWith "subject ${review.document.subjectId}:"
            }
        }

        "a candidate reusing a run the warehouse superseded since is refused job/stale, not a 422" {
            val (_, h, jobId) = candidate()
            val doc =
                h.lifecycle
                    .affectedSet(jobId)
                    .second
                    .first { !it.isSubject }
            val reused = h.steps(doc.planId!!).first { it.reused && it.runId in h.store.runState }
            h.store.runState[reused.runId!!] = "SUPERSEDED" to null
            shouldThrow<LifecycleException> { h.lifecycle.promoteJob(jobId) }.let {
                it.slug shouldBe "job/stale"
                it.kind shouldBe LifecycleException.Kind.PRECONDITION
            }
            h.store.superseded.shouldBeEmpty()
        }

        "a primary demoted to auditor is retired in the warehouse; a demoted lemmatize is not re-armed" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val oldRuns =
                h1.state
                    .tx { documents().flatMap { steps(it.planId) } }
                    .filter { it.family == "chunk-sentence" }
                    .mapNotNull { it.runId }
            oldRuns.shouldNotBeEmpty()
            val demoted =
                PackLoader.load(
                    TestPack
                        .copy()
                        .edit("processors/chunk-sentence.yaml") { it.replace("role: primary", "role: auditor") }
                        .edit("processors/lemmatize.yaml") { it.replace("role: primary", "role: auditor") },
                )
            val h = Harness(demoted, shared = h1)
            val job = h.lifecycle.detectChanges().single()
            h.lifecycle.approve(job.jobId)
            h.runToEnd()
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            oldRuns
                .map {
                    h.store.runState
                        .getValue(it)
                        .first
                }.toSet() shouldBe setOf("SUPERSEDED")
            val current = h.state.tx { documents().flatMap { steps(it.planId) } }
            current.filter { it.family == "chunk-sentence" }.forEach {
                it.visibility shouldBe "SHADOW"
                h.store.runState
                    .getValue(it.runId!!)
                    .first shouldBe "SHADOW"
            }
            h.queued("lemmatize").shouldBeEmpty()
            current.filter { it.family == "lemmatize" }.map { it.visibility }.toSet() shouldBe setOf("SHADOW")
        }

        "an EVALUATED no-go job is held back (job/no-go); a later go promotes it" {
            val (_, h, jobId) = candidate()
            h.lifecycle.evaluate(jobId, "no-go", "report-1").status shouldBe JobStatus.JOB_EVALUATED
            shouldThrow<LifecycleException> { h.lifecycle.promoteJob(jobId) }.slug shouldBe "job/no-go"
            h.lifecycle.job(jobId).done shouldBe 0
            h.lifecycle.evaluate(jobId, "go", "report-2")
            h.lifecycle.promoteJob(jobId).status shouldBe JobStatus.JOB_PROMOTED
        }

        // ── Aborted generation and promotion regressions ───────────────────────────────────────────────────────────────

        class AbortedG1(
            val h: Harness,
            val job1: String,
            val g1chunk: StepRow,
            val g1embed: StepRow,
            val g2embed: StepRow,
        )

        /**
         * Probes A and B: job 1 (chunk v2, g1) run to the end and aborted; job 2 embed-only (g2, its chunk step lent
         * from g0), live by PromoteJob or by PromoteRun of its embed run.
         */
        fun abortedG1ThenEmbedOnly(byPromoteJob: Boolean): AbortedG1 {
            val (h1, h, first) = candidate()
            val g1chunk = h.steps(firstPlan(h, first)).filter { it.family == "chunk-recursive" }.minBy { it.unitScope }
            val g1embed =
                h.steps(g1chunk.planId).single { it.family == "embed-chunks" && it.unitScope == g1chunk.unitScope }
            h.lifecycle.abort(first)
            val e = Harness(Reprocessing.bumped("embed-chunks"), shared = h1)
            val second = e.lifecycle.approve(e.lifecycle.reprocess("embed-chunks", "2", null, "").jobId)
            e.runToEnd()
            counterpartIn(e, second.jobId, g1chunk).reused shouldBe true
            val g2embed = counterpartIn(e, second.jobId, g1embed)
            if (byPromoteJob) {
                e.lifecycle.promoteJob(second.jobId).status shouldBe JobStatus.JOB_PROMOTED
            } else {
                e.lifecycle.promoteRun(g2embed.runId!!)
            }
            return AbortedG1(h, first, g1chunk, g1embed, g2embed)
        }

        fun auditor(family: String): Pack =
            PackLoader.load(
                TestPack.copy().edit("processors/$family.yaml") { it.replace("role: primary", "role: auditor") },
            )

        /** What [block] answers, with the WARNs [RunLifecycle] logged meanwhile. */
        fun <T> lifecycleWarns(block: () -> T): Pair<T, List<String>> {
            val logger = LoggerFactory.getLogger(RunLifecycle::class.java) as LogbackLogger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val answer = block()
                return answer to appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            } finally {
                logger.detachAppender(appender)
            }
        }

        "an embed-only g2 live by PromoteJob — PromoteRun of the aborted g1 is job/aborted" {
            abortedG1ThenEmbedOnly(byPromoteJob = true).run {
                // its chunk step's live run is g0's (g2 lent it): the age check alone would let it over g2's embed run
                shouldBeAborted(h, g1chunk, job1)
                activeAt(h, g2embed) shouldBe listOf(g2embed.runId)
                h.state.tx { run(g2embed.runId!!)!!.supersededBy } shouldBe null
            }
        }

        "an embed-only g2 live by PromoteRun — g1's chunk run and embed run: job/aborted" {
            abortedG1ThenEmbedOnly(byPromoteJob = false).run {
                shouldBeAborted(h, g1chunk, job1)
                shouldBeAborted(h, g1embed, job1)
                activeAt(h, g2embed) shouldBe listOf(g2embed.runId)
            }
        }

        "g2 re-ran chunk-sentence only — g1 is job/aborted; an embed-only g3 promotes" {
            val (h1, h, first) = candidate()
            val g1chunk = h.steps(firstPlan(h, first)).filter { it.family == "chunk-recursive" }.minBy { it.unitScope }
            h.lifecycle.abort(first)
            val sentenceV2 =
                TestPack.copy().edit(
                    "processors/chunk-sentence.yaml",
                ) { it.replace("version: 1", "version: 2") }
            val sentence = Harness(PackLoader.load(sentenceV2), shared = h1)
            val second = sentence.lifecycle.approve(sentence.lifecycle.reprocess("chunk-sentence", "", null, "").jobId)
            sentence.runToEnd()
            sentence.lifecycle.promoteJob(second.jobId).status shouldBe JobStatus.JOB_PROMOTED
            shouldBeAborted(h, g1chunk, first)
            // g2 lends g0's chunk run: had g1's superseded it, this job's lent step would be job/stale
            val embed =
                Harness(
                    PackLoader.load(
                        sentenceV2.edit("processors/embed-chunks.yaml") { it.replace("version: 1", "version: 2") },
                    ),
                    shared = h1,
                )
            val third = embed.lifecycle.approve(embed.lifecycle.reprocess("embed-chunks", "2", null, "").jobId)
            embed.runToEnd()
            embed.lifecycle.promoteJob(third.jobId).status shouldBe JobStatus.JOB_PROMOTED
        }

        "a demotion job aborted, the next one promoted — g0's ACTIVE runs are retired" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val oldRuns =
                h1.state
                    .tx { documents().flatMap { steps(it.planId) } }
                    .filter { it.family == "chunk-sentence" }
                    .mapNotNull { it.runId }
            oldRuns.shouldNotBeEmpty()
            val h = Harness(auditor("chunk-sentence"), shared = h1)
            val first =
                h.lifecycle.approve(
                    h.lifecycle
                        .detectChanges()
                        .single()
                        .jobId,
                )
            h.runToEnd()
            h.lifecycle.abort(first.jobId)
            // the aborted g1's SHADOW runs are no live runs: the second demotion pairs g0's ACTIVE ones
            val second = h.lifecycle.approve(h.lifecycle.reprocess("chunk-sentence", "", null, "").jobId)
            h.runToEnd()
            h.lifecycle.promoteJob(second.jobId).status shouldBe JobStatus.JOB_PROMOTED
            oldRuns
                .map {
                    h.store.runState
                        .getValue(it)
                        .first
                }.toSet() shouldBe setOf("SUPERSEDED")
            h.state
                .tx { documents().flatMap { steps(it.planId) } }
                .filter { it.family == "chunk-sentence" }
                .map { it.visibility }
                .toSet() shouldBe setOf("SHADOW")
        }

        "a family demoted (g1), primary again (g2) — g1's SHADOW runs superseded by g2's" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val demoted = Harness(auditor("chunk-sentence"), shared = h1)
            val first =
                demoted.lifecycle.approve(
                    demoted.lifecycle
                        .detectChanges()
                        .single()
                        .jobId,
                )
            demoted.runToEnd()
            demoted.lifecycle.promoteJob(first.jobId).status shouldBe JobStatus.JOB_PROMOTED
            val shadow =
                h1.state
                    .tx {
                        documents().flatMap {
                            steps(
                                it.planId,
                            )
                        }
                    }.filter { it.family == "chunk-sentence" }
            shadow.map { it.visibility }.toSet() shouldBe setOf("SHADOW")
            // no ACTIVE run at these scopes (g0's were retired): the live step is the current plan's SHADOW one
            val primary = Harness(shared = h1)
            val second = primary.lifecycle.approve(primary.lifecycle.reprocess("chunk-sentence", "", null, "").jobId)
            primary.runToEnd()
            primary.lifecycle.promoteJob(second.jobId).status shouldBe JobStatus.JOB_PROMOTED
            for (s in shadow) {
                val g2 = counterpartIn(primary, second.jobId, s)
                h1.store.runState
                    .getValue(s.runId!!)
                    .first shouldBe "SUPERSEDED"
                h1.state.tx { run(s.runId!!)!!.supersededBy } shouldBe g2.runId
                activeAt(h1, g2) shouldBe listOf(g2.runId)
            }
        }

        "a g0 step answered on its second attempt — PromoteJob pairs attempt 2, not 1" {
            val h1 = Harness()
            h1.register(Registrations.of("sheet-001.en"))
            var failed: String? = null
            h1.runToEnd { item ->
                if (item.family == "chunk-recursive" && failed == null) {
                    failed = item.stepId
                    Completion(item.runId, item.stepId, CompletionStatus.FAILED, error = "boom")
                } else {
                    h1.docproc(item)
                }
            }
            val step = h1.state.tx { step(failed!!)!! }
            step.state shouldBe StepState.STEP_DONE
            step.runId shouldBe "$failed/2"
            // attempt 1 was born ACTIVE (g0) and is no one's superseded: only its step's attempt says it is not live
            h1.state.tx { run("$failed/1")!! }.let {
                it.visibility shouldBe "ACTIVE"
                it.supersededBy shouldBe null
            }
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            val (promoted, warns) = lifecycleWarns { h.lifecycle.promoteJob(job.jobId) }
            promoted.status shouldBe JobStatus.JOB_PROMOTED
            // one step at the scope, at its finished attempt: not two live runs (the WARN)
            warns.filter { "live runs" in it }.shouldBeEmpty()
            val g1 = counterpartIn(h, job.jobId, step)
            h.store.runState
                .getValue("$failed/2")
                .first shouldBe "SUPERSEDED"
            h.state.tx { run("$failed/2")!!.supersededBy } shouldBe g1.runId
            h.state.tx { run("$failed/1")!!.supersededBy } shouldBe null
            activeAt(h, g1) shouldBe listOf(g1.runId)
        }

        /** classify-sections answering [kind] for every section; every item SUCCEEDED, as the SKIPS case answers. */
        fun classifyingAs(
            h: Harness,
            kind: String,
        ): (org.tatrman.dx.protocol.WorkItem) -> Completion =
            { item ->
                if (item.family == "classify-sections") {
                    h.store.loadAnnotations(
                        item.runId,
                        item.visibility,
                        item.unitIds.map {
                            StoreAnnotation(
                                unitId = it,
                                type = "SectionKind",
                                payloadJson = """{"kind":"$kind"}""",
                                producer = "classify-sections",
                            )
                        },
                        item.generation.takeIf { it != Planner.LIVE_GENERATION },
                    )
                }
                Harness.succeeded(item)
            }

        "a scope retired in g1 (SKIPPED), DONE again in g2 — promoted with no old run" {
            val h1 = Harness()
            val claim = h1.register(Registrations.of("claim-001.cs"))
            h1.runToEnd(classifyingAs(h1, "claim_body"))
            val g0 = h1.steps(claim.planId).filter { it.family == "cz-mentions" }
            g0.shouldNotBeEmpty()
            val other = Harness(Reprocessing.bumped("classify-sections"), shared = h1)
            val first = other.lifecycle.approve(other.lifecycle.reprocess("classify-sections", "", null, "").jobId)
            other.runToEnd(classifyingAs(other, "other"))
            other.lifecycle.promoteJob(first.jobId).status shouldBe JobStatus.JOB_PROMOTED
            val marks = g0.associate { it.runId!! to h1.state.tx { run(it.runId!!)!!.supersededBy } }
            marks.values.forEach { it!! shouldEndWith "/retire" }
            val v3 =
                PackLoader.load(
                    TestPack.copy().edit(
                        "processors/classify-sections.yaml",
                    ) { it.replace("version: 1", "version: 3") },
                )
            val again = Harness(v3, shared = h1)
            val second = again.lifecycle.approve(again.lifecycle.reprocess("classify-sections", "", null, "").jobId)
            again.runToEnd(classifyingAs(again, "claim_body"))
            again.lifecycle.promoteJob(second.jobId).status shouldBe JobStatus.JOB_PROMOTED
            for (s in g0) {
                val g2 = counterpartIn(again, second.jobId, s)
                h1.store.superseded shouldContain (null to g2.runId!!)
                h1.state.tx { run(s.runId!!)!!.supersededBy } shouldBe marks.getValue(s.runId!!)
                activeAt(h1, g2) shouldBe listOf(g2.runId)
            }
        }

        "a job over a document's version 2 pairs no run of its version 1" {
            fun document(root: java.nio.file.Path) =
                root.edit("processors/embed-chunks.yaml") { it.replace("unit: section", "unit: document") }

            fun embedAt(version: String) =
                PackLoader.load(
                    document(TestPack.copy()).edit("processors/embed-chunks.yaml") {
                        it.replace("version: 1", "version: $version")
                    },
                )
            val h1 = Harness(PackLoader.load(document(TestPack.copy())))
            h1.register(Registrations.of("sheet-001.en"))
            h1.runToEnd()
            val v2 = Harness(embedAt("2"), shared = h1)
            val first = v2.lifecycle.approve(v2.lifecycle.reprocess("embed-chunks", "2", null, "").jobId)
            v2.runToEnd()
            v2.lifecycle.promoteJob(first.jobId).status shouldBe JobStatus.JOB_PROMOTED
            // version 1's live run at the document scope is g1's: a higher generation than any of version 2's
            val version1 = v2.step(firstPlan(v2, first.jobId), "embed-chunks").runId!!
            v2.register(
                Registrations.of("sheet-001.en") {
                    document = document.toBuilder().setVersion("2").build()
                    content =
                        com.google.protobuf.ByteString
                            .copyFromUtf8("<html><body><h1>v2</h1><p>Two.</p></body></html>")
                },
            )
            v2.runToEnd()
            val documentId = h1.plan(firstPlan(v2, first.jobId)).documentId
            val version2 = v2.step(v2.state.tx { document(documentId, "2")!!.planId }, "embed-chunks").runId!!
            val v3 = Harness(embedAt("3"), shared = h1)
            val second = v3.lifecycle.approve(v3.lifecycle.reprocess("embed-chunks", "3", null, "").jobId)
            v3.runToEnd()
            v3.lifecycle.promoteJob(second.jobId).status shouldBe JobStatus.JOB_PROMOTED
            v3.store.superseded.map { it.first } shouldNotContain version1
            v3.store.runState
                .getValue(version1)
                .first shouldBe "ACTIVE"
            v3.store.runState
                .getValue(version2)
                .first shouldBe "SUPERSEDED"
        }

        "more live runs of a family than one page — every page read, every scope paired" {
            val (_, h, jobId) = candidate()
            // a page of 0 would never come back short
            shouldThrow<IllegalArgumentException> {
                RunLifecycle(h.pack, h.planner, h.dispatcher, h.state, h.store, runsPage = 0)
            }
            val paged = RunLifecycle(h.pack, h.planner, h.dispatcher, h.state, h.store, runsPage = 3)
            val live = h.state.tx { documents().flatMap { steps(it.planId) } }.filter { it.family == "chunk-recursive" }
            live
                .groupingBy { h.plan(it.planId).documentId }
                .eachCount()
                .values
                .max() shouldBeGreaterThan 3
            paged.promoteJob(jobId).status shouldBe JobStatus.JOB_PROMOTED
            live
                .map {
                    h.store.runState
                        .getValue(it.runId!!)
                        .first
                }.toSet() shouldBe setOf("SUPERSEDED")
        }

        // ── go / no-go ───────────────────────────────────────────────────────────────────

        "a no-go job's run is job/no-go; evaluated go, the same run promotes" {
            val (_, h, jobId) = candidate()
            val s = h.steps(firstPlan(h, jobId)).filter { it.family == "chunk-recursive" }.minBy { it.unitScope }
            h.lifecycle.evaluate(jobId, "no-go", "report-1")
            shouldThrow<LifecycleException> { h.lifecycle.promoteRun(s.runId!!) }.let {
                it.slug shouldBe "job/no-go"
                it.message!! shouldContain "${s.runId} is of $jobId, evaluated no-go (report-1): EvaluateJob{go}"
            }
            h.state.tx { run(s.runId!!)!!.visibility } shouldBe "CANDIDATE"
            h.store.runState
                .getValue(s.runId!!)
                .first shouldBe "CANDIDATE"
            h.lifecycle.evaluate(jobId, "go", "report-2")
            h.lifecycle.promoteRun(s.runId!!).visibility shouldBe "ACTIVE"
            h.store.runState
                .getValue(s.runId!!)
                .first shouldBe "ACTIVE"
        }
    })
