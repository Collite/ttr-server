// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.dispatch

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.InterceptedState
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState

/**
 * The dispatcher's tick decides and dispatches each step in its own transaction: a step that
 * cannot be dispatched fails through the planner, and one whose decision throws skips only itself. The
 * marts hold `split` only.
 */
class WorkItemDispatcherSpec :
    StringSpec({
        "while the marts are not synced only split is held; the families after it are dispatched" {
            var marts = true
            val h =
                Harness(warehouse = WarehouseReadiness({ true }, martsReady = { marts }, martsState = { "PENDING" }))
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.queued("split").size shouldBe 1
            marts = false
            h.drainHosted() // the split runs: chunk, mention and embed write to the source it made, and are not held
            h.state
                .tx { steps(planId) }
                .filter { it.family == "chunk-recursive" }
                .map { it.state }
                .toSet() shouldBe
                setOf(StepState.STEP_QUEUED)
            h.queued("chunk-recursive").isNotEmpty() shouldBe true
            // a split READY again (a retry) is held until the marts are synced
            h.state.tx { putStep(h.step(planId, "split").copy(state = StepState.STEP_READY, runId = null)) }
            h.dispatcher.tick(h.state)
            h.step(planId, "split").state shouldBe StepState.STEP_READY
            marts = true
            h.dispatcher.tick(h.state)
            h.step(planId, "split").state shouldBe StepState.STEP_QUEUED
        }

        "one tick: a READY step whose family left the pack fails (family/not-in-pack); the other READY one is queued" {
            val h = Harness()
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.drainHosted()
            val chunk = h.state.tx { steps(planId) }.first { it.family == "chunk-recursive" }
            val gone =
                chunk.copy(
                    stepId = "$planId.gone.s1",
                    family = "gone",
                    state = StepState.STEP_READY,
                    runId = null,
                )
            val extra = chunk.copy(stepId = "$planId.chunk-recursive.s9", state = StepState.STEP_READY, runId = null)
            h.state.tx {
                putStep(gone)
                putStep(extra)
            }
            h.dispatcher.tick(h.state)
            h.state.tx { step(extra.stepId)!! }.state shouldBe StepState.STEP_QUEUED
            h.state.tx { step(gone.stepId)!! }.let {
                it.state shouldBe StepState.STEP_FAILED
                it.error shouldBe "family/not-in-pack: gone"
            }
        }

        "a due subject step whose decision throws stays WAITING (re-armed); another subject's due step is dispatched" {
            val h =
                Harness(
                    extraKinds =
                        mapOf(
                            "embed" to HostedKind { i, _ -> HostedResult(Harness.succeeded(i)) },
                            "compile" to HostedKind { i, _ -> HostedResult(Harness.succeeded(i)) },
                        ),
                )
            h.register(Registrations.of("review-001.en")) // subject HL-1001
            h.register(Registrations.of("review-002.cs")) // subject HL-2040
            while (true) {
                h.drainHosted()
                val n =
                    h.pack.feeds
                        .getValue("mini-extract")
                        .processors
                        .filter { it.host != "pipeline" && it.manifest.graph.unit != "subject" }
                        .sumOf { h.work(it.family) }
                h.drain()
                if (n == 0) break
            }
            h.clock.advance(31)
            val bad = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
            val good = Planner.subjectPlanId("HL-2040", Planner.LIVE_GENERATION, 1)
            val faulty =
                InterceptedState(h.state) { tx ->
                    object : StateTx by tx {
                        override fun lockPlan(planId: String): PlanRow? =
                            if (planId == bad) error("injected: $planId") else tx.lockPlan(planId)
                    }
                }
            h.dispatcher.tick(faulty)
            h.step(bad, "consolidate-review", StepRow.subject("HL-1001")).let {
                it.state shouldBe StepState.STEP_WAITING
                it.notBefore shouldBe h.clock.now.plusSeconds(30)
            }
            h.step(good, "consolidate-review", StepRow.subject("HL-2040")).state shouldBe StepState.STEP_QUEUED
        }

        "a work item too large to point at fails its step through the planner: the plan does not stay COMPLETE" {
            val h = Harness()
            val planId = h.register(Registrations.of("sheet-001.en")).planId
            h.drainHosted()
            for (f in listOf("chunk-recursive", "chunk-sentence", "lemmatize", "classify-sheet")) h.work(f)
            h.drain()
            h.drainHosted()
            h.plan(planId).status shouldBe PlanStatus.PLAN_COMPLETE
            // the last step of the plan points at more than 4 KB (a step id standing in for a huge subject)
            val chunk = h.state.tx { steps(planId) }.first { it.family == "chunk-recursive" }
            val huge =
                chunk.copy(
                    stepId = "$planId.chunk-recursive.s" + "9".repeat(WorkItemDispatcher.MAX_BYTES),
                    state = StepState.STEP_READY,
                    runId = null,
                )
            h.state.tx { putStep(huge) }
            h.dispatcher.tick(h.state)
            h.state.tx { step(huge.stepId)!! }.let {
                it.state shouldBe StepState.STEP_FAILED
                it.error shouldBe "workitem/too-large"
            }
            h.plan(planId).status shouldBe PlanStatus.PLAN_PARTIAL
        }
    })
