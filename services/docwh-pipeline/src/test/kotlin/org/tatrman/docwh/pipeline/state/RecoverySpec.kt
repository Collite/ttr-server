// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.state

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.catalog.CatalogLineage
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.runs.Reprocessing
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.pgmq.Queues

/**
 * Recovery: the pipeline DB is lost; the catalogue (lineage) and the warehouse (runs_visibility) are not.
 * The documents are planned again in their live generation, the steps whose run is still live are replayed DONE — not
 * re-run — at the run's own version hash, and only the rest is dispatched; a QUEUED step whose message vanished is
 * sent again.
 */
class RecoverySpec :
    StringSpec({
        "a COMPLETE plan comes back COMPLETE: every step replayed under its run, nothing dispatched" {
            val h1 = Harness()
            val asset = h1.register(Registrations.of("sheet-001.en"))
            h1.runToEnd()
            val before = h1.steps(asset.planId).associate { it.stepId to it.runId }
            val h = Harness(shared = h1, lostState = true)
            h.state.tx { documents() }.shouldBeEmpty()
            val report = h.recovery.run()
            report.planned shouldBe 1
            // a skipped step has no run: it is decided again
            report.replayed shouldBe before.values.count { it != null }
            report.dispatched shouldBe 0
            h.plan(asset.planId).status shouldBe PlanStatus.PLAN_COMPLETE
            h.steps(asset.planId).associate { it.stepId to it.runId } shouldBe before
            h
                .steps(asset.planId)
                .filter { it.runId != null }
                .map { it.state }
                .toSet() shouldBe
                setOf(StepState.STEP_DONE)
            h
                .steps(asset.planId)
                .filter { it.runId == null }
                .map { it.state }
                .toSet() shouldBe
                setOf(StepState.STEP_SKIPPED)
            listOf(
                "chunk-recursive",
                "chunk-sentence",
                "lemmatize",
                "classify-sheet",
            ).forEach { h.queued(it).shouldBeEmpty() }
            h.plan(asset.planId).sourceId shouldBe h1.plan(asset.planId).sourceId
            // a second boot finds nothing to do
            h.recovery.run() shouldBe RecoveryReport(0, 0, 0, 0)
        }

        "half way: split and the chunkers replayed, lemmatize and classify-sheet (never answered) dispatched" {
            val h1 = Harness()
            val asset = h1.register(Registrations.of("sheet-001.en"))
            h1.drainHosted()
            h1.work("chunk-recursive")
            h1.work("chunk-sentence")
            h1.drain()
            val lost = Harness(shared = h1, lostState = true)
            val report = lost.recovery.run()
            report.planned shouldBe 1
            val sections = h1.store.sectionsOf("sheet:HL-1001:en").size
            // lemmatize and classify-sheet never answered: once per section; embed-chunks waits for nothing but its chunks (replayed),
            // so it is dispatched too (the hosted stand-in)
            lost.queued("lemmatize") shouldHaveSize sections
            lost.queued("classify-sheet") shouldHaveSize sections
            lost.queued("chunk-recursive").shouldBeEmpty()
            lost.queued("chunk-sentence").shouldBeEmpty()
            report.dispatched shouldBe 3 * sections
            lost.runToEnd()
            lost.plan(asset.planId).status shouldBe PlanStatus.PLAN_COMPLETE
        }

        "a QUEUED step whose work message is gone is sent again; one whose completion waits on done is not" {
            val h = Harness()
            val asset = h.register(Registrations.of("sheet-001.en"))
            h.drainHosted()
            val queued = h.queued("chunk-recursive")
            queued.size shouldBe h.store.sectionsOf("sheet:HL-1001:en").size
            // the queue lost every message; one step's completion is already on done
            val hi = Queues.work("chunk-recursive", hi = true)
            h.state.read(hi, 0, 100).forEach { m -> h.state.tx { delete(hi, m.msgId) } }
            h.state.tx {
                send(
                    Queues.DONE,
                    """{"runId":"${queued.first().runId}","stepId":"${queued.first().stepId}","status":"SUCCEEDED"}""",
                )
            }
            h.queued("chunk-recursive").shouldBeEmpty()
            val report = h.recovery.run()
            report.resent shouldBe queued.size - 1
            h.queued("chunk-recursive").map { it.runId }.toSet() shouldBe queued.drop(1).map { it.runId }.toSet()
            h.runToEnd()
            h.plan(asset.planId).status shouldBe PlanStatus.PLAN_COMPLETE
        }

        "after a promotion the promoted generation is the plan again — nothing re-sent, next job g2" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            val promoted = h.state.tx { documents().associate { it.documentId to steps(it.planId) } }
            val r = Harness(Reprocessing.chunkV2, shared = h, lostState = true)
            val report = r.recovery.run()
            report.planned shouldBe 2
            report.dispatched shouldBe 0
            r.drainHosted()
            r.pack.processors.keys
                .forEach { r.queued(it).shouldBeEmpty() }
            r.state.tx { documents() }.forEach { d ->
                d.planId shouldBe Planner.documentPlanId(d.documentId, d.version, "g1")
                r.plan(d.planId).status shouldBe PlanStatus.PLAN_COMPLETE
                // each step lends the run that is live for its family: g1's chunk-recursive, g0's reused chunk-sentence
                r.steps(d.planId).map { Triple(it.family, it.unitScope, it.runId) }.toSet() shouldBe
                    promoted.getValue(d.documentId).map { Triple(it.family, it.unitScope, it.runId) }.toSet()
            }
            r.state.tx { nextGeneration() } shouldBe "g2"
            r.lifecycle.detectChanges().shouldBeEmpty()
        }

        "a candidate never promoted is not recovered — the live generation is the plan" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val h = Harness(Reprocessing.bumped("lemmatize"), shared = h1)
            h.lifecycle.approve(h.lifecycle.reprocess("lemmatize", "", null, "").jobId)
            h.runToEnd() // g1's lemmatize ran CANDIDATE: the warehouse never recorded it, the lineage says CANDIDATE
            val live = h1.state.tx { documents().flatMap { steps(it.planId) } }.filter { it.family == "lemmatize" }
            val r = Harness(Reprocessing.bumped("lemmatize"), shared = h, lostState = true)
            r.recovery.run().dispatched shouldBe 0
            val recovered = r.state.tx { documents().flatMap { steps(it.planId) } }.filter { it.family == "lemmatize" }
            recovered.map { it.runId }.toSet() shouldBe live.map { it.runId }.toSet()
            r.state.tx { documents() }.forEach {
                it.planId shouldBe
                    Planner.documentPlanId(it.documentId, it.version, "g0")
            }
        }

        "a pack change across the loss is rebuilt at the runs' hash, and detected" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val v1 =
                h1.pack.processors
                    .getValue("chunk-recursive")
                    .versionHash
            val r = Harness(Reprocessing.chunkV2, shared = h1, lostState = true)
            r.recovery.run().dispatched shouldBe 0
            val chunks =
                r.state
                    .tx {
                        documents().flatMap {
                            steps(
                                it.planId,
                            )
                        }
                    }.filter { it.family == "chunk-recursive" }
            chunks.shouldNotBeEmpty()
            chunks.map { it.versionHash }.toSet() shouldBe setOf(v1)
            r.lifecycle
                .detectChanges()
                .single()
                .family shouldBe "chunk-recursive"
        }

        "a lineage row with no hash is not a match — the step is rebuilt unknown, and detected" {
            val h1 = Harness()
            Reprocessing.sheets(h1)
            val r = Harness(shared = h1, lostState = true)
            val hashless =
                object : AssetCatalog by h1.catalog {
                    override fun lineage(assetId: String): CatalogLineage =
                        h1.catalog.lineage(assetId).let { l ->
                            l.copy(
                                runs =
                                    l.runs.map {
                                        if (it.family ==
                                            "lemmatize"
                                        ) {
                                            it.copy(versionHash = null)
                                        } else {
                                            it
                                        }
                                    },
                            )
                        }
                }
            Recovery(r.pack, r.planner, r.dispatcher, r.state, r.store, hashless).run().dispatched shouldBe 0
            r.state
                .tx { documents().flatMap { steps(it.planId) } }
                .filter { it.family == "lemmatize" }
                .map { it.versionHash }
                .toSet() shouldBe setOf("unknown")
            r.lifecycle
                .detectChanges()
                .single()
                .family shouldBe "lemmatize"
        }
    })
