// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.pgmq.Queues

/**
 * `Reprocess(family, version, scope)`: an estimated job, refused promotion before approval, and the
 * approved job's candidate generation — the affected steps CANDIDATE on the lo lane reading their generation only,
 * the rest REUSED by reference (no work item).
 */
class ReprocessSpec :
    StringSpec({
        "Reprocess(chunk-recursive, 2) → JOB_ESTIMATED: 2 documents, cost = documents × max_cost × steps-per-document" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val sections =
                h1.state.tx {
                    documents().map { d ->
                        steps(d.planId).count { it.family == "chunk-recursive" }
                    }
                }
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.reprocess("chunk-recursive", "2", null, "")
            job.status shouldBe JobStatus.JOB_ESTIMATED
            job.documents shouldBe 2
            job.generation shouldBe "" // taken at approval
            job.costEstimateUsd shouldBe (sections.sum() * 0.01 plusOrMinus 1e-9)
            val (change, docs) = h.lifecycle.affectedSet(job.jobId)
            change.familiesTransitive shouldBe listOf("chunk-recursive", "embed-chunks")
            docs.map { it.documentId } shouldBe listOf("sheet:HL-1001:en", "sheet:HL-2040:cs")
            // nothing runs before approval
            h.queued("chunk-recursive").shouldBeEmpty()
        }

        "PromoteJob before approval: job/not-approved; an unloaded version, a split, a hi lane: refused" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.reprocess("chunk-recursive", "", null, "")
            shouldThrow<LifecycleException> { h.lifecycle.promoteJob(job.jobId) }.slug shouldBe "job/not-approved"
            shouldThrow<LifecycleException> { h.lifecycle.reprocess("chunk-recursive", "1", null, "") }.slug shouldBe
                "reprocess/version-not-loaded"
            shouldThrow<LifecycleException> { h.lifecycle.reprocess("split", "", null, "") }.slug shouldBe
                "reprocess/split"
            shouldThrow<LifecycleException> { h.lifecycle.reprocess("chunk-recursive", "", null, "hi") }.slug shouldBe
                "reprocess/priority"
            shouldThrow<LifecycleException> { h.lifecycle.reprocess("nope", "", null, "") }.slug shouldBe
                "reprocess/unknown-family"
            shouldThrow<LifecycleException> {
                h.lifecycle.reprocess(
                    "chunk-recursive",
                    "",
                    """{"feeds":"x"}""",
                    "",
                )
            }.slug shouldBe
                "reprocess/scope"
        }

        "approved: g1 plans, the affected steps CANDIDATE on work_chunk_recursive (lo), the rest REUSED by reference" {
            val h1 = Harness()
            val assets = Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            job.status shouldBe JobStatus.JOB_RUNNING
            job.generation shouldBe "g1"
            val (_, docs) = h.lifecycle.affectedSet(job.jobId)
            docs.map { it.state } shouldBe listOf("planned", "planned")
            val g1 = h.plan(docs.first().planId!!)
            g1.generation shouldBe "g1"
            g1.rerun shouldBe listOf("chunk-recursive", "embed-chunks")
            val live = h.steps(assets.first().planId).associateBy { it.family to it.unitScope }
            for (s in h.steps(g1.planId)) {
                when (s.family) {
                    "chunk-recursive", "embed-chunks" -> {
                        s.reused shouldBe false
                        s.visibility shouldBe "CANDIDATE"
                    }
                    else -> {
                        s.reused shouldBe true
                        s.state shouldBe live.getValue(s.family to s.unitScope).state
                        s.runId shouldBe live.getValue(s.family to s.unitScope).runId
                    }
                }
            }
            h
                .steps(g1.planId)
                .filter { it.family == "chunk-recursive" }
                .map { it.state }
                .toSet() shouldBe
                setOf(StepState.STEP_QUEUED)
            // the lo lane only, never _hi; the generation read hides the live output of what it re-runs
            h.state.messages(Queues.work("chunk-recursive", hi = true)).shouldBeEmpty()
            val items = h.queued("chunk-recursive")
            items.shouldHaveSize(
                h.steps(g1.planId).count { it.family == "chunk-recursive" } +
                    h.steps(docs[1].planId!!).count { it.family == "chunk-recursive" },
            )
            items.map { it.priority }.toSet() shouldBe setOf("lo")
            items.map { it.visibility }.toSet() shouldBe setOf(RunVisibility.CANDIDATE)
            items.map { it.consume.visibility }.toSet() shouldBe setOf("active+generation")
            items.first().consume.generationProducers shouldBe listOf("chunk-recursive", "embed-chunks")
            // reused steps make no work item
            h.queued("chunk-sentence").shouldBeEmpty()
            h.queued("lemmatize").shouldBeEmpty()
            // the documents keep their live plan until promotion
            h.state.tx { document("sheet:HL-1001:en", "1")!!.planId } shouldBe assets.first().planId
        }

        "the candidate generation runs to COMPLETE; the live plans are untouched" {
            val h1 = Harness()
            val assets = Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            h.lifecycle.affectedSet(job.jobId).second.forEach {
                h.plan(it.planId!!).status shouldBe
                    PlanStatus.PLAN_COMPLETE
            }
            assets.forEach { a ->
                h.plan(a.planId).status shouldBe PlanStatus.PLAN_COMPLETE
                h.steps(a.planId).none { it.state == StepState.STEP_SUPERSEDED } shouldBe true
            }
            // every candidate run is recorded CANDIDATE in the warehouse, in g1
            h.store.runState
                .filterValues { it.second == "g1" }
                .values
                .map { it.first }
                .toSet() shouldBe
                setOf("CANDIDATE")
        }

        "a pack reload detects the change: one job, JOB_ESTIMATED (embed-chunks is covered), never run" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val jobs = h.lifecycle.detectChanges()
            jobs.map { it.family to it.status } shouldBe listOf("chunk-recursive" to JobStatus.JOB_ESTIMATED)
            h.lifecycle.detectChanges().shouldBeEmpty() // an open job has it
            Harness(shared = h1).lifecycle.detectChanges().shouldBeEmpty() // the same pack: no change
        }

        "a role change is a change: a mentor promoted to primary without a version bump" {
            val h1 = Harness()
            h1.register(Registrations.of("review-001.en"))
            h1.runToEnd()
            val promoted =
                PackLoader.load(
                    TestPack.copy().edit(
                        "processors/llm-mentions.yaml",
                    ) { it.replace("role: mentor", "role: residual") },
                )
            val h = Harness(promoted, shared = h1)
            h.lifecycle.detectChanges().map { it.family } shouldContainExactlyInAnyOrder listOf("llm-mentions")
        }

        "REUSED keys on (version hash, visibility): a live step of another hash re-runs even outside the change" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            // chunk-sentence's live steps carry another hash than the pack's: they cannot be lent
            h1.state.tx {
                documents().forEach { d ->
                    steps(
                        d.planId,
                    ).filter { it.family == "chunk-sentence" }.forEach { putStep(it.copy(versionHash = "sha256:old")) }
                }
            }
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            val g1 =
                h.plan(
                    h.lifecycle
                        .affectedSet(job.jobId)
                        .second
                        .first()
                        .planId!!,
                )
            g1.rerun shouldContainExactlyInAnyOrder listOf("chunk-recursive", "chunk-sentence", "embed-chunks")
            h.steps(g1.planId).filter { it.family == "chunk-sentence" }.none { it.reused } shouldBe true
            h.steps(g1.planId).first { it.family == "split" }.let {
                it.reused shouldBe true
                it.unitScope shouldBe StepRow.DOCUMENT
            }
        }

        "a docwh-pipeline release moves split's hash — a later reprocess still plans, the split REUSED" {
            val h1 = Harness(PackLoader.load(TestPack.copy(), mapOf("pipeline" to "0.11.6")))
            Reprocessing.sheets(h1)
            val upgraded =
                PackLoader.load(
                    TestPack.copy().edit("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") },
                    mapOf("pipeline" to "0.11.7"),
                )
            val h = Harness(upgraded, shared = h1)
            val liveSplit = h.state.tx { documents().map { steps(it.planId).single { s -> s.family == "split" } } }
            liveSplit.forEach {
                it.versionHash shouldBe
                    h1.pack.processors
                        .getValue("split")
                        .versionHash
            }
            // the boot opens one job — chunk-recursive, and the pipeline-hosted families the release moved — and none
            // for the split (its readers are not re-run for it)
            val detected = h.lifecycle.detectChanges().single()
            h.lifecycle.affectedSet(detected.jobId).first.let {
                it.family shouldBe "chunk-recursive"
                it.familiesTransitive.filter { f -> f == "split" }.shouldBeEmpty()
            }
            val job = h.lifecycle.approve(detected.jobId)
            h.lifecycle
                .affectedSet(job.jobId)
                .second
                .map { it.state }
                .toSet() shouldBe setOf("planned")
            val g1 =
                h.lifecycle
                    .affectedSet(job.jobId)
                    .second
                    .map { it.planId!! }
            g1.forEach { planId ->
                h.steps(planId).single { it.family == "split" }.let {
                    it.reused shouldBe true
                    // the plan shows what the tree was built with: the live split's own hash
                    it.versionHash shouldBe
                        h1.pack.processors
                            .getValue("split")
                            .versionHash
                }
            }
            h.runToEnd()
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
        }

        "a job whose documents are all skipped closes on its first advance, nothing promoted" {
            val h1 = Harness()
            h1.register(Registrations.of("sheet-001.en")) // never run: its live plan has not split
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            job.status shouldBe JobStatus.JOB_PROMOTED
            job.done shouldBe 0
            job.detail!! shouldContain "nothing to promote"
            h.lifecycle
                .affectedSet(job.jobId)
                .second
                .map { it.state } shouldBe listOf("skipped")
        }

        "a second Reprocess over the same documents is refused job/overlap, naming the open job" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(shared = h1)
            val a = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "", null, "").jobId)
            shouldThrow<LifecycleException> { h.lifecycle.reprocess("embed-chunks", "", null, "") }.let {
                it.slug shouldBe "job/overlap"
                it.message!! shouldContain a.jobId
            }
            h.lifecycle.abort(a.jobId)
            h.lifecycle.reprocess("embed-chunks", "", null, "").status shouldBe JobStatus.JOB_ESTIMATED
        }

        "two families bumped at one boot → one job listing both; ApproveJob refuses an overlap" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val explicit = Harness(shared = h1).lifecycle.reprocess("chunk-recursive", "", null, "")
            Harness(shared = h1).lifecycle.approve(explicit.jobId).status shouldBe JobStatus.JOB_RUNNING
            val both =
                PackLoader.load(
                    TestPack
                        .copy()
                        .edit("processors/chunk-sentence.yaml") { it.replace("version: 1", "version: 2") }
                        .edit("processors/lemmatize.yaml") { it.replace("version: 1", "version: 2") },
                )
            val h = Harness(both, shared = h1)
            val detected = h.lifecycle.detectChanges().single()
            h.lifecycle.affectedSet(detected.jobId).first.let { change ->
                change.familiesTransitive shouldContainAll listOf("chunk-sentence", "lemmatize")
                // both are the change's roots (its abort keeps both from being detected again), not one root widened
                // by the other's un-lendable steps
                change.roots.map { it.substringBefore('@') } shouldContainExactlyInAnyOrder
                    listOf("chunk-sentence", "lemmatize")
            }
            detected.detail!! shouldContain "one change for 2 families"
            shouldThrow<LifecycleException> { h.lifecycle.approve(detected.jobId) }.message!! shouldContain
                explicit.jobId
            h.lifecycle.abort(explicit.jobId)
            h.lifecycle.approve(detected.jobId).status shouldBe JobStatus.JOB_RUNNING
        }

        "of two ESTIMATED jobs over one document, the first approved runs; the other approves after it" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            // boot 1: chunk-recursive v2 → J1, ESTIMATED; boot 2, before J1 is approved, also bumps chunk-sentence → J2
            val j1 = Harness(Reprocessing.chunkV2, shared = h1).lifecycle.detectChanges().single()
            val both =
                PackLoader.load(
                    TestPack
                        .copy()
                        .edit("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") }
                        .edit("processors/chunk-sentence.yaml") { it.replace("version: 1", "version: 2") },
                )
            val h = Harness(both, shared = h1)
            val j2 = h.lifecycle.detectChanges().single()
            j2.jobId shouldBe "job-2"
            // approval takes the reservation: J1 runs, J2's approval names it
            h.lifecycle.approve(j1.jobId).status shouldBe JobStatus.JOB_RUNNING
            shouldThrow<LifecycleException> { h.lifecycle.approve(j2.jobId) }.let {
                it.slug shouldBe "job/overlap"
                it.message!! shouldContain "${j1.jobId} (JOB_RUNNING)"
                it.message!! shouldContain "its estimate counts them"
            }
            h.state.tx { job(j2.jobId)!!.status } shouldBe JobStatus.JOB_ESTIMATED
            h.runToEnd()
            h.lifecycle.promoteJob(j1.jobId).status shouldBe JobStatus.JOB_PROMOTED
            // an explicit Reprocess still sees the pending one
            shouldThrow<LifecycleException> {
                h.lifecycle.reprocess(
                    "embed-chunks",
                    "",
                    null,
                    "",
                )
            }.message!! shouldContain
                "${j2.jobId} (JOB_ESTIMATED)"
            h.lifecycle.approve(j2.jobId).status shouldBe JobStatus.JOB_RUNNING
            h.runToEnd()
            h.lifecycle.promoteJob(j2.jobId).status shouldBe JobStatus.JOB_PROMOTED
        }

        "approved out of order, the job approved last has the higher generation — recovery plans it" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            // boot 1: lemmatize v2 → J1; boot 2, before J1 is approved: chunk-recursive v2 as well → J2
            val j1 = Harness(Reprocessing.bumped("lemmatize"), shared = h1).lifecycle.detectChanges().single()
            val both =
                PackLoader.load(
                    TestPack
                        .copy()
                        .edit("processors/lemmatize.yaml") { it.replace("version: 1", "version: 2") }
                        .edit("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") },
                )
            val h = Harness(both, shared = h1)
            val j2 = h.lifecycle.detectChanges().single()
            j1.generation shouldBe ""
            j2.generation shouldBe ""
            // R1: an ESTIMATED job holds nothing — the operator approves J2 first, and J1 after J2 is promoted
            h.lifecycle.approve(j2.jobId).generation shouldBe "g1"
            h.runToEnd()
            h.lifecycle.promoteJob(j2.jobId).status shouldBe JobStatus.JOB_PROMOTED
            h.lifecycle.approve(j1.jobId).generation shouldBe "g2"
            h.runToEnd()
            h.lifecycle.promoteJob(j1.jobId).status shouldBe JobStatus.JOB_PROMOTED
            // the re-armed lemmatize runs at ACTIVE: until it has, J1's generation has no live run to rank (the
            // warehouse holds J2's lemmas), and recovery rightly plans J2's
            h.runToEnd()
            val live = h.state.tx { documents().associate { it.documentId to it.planId } }
            live.forEach { (doc, planId) ->
                val d = h.state.tx { documents().single { it.documentId == doc } }
                planId shouldBe Planner.documentPlanId(doc, d.version, "g2")
            }
            val liveLemmatize =
                h.state
                    .tx { documents().flatMap { steps(it.planId) } }
                    .filter { it.family == "lemmatize" }
                    .map { it.runId }
                    .toSet()
            // the pipeline DB is lost: recovery ranks the live runs by generation number — J1's are the newest
            val r = Harness(both, shared = h, lostState = true)
            r.recovery.run()
            r.state.tx { documents().associate { it.documentId to it.planId } } shouldBe live
            r.state
                .tx { documents().flatMap { steps(it.planId) } }
                .filter { it.family == "lemmatize" }
                .map { it.runId }
                .toSet() shouldBe liveLemmatize
        }

        "the boot skips a document that has not split — no job that would close empty" {
            val h1 = Harness()
            h1.register(Registrations.of("sheet-001.en")) // never run: its live plan has not split
            Harness(Reprocessing.chunkV2, shared = h1).lifecycle.detectChanges().shouldBeEmpty()
            val h2 = Harness()
            h2.register(Registrations.of("sheet-002.cs"))
            h2.runToEnd()
            h2.register(Registrations.of("sheet-001.en")) // registered after the run: not split
            val job = Harness(Reprocessing.chunkV2, shared = h2).lifecycle.detectChanges().single()
            job.documents shouldBe 1
            Harness(Reprocessing.chunkV2, shared = h2)
                .lifecycle
                .affectedSet(job.jobId)
                .second
                .map { it.documentId } shouldBe listOf("sheet:HL-2040:cs")
        }

        "after a promotion the boot opens no job again (an older version keeps the old hash)" {
            val h1 = Harness()
            h1.register(Registrations.of("sheet-001.en"))
            h1.runToEnd()
            h1.clock.advance(60)
            h1.register(
                Registrations.of("sheet-002.cs") {
                    document =
                        document
                            .toBuilder()
                            .setDocumentId("sheet:HL-1001:en")
                            .setVersion("2")
                            .build()
                },
            )
            h1.runToEnd()
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            Harness(Reprocessing.chunkV2, shared = h1).lifecycle.detectChanges().shouldBeEmpty()
        }

        "an aborted change is not detected again at the next boot; an explicit Reprocess still is" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.detectChanges().single()
            h.lifecycle.abort(job.jobId).detail!! shouldContain "does not open this change again"
            Harness(Reprocessing.chunkV2, shared = h1).lifecycle.detectChanges().shouldBeEmpty()
            h.lifecycle.reprocess("chunk-recursive", "2", null, "").status shouldBe JobStatus.JOB_ESTIMATED
        }

        "Reprocess of one family brings the other un-lendable families into the change and estimate" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val alone = Harness(Reprocessing.chunkV2, shared = h1).lifecycle.reprocess("chunk-recursive", "2", null, "")
            Harness(shared = h1).lifecycle.abort(alone.jobId)
            val both =
                PackLoader.load(
                    TestPack
                        .copy()
                        .edit("processors/chunk-recursive.yaml") {
                            it.replace("version: 1", "version: 2").replace(
                                "budget: { timeout_s: 30, retries: 2 }",
                                "budget: { max_cost_per_run_usd: 0.01, timeout_s: 30, retries: 2 }",
                            )
                        }.edit("processors/chunk-sentence.yaml") {
                            it.replace("version: 1", "version: 2").replace(
                                "budget: { timeout_s: 30, retries: 2 }",
                                "budget: { max_cost_per_run_usd: 0.02, timeout_s: 30, retries: 2 }",
                            )
                        },
                )
            val h = Harness(both, shared = h1)
            val job = h.lifecycle.reprocess("chunk-recursive", "2", null, "")
            h.lifecycle
                .affectedSet(job.jobId)
                .first.familiesTransitive shouldContainAll
                listOf("chunk-recursive", "embed-chunks", "chunk-sentence")
            job.costEstimateUsd shouldBeGreaterThan alone.costEstimateUsd
        }

        "a scope key that is not an array of strings is refused, never read as the whole feed" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            for (scope in listOf("""{"documentIds":"x"}""", """{"subjectIds":[1]}""", """{"feed":7}""")) {
                shouldThrow<LifecycleException> { h.lifecycle.reprocess("chunk-recursive", "2", scope, "") }.let {
                    it.slug shouldBe "reprocess/scope"
                    it.kind shouldBe LifecycleException.Kind.INVALID
                }
            }
            h.state.tx { jobs(10) }.shouldBeEmpty()
        }
    })
