// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.dispatch

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.catalog.LineageRecorder
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.errorNumber
import org.tatrman.docwh.pipeline.keptWords
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.queue.PipelineMetrics
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.unspecifiedFields
import org.tatrman.pgmq.PgmqMessage
import org.tatrman.pgmq.Queues

/**
 * Reads `done`: `read(done, vt = 30, qty = 16)`, each message decoded with the
 * tolerant [DxReadJson] and applied in **one** transaction — the run row recorded, the plan advanced ([Planner]), the
 * successors dispatched ([WorkItemDispatcher], `send` on the same connection) and the message deleted. A throw rolls
 * all of it back and the message comes back after its vt (at-least-once); `applied_completions(run_id)` makes the
 * second delivery of an applied completion a no-op (no barrier decrements twice). After the commit, [lineage]
 * records the run in the durable catalogue (Lineage v2), best-effort.
 *
 * By status: SUCCEEDED, ABSTAINED (an abstention is an answer; its `verdictIds` kept on the run) and REUSED → the
 * step is DONE; FAILED with `attempt ≤ budget.retries` → the next attempt (a new work item, run id
 * `<step>/<attempt + 1>`), beyond → the step FAILED and the plan PARTIAL (the other branches go on). A **permanent**
 * FAILED (`Completion.permanent`, a kind's deterministic refusal, which no next attempt can change) fails
 * the step at once, whatever its retries: the same fail path as an exhausted one.
 *
 * Refused, the plan untouched: a message that is not a Completion, or one with an `*_UNSPECIFIED` field
 * ([unspecifiedFields] — a value this release does not know) is **failed**: left for redelivery, a WARN
 * with its run id, and archived once read more than [maxDeliveries] times. A completion of an unknown run is archived
 * with a WARN; one of a superseded attempt only records its run.
 *
 * **Unapplicable.** A completion whose transaction throws on every delivery (a `when:` read the warehouse refuses, a
 * payload the predicate cannot read, a warehouse outage, a bug) is redelivered while it was read at most
 * [maxDeliveries] times (`docwh.pipeline.max-deliveries`, `max_deliveries`; a transient failure logs a
 * WARN, anything else an ERROR). Past that it takes the poison path in a fresh transaction — once ([applyOnce]; a
 * completion another delivery applied is only archived): the message archived, and
 * - an **answered** one (SUCCEEDED, ABSTAINED, REUSED — the worker's output is in the warehouse already): the run recorded with its status, the step DONE, its successors left **due** for the dispatcher's tick
 *   ([Planner.onStepFinished]'s `defer`) instead of decided here — a successor whose `when:` read keeps failing
 *   fails itself there, never its source;
 * - a FAILED one: the run FAILED, and its step — when this run is still the step's current attempt — FAILED
 *   `completion/unapplicable: <class>: <[keptWords]>`.
 * Then the plan's status is refreshed, best-effort. A poison transaction that keeps failing too is given up past
 * 2 × [maxDeliveries] reads: the message archived alone, an ERROR naming the run and the step.
 *
 * An ACTIVE step's attempt *n* > 1 that is answered supersedes, in the warehouse, each of the step's attempts 1 to
 * *n*−1 the warehouse still holds ACTIVE — one that loaded output before it failed, whether an operator's RetryStep
 * or the family's `retries` ran it again; the new run is registered empty first when it loaded
 * nothing. The run's cost is counted once, after the transaction that applied it committed.
 */
