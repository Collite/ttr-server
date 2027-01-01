// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.dispatch

import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.errorNumber
import org.tatrman.docwh.pipeline.keptWords
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.queue.PipelineMetrics
import org.tatrman.docwh.pipeline.runs.JOB_ABORTED
import org.tatrman.docwh.pipeline.runs.abortedJobOf
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.InputSelector
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.WorkItem
import org.tatrman.pgmq.Queues
import java.time.temporal.ChronoUnit

/**
 * What the warehouse must hold before [WorkItemDispatcher] sends a step that writes against it:
 * [typesReady] — the pack's types (`RegistrySync` SYNCED), for a family producing a pack type; [martsReady] —
 * the pack's marts (`MartSync` SYNCED, or a pack without marts), for `split`. [martsState] is
 * where the marts' sync is, for the messages. Production builds it with `warehouseReadiness`.
 */
class WarehouseReadiness(
    val typesReady: () -> Boolean,
    val martsReady: () -> Boolean = { true },
    val martsState: () -> String = { "SYNCED" },
) {
    companion object {
        /** The pack's types and marts there. */
        val READY = WarehouseReadiness({ true })
    }
}

/**
 * Turns READY steps into work items: **pointers only** — the unit ids the
 * step reads, the types to fetch (`consume`), the bundle ref of an `import` — under 4 KB, sent to
 * `work_<family>_hi` (registration traffic) or `work_<family>` (a reprocessing generation, `lo`) **in the transaction
 * that marks the step QUEUED** and opens its run row, so a step is queued exactly when its message exists.
 * docwh-pipeline's own kinds (`host: pipeline` — split, embed, compile) ride the same queues to [HostedWorker], so
 * every completion comes back through `done` ([CompletionConsumer]).
 *
 * **The warehouse.** A step is held READY until the warehouse has what it writes against
 * ([WarehouseReadiness]): a family producing a pack type until the pack's types are there (docwh-store validates every
 * payload against its copy of the registry), and `split` until the pack's marts are (its `/load/source` is 404
 * `notebook_not_found` before them). [tick] retries the held steps, a WARN per tick, and `pipeline_dispatch_blocked`
 * counts them.
 */
class WorkItemDispatcher(
    private val pack: Pack,
    private val planner: Planner,
    private val warehouse: WarehouseReadiness,
    private val metrics: PipelineMetrics? = null,
    private val maxDeliveries: Int = DEFAULT_MAX_DELIVERIES,
) {
    private val log = LoggerFactory.getLogger(WorkItemDispatcher::class.java)

    /**
     * Sends a work item for each of [steps] (READY); answers the ones held back (still READY). A step that cannot be
     * dispatched fails, never the transaction (that would roll back the caller's completion and loop): a family the
     * loaded pack no longer has (`family/not-in-pack`), a work item over [MAX_BYTES] (`workitem/too-large`) — both
     * through the planner, so the plan's status follows — a plan that is gone, a withdrawn document's step
     * (`document/withdrawn`, its status read under a share lock, so a withdrawal in progress is waited for), or a step
     * of an aborted job (`job/aborted`: a retry, or a step made ready while the abort ran).
     */
    fun dispatch(
        tx: StateTx,
        steps: List<StepRow>,
    ): List<StepRow> {
        val held = mutableListOf<StepRow>()
        for (s in steps) {
            val plan = tx.plan(s.planId)
            if (plan == null) {
                log.error("step {}: its plan {} is gone — the step fails", s.stepId, s.planId)
                tx.putStep(s.copy(state = StepState.STEP_FAILED, error = "plan/gone", updatedAt = tx.now))
                continue
            }
            if (plan.documentId.isNotEmpty() && tx.documentWithdrawn(plan.documentId)) {
                log.info("step {}: document {} is withdrawn — the step fails", s.stepId, plan.documentId)
                planner.onStepFinished(tx, s, StepState.STEP_FAILED, error = "document/withdrawn")
                continue
            }
            if (tx.abortedJobOf(plan) != null) {
                log.info("step {}: its job is aborted — the step fails", s.stepId)
                planner.onStepFinished(tx, s, StepState.STEP_FAILED, error = JOB_ABORTED)
                continue
            }
            val def = pack.processors[s.family]
            if (def == null) {
                log.error("step {}: family {} is not in the loaded pack — the step fails", s.stepId, s.family)
                planner.onStepFinished(tx, s, StepState.STEP_FAILED, error = "family/not-in-pack: ${s.family}")
                continue
            }
            if (heldBack(def)) {
                held += s
                continue
            }
            val item = workItem(tx, plan, s, def)
            val json = DxJson.encodeToString(WorkItem.serializer(), item)
            if (json.toByteArray().size >= MAX_BYTES) {
                // a bug or a subject too large to point at
                log.error(
                    "work item of {} is {} bytes (≥ {}): the step fails",
                    s.stepId,
                    json.toByteArray().size,
                    MAX_BYTES,
                )
                planner.onStepFinished(tx, s, StepState.STEP_FAILED, error = "workitem/too-large")
                continue
            }
            tx.send(Queues.work(s.family, hi = item.priority == HI), json)
            tx.putStep(s.copy(state = StepState.STEP_QUEUED, runId = item.runId, errors = 0, updatedAt = tx.now))
            tx.putRun(
                RunRow(
                    runId = item.runId,
                    stepId = s.stepId,
                    planId = s.planId,
                    family = s.family,
                    versionHash = s.versionHash,
                    documentId = plan.documentId,
                    visibility = s.visibility,
                    worker = def.host,
                    startedAt = tx.now,
                    generation = plan.generation,
                ),
            )
            metrics?.stepQueued()
        }
        return held
    }

    /**
     * One pass: each due step (a subject step, or one whose decision the consumer deferred) decided — and dispatched
     * when READY — in its own transaction, then each READY step (those held earlier included) dispatched in its own,
     * under its plan's lock and only if it is still READY — so one step that throws (a `when:` read the warehouse
     * refuses, a bug) is logged with its id and skips only itself. A due step whose decision threw is re-armed to its
     * debounce, so it does not retry (and log) every pass. Every such failure counts on the step: past
     * [maxDeliveries] in a row the step is FAILED `dispatch/unrecoverable`, through the planner, so its plan settles.
     */
    fun tick(state: ProcessingState) {
        val due = state.tx { planner.dueSteps(this) }
        for (s in due) {
            isolated(s) { state.tx { planner.decideDue(this, s.stepId)?.let { dispatch(this, listOf(it)) } } }
                ?.let { failed(state, s, it, StepState.STEP_WAITING) }
        }
        val ready = state.tx { stepsInState(StepState.STEP_READY, BATCH) }
        val held = mutableListOf<StepRow>()
        for (s in ready) {
            isolated(s) {
                held +=
                    state.tx {
                        lockPlan(s.planId)
                        step(s.stepId)?.takeIf { it.state == StepState.STEP_READY }?.let { dispatch(this, listOf(it)) }
                            ?: emptyList()
                    }
            }?.let { failed(state, s, it, StepState.STEP_READY) }
        }
        metrics?.dispatchBlocked(held.size)
        if (held.isNotEmpty()) {
            log.warn(
                "{} READY step(s) held until the warehouse has the pack's types and marts (types synced: {}, marts: {}): {}",
                held.size,
                warehouse.typesReady(),
                warehouse.martsState(),
                held.map { it.family }.distinct().joinToString(),
            )
        }
        for (planId in held.map { it.planId }.distinct()) {
            runCatching {
                state.tx {
                    lockPlan(planId)
                    planner.refreshStatus(this, planId)
                }
            }.onFailure { log.error("refreshing plan {} failed: {}", planId, it.message, it) }
        }
    }

    /** Runs [block] for [s]; the exception (and an ERROR naming the step) when it threw, null when it did not. */
    private fun isolated(
        s: StepRow,
        block: () -> Unit,
    ): Exception? =
        try {
            block()
            null
        } catch (e: Exception) {
            log.error("step {} skipped this pass: {}", s.stepId, e.message, e)
            e
        }

    /**
     * [s] (still in [was]) threw [e] this pass: one more failure on it; past [maxDeliveries] it is FAILED
     * `dispatch/unrecoverable`, else a due step is re-armed to its debounce and a READY one waits for the next pass.
     */
    private fun failed(
        state: ProcessingState,
        s: StepRow,
        e: Exception,
        was: StepState,
    ) {
        runCatching {
            state.tx {
                // no plan lock of its own: what threw may be taking it; the planner takes it to fail the step
                val current = step(s.stepId)?.takeIf { it.state == was } ?: return@tx
                val errors = current.errors + 1
                if (errors > maxDeliveries) {
                    val why = "dispatch/unrecoverable: ${e.javaClass.simpleName}: ${keptWords(e, errorNumber())}"
                    log.error("step {} failed {} passes in a row: the step fails ({})", s.stepId, errors, why, e)
                    metrics?.steps("failed")
                    planner.onStepFinished(this, current.copy(errors = errors), StepState.STEP_FAILED, error = why)
                } else {
                    val notBefore = if (was == StepState.STEP_WAITING) now.plus(planner.debounce) else current.notBefore
                    putStep(current.copy(errors = errors, notBefore = notBefore, updatedAt = now))
                }
            }
        }.onFailure { log.error("recording the failure of {} failed: {}", s.stepId, it.message) }
    }

    private fun workItem(
        tx: StateTx,
        plan: PlanRow,
        s: StepRow,
        def: ProcessorDef,
    ): WorkItem {
        val live = plan.generation == Planner.LIVE_GENERATION
        val unitIds =
            when {
                s.unitId != null -> listOf(s.unitId)
                plan.kind == PlanRow.KIND_SUBJECT ->
                    Planner.membersOf(tx, plan, locked = true).mapNotNull { it.documentUnitId }
                else -> listOfNotNull(plan.documentUnitId)
            }
        val budget = def.manifest.budget
        val vt = (budget?.timeoutS ?: DEFAULT_TIMEOUT_S) + VT_SLACK_S
        return WorkItem(
            stepId = s.stepId,
            attempt = s.attempt,
            runId = runIdOf(s.stepId, s.attempt),
            family = s.family,
            versionHash = s.versionHash,
            kind = def.manifest.kind,
            documentId = plan.documentId,
            version = plan.version,
            planId = plan.planId,
            generation = plan.generation,
            unitIds = unitIds,
            consume =
                if (live) {
                    InputSelector(def.manifest.graph.consumes, "active")
                } else {
                    InputSelector(def.manifest.graph.consumes, "active+generation", plan.rerun)
                },
            bundleRef = if (def.manifest.kind == Planner.IMPORT_KIND) tx.bundleRefOf(plan.planId) else null,
            visibility = RunVisibility.valueOf(s.visibility),
            priority = if (live) HI else LO,
            deadlineAt =
                tx.now
                    .plusSeconds(vt.toLong())
                    .truncatedTo(ChronoUnit.SECONDS)
                    .toString(),
        )
    }

    /**
     * a family producing a pack type waits for the types, and `split` for the marts. The other families
     * write to sources that exist already: holding them on the marts would stop all processing behind one refused
     * profile.
     */
    private fun heldBack(def: ProcessorDef): Boolean =
        (!warehouse.typesReady() && producesPackType(def)) ||
            (!warehouse.martsReady() && def.manifest.kind == Planner.SPLIT_KIND)

    private fun producesPackType(def: ProcessorDef): Boolean =
        def.produces.any {
            pack.registry.type(it.key)?.engine ==
                false
        }

    companion object {
        const val MAX_BYTES = 4096
        const val HI = "hi"
        const val LO = "lo"
        const val VT_SLACK_S = 30
        const val DEFAULT_TIMEOUT_S = 30
        private const val BATCH = 200

        /** A work item's run id: its step's, at the attempt (`<stepId>/<attempt>`). */
        fun runIdOf(
            stepId: String,
            attempt: Int,
        ): String = "$stepId/$attempt"
    }
}