class CompletionConsumer(
    private val state: ProcessingState,
    private val pack: Pack,
    private val planner: Planner,
    private val dispatcher: WorkItemDispatcher,
    private val metrics: PipelineMetrics? = null,
    private val maxDeliveries: Int = DEFAULT_MAX_DELIVERIES,
    private val vtSeconds: Int = VT_SECONDS,
    private val lineage: LineageRecorder? = null,
    private val store: StoreClient? = null,
) {
    private val log = LoggerFactory.getLogger(CompletionConsumer::class.java)

    /** One read of up to [qty] messages, each applied; answers how many were read. */
    fun pollOnce(qty: Int = 16): Int {
        val messages = state.read(Queues.DONE, vtSeconds, qty)
        messages.forEach(::handle)
        return messages.size
    }

    fun start(scope: CoroutineScope): Job =
        scope.launch {
            while (isActive) {
                val n =
                    try {
                        pollOnce()
                    } catch (e: Exception) {
                        log.error("reading done failed: {}", e.message, e)
                        0
                    }
                if (n == 0) delay(IDLE_MS)
            }
        }

    fun handle(msg: PgmqMessage) {
        val completion =
            try {
                DxReadJson.decodeFromString(Completion.serializer(), msg.body)
            } catch (e: SerializationException) {
                refuse(msg, "?", "not a Completion: ${e.message?.lineSequence()?.first()}")
                return
            } catch (e: IllegalArgumentException) {
                refuse(msg, "?", "not a Completion: ${e.message?.lineSequence()?.first()}")
                return
            }
        val unknown = unspecifiedFields(completion)
        if (unknown.isNotEmpty()) {
            refuse(msg, completion.runId, "carries values this release does not know: ${unknown.joinToString()}")
            return
        }
        try {
            val applied = state.tx { apply(this, msg, completion) }
            // after the commit: only an applied completion is lineage, and its cost is counted once
            applied?.let { metrics?.runCost(it.family, completion.usage.costUsd) }
            lineage?.record(completion)
        } catch (e: Exception) {
            when {
                msg.readCount > maxDeliveries -> poison(msg, completion, e)
                isTransient(e) ->
                    log.warn(
                        "completion of {} rolled back, redelivered after vt (read {} of {}): {}",
                        completion.runId,
                        msg.readCount,
                        maxDeliveries,
                        e.message,
                    )
                else ->
                    log.error(
                        "completion of {} rolled back, redelivered after vt (read {} of {}): {}",
                        completion.runId,
                        msg.readCount,
                        maxDeliveries,
                        e.message,
                        e,
                    )
            }
        }
    }

    /**
     * [c] could not be applied in [maxDeliveries] deliveries: archived; an answered one recorded with its step DONE and
     * its successors left due, a FAILED one with its run and (current) step FAILED.
     */
    private fun poison(
        msg: PgmqMessage,
        c: Completion,
        e: Exception,
    ) {
        val why = "completion/unapplicable: ${e.javaClass.simpleName}: ${keptWords(e, errorNumber())}"
        val answered = c.status in ANSWERED
        log.error(
            "completion of {} ({}) read {} times and never applied: {}{}",
            c.runId,
            c.status.name,
            msg.readCount,
            why,
            if (answered) " — the step is DONE, its successors are left to the tick" else "",
            e,
        )
        val applied =
            try {
                state.tx {
                    archive(Queues.DONE, msg.msgId)
                    val run = run(c.runId) ?: return@tx null
                    if (!applyOnce(c.runId)) return@tx null // another delivery applied it: nothing left to record
                    lockPlan(run.planId)
                    val step = step(run.stepId)?.takeIf { it.runId == c.runId && it.state in IN_FLIGHT }
                    if (answered) {
                        putRun(recorded(run, c, now))
                        step?.let {
                            metrics?.steps("done")
                            planner.onStepFinished(
                                this,
                                it,
                                StepState.STEP_DONE,
                                c.childUnitIds,
                                defer = true,
                            )
                        }
                    } else {
                        putRun(run.copy(status = CompletionStatus.FAILED, finishedAt = now, error = why))
                        step?.let {
                            putStep(it.copy(state = StepState.STEP_FAILED, error = why, updatedAt = now))
                            metrics?.steps("failed")
                        }
                    }
                    run to step
                }
            } catch (x: Exception) {
                if (msg.readCount > 2 * maxDeliveries) {
                    log.error(
                        "the poison path of {} (step {}) failed {} reads in: the message is archived alone, the " +
                            "step left as it is — {}",
                        c.runId,
                        c.stepId,
                        msg.readCount,
                        x.message,
                        x,
                    )
                    runCatching { state.tx { archive(Queues.DONE, msg.msgId) } }
                        .onFailure { log.error("archiving done message {} failed: {}", msg.msgId, it.message) }
                } else {
                    log.error("the poison path of {} failed too (redelivered after vt): {}", c.runId, x.message, x)
                }
                return
            } ?: return
        val (run, step) = applied
        if (answered) {
            metrics?.runCost(run.family, c.usage.costUsd)
            step?.let { s ->
                runCatching { retireEarlier(s, run) }.onFailure {
                    log.error("{}: the step's earlier attempts could not be superseded: {}", c.runId, it.message)
                }
            }
            lineage?.record(c)
        }
        val planId = run.planId
        try {
            state.tx {
                lockPlan(planId)
                planner.refreshStatus(this, planId)
            }
        } catch (x: Exception) {
            log.error("refreshing plan {} after {} failed: {}", planId, c.runId, x.message, x)
        }
    }

    /** Applies [c] in [tx]; answers its run when this delivery applied it (null: unknown, or applied already). */
    private fun apply(
        tx: StateTx,
        msg: PgmqMessage,
        c: Completion,
    ): RunRow? {
        val run = tx.run(c.runId)
        if (run == null) {
            log.warn("completion of unknown run {} (step {}): archived", c.runId, c.stepId)
            tx.archive(Queues.DONE, msg.msgId)
            return null
        }
        if (!tx.applyOnce(c.runId)) {
            log.info("completion of {} was applied already: dropped", c.runId)
            tx.delete(Queues.DONE, msg.msgId)
            return null
        }
        tx.putRun(recorded(run, c, tx.now))
        tx.lockPlan(run.planId)
        val step = tx.step(run.stepId)
        if (step == null || step.runId != c.runId || step.state !in IN_FLIGHT) {
            log.info("completion of {} is not its step's current attempt ({}): run recorded only", c.runId, step?.runId)
            tx.delete(Queues.DONE, msg.msgId)
            return run
        }
        val ready =
            when (c.status) {
                CompletionStatus.SUCCEEDED, CompletionStatus.ABSTAINED, CompletionStatus.REUSED -> {
                    metrics?.steps("done")
                    // an earlier attempt may have loaded output before it failed: retired first, so a throw
                    // here rolls this back and the redelivery retries it (idempotent by the run states)
                    retireEarlier(step, run)
                    val next = planner.onStepFinished(tx, step, StepState.STEP_DONE, c.childUnitIds)
                    // retired on arrival by a later round: its successors that have not started are skipped
                    val by = retireEarlierRounds(tx, step, run)
                    if (by == null) {
                        next
                    } else {
                        val skipped = planner.skipSuccessors(tx, step, "round retired by the later round $by")
                        next.filter { it.stepId !in skipped }
                    }
                }
                CompletionStatus.FAILED -> {
                    val retries =
                        pack.processors[step.family]
                            ?.manifest
                            ?.budget
                            ?.retries ?: 0
                    if (!c.permanent && step.attempt <= retries) {
                        metrics?.steps("retried")
                        log.info("{} failed ({}): attempt {} of {}", c.runId, c.error, step.attempt + 1, retries + 1)
                        val next =
                            step.copy(
                                state = StepState.STEP_READY,
                                attempt = step.attempt + 1,
                                runId = null,
                                error = c.error,
                                updatedAt = tx.now,
                            )
                        tx.putStep(next)
                        listOf(next)
                    } else {
                        metrics?.steps("failed")
                        val why = if (c.permanent) "permanent" else "beyond its $retries retries"
                        log.warn("{} failed, {}: the step fails ({})", c.runId, why, c.error)
                        planner.onStepFinished(tx, step, StepState.STEP_FAILED, error = c.error ?: "failed")
                    }
                }
                CompletionStatus.COMPLETION_STATUS_UNSPECIFIED -> error("unreachable: refused before the transaction")
            }
        dispatcher.dispatch(tx, ready)
        tx.delete(Queues.DONE, msg.msgId)
        return run
    }

    private fun recorded(
        run: RunRow,
        c: Completion,
        now: java.time.Instant,
    ): RunRow =
        run.copy(
            status = c.status,
            finishedAt = now,
            usage = c.usage,
            artefactRef = c.artefactRef,
            annotations = c.annotationIds.size,
            error = c.error,
            verdictIds = c.verdictIds,
        )

    /**
     * The attempts 1 to *n*−1 of [step], an ACTIVE step at attempt *n* > 1, that the warehouse holds ACTIVE —
     * they loaded output before they failed — superseded by [run]; [run] is registered empty first, at its generation
     * if the warehouse does not know it (it loaded nothing). An attempt the warehouse does not hold live needs
     * nothing. A CANDIDATE or SHADOW step's attempts are never ACTIVE: nothing to ask.
     */
    private fun retireEarlier(
        step: StepRow,
        run: RunRow,
    ) {
        if (step.attempt <= 1 || step.visibility != Planner.ACTIVE) return
        val store = store ?: return
        val new = run.runId
        val earlier = (1 until step.attempt).map { WorkItemDispatcher.runIdOf(step.stepId, it) }
        val states = store.runStates(earlier + new)
        val live = earlier.filter { states[it]?.state == Planner.ACTIVE }
        if (live.isEmpty()) return
        if (states[new] == null) {
            store.loadAnnotations(new, RunVisibility.ACTIVE, emptyList(), run.generation.ifEmpty { null })
        }
        live.forEach { store.supersede(it, new) }
        log.info("{} superseded the step's earlier attempts {} (they had loaded output)", new, live)
    }

    /**
     * A subject's earlier live rounds retired: [run], the answered ACTIVE run of [step] in a live subject round, supersedes
     * in the warehouse and here (`runs.superseded_by`, the step SUPERSEDED) the same family's run of every earlier live
     * round of the subject that is DONE and live. Answered after a later round already was, [run] itself is retired at
     * once by the newest such round — never the reverse. A family of [Planner.ACTIVE_ONLY_KINDS] (`record-etl`, …) loads
     * nothing to retire. Called in the completion's transaction, as [retireEarlier]: a throw rolls it back for the
     * redelivery, which the run states make idempotent. Answers the newest round's run when [run] was retired on
     * arrival (its caller skips the round's successors that have not started), else null.
     */
    private fun retireEarlierRounds(
        tx: StateTx,
        step: StepRow,
        run: RunRow,
    ): String? {
        if (step.visibility != Planner.ACTIVE) return null
        if (pack.processors[step.family]?.manifest?.kind in Planner.ACTIVE_ONLY_KINDS) return null
        val store = store ?: return null
        val plan = tx.plan(step.planId) ?: return null
        if (plan.kind != PlanRow.KIND_SUBJECT || plan.generation != Planner.LIVE_GENERATION) return null
        val others =
            tx
                .plansOfSubject(plan.subjectId, plan.generation, PlanRow.KIND_SUBJECT)
                .filter { it.planId != plan.planId }
                .mapNotNull { p ->
                    tx
                        .steps(p.planId)
                        .firstOrNull {
                            it.family == step.family &&
                                it.unitScope == step.unitScope &&
                                it.state == StepState.STEP_DONE &&
                                it.runId != null
                        }?.let { p.round to it }
                }
        val newest = others.filter { it.first > plan.round }.maxByOrNull { it.first }?.second
        val (by, retired) =
            if (newest != null) {
                newest.runId!! to listOf(run.runId)
            } else {
                run.runId to others.filter { it.first < plan.round }.map { it.second.runId!! }
            }
        val onArrival = by.takeIf { newest != null }
        if (retired.isEmpty()) return onArrival
        val states = store.runStates(retired + by)
        // the Store half for the runs it still holds ACTIVE; one it superseded already (an attempt of this
        // transaction that rolled back) or never knew (it loaded nothing) needs no call
        val live = retired.filter { states[it]?.state == Planner.ACTIVE }
        if (live.isNotEmpty() && states[by] == null) store.loadAnnotations(by, RunVisibility.ACTIVE, emptyList(), null)
        live.forEach { store.supersede(it, by) }
        // the pipeline half for every retired run not superseded here yet, whatever the Store said
        val recorded =
            retired.filter { old ->
                val r = tx.run(old)?.takeIf { it.supersededBy == null } ?: return@filter false
                tx.putRun(r.copy(supersededBy = by))
                tx.step(r.stepId)?.takeIf { it.runId == old }?.let {
                    tx.putStep(it.copy(state = StepState.STEP_SUPERSEDED, updatedAt = tx.now))
                }
                true
            }
        if (recorded.isNotEmpty()) {
            log.info("{} retired the subject's earlier round run(s) {} (the Store superseded {})", by, recorded, live)
        }
        return onArrival
    }

    /** Fail [msg] without touching any plan: leave it for redelivery, archive it past [maxDeliveries]. */
    private fun refuse(
        msg: PgmqMessage,
        runId: String,
        why: String,
    ) {
        if (msg.readCount > maxDeliveries) {
            log.warn("done message {} (run {}) {}; read {} times: archived", msg.msgId, runId, why, msg.readCount)
            state.tx { archive(Queues.DONE, msg.msgId) }
        } else {
            log.warn(
                "done message {} (run {}) {}: failed, left for redelivery (read {} of {})",
                msg.msgId,
                runId,
                why,
                msg.readCount,
                maxDeliveries,
            )
        }
    }

    companion object {
        const val VT_SECONDS = 30
        private const val IDLE_MS = 500L
        private val IN_FLIGHT = setOf(StepState.STEP_QUEUED, StepState.STEP_RUNNING)
        private val ANSWERED = setOf(CompletionStatus.SUCCEEDED, CompletionStatus.ABSTAINED, CompletionStatus.REUSED)
    }
}
