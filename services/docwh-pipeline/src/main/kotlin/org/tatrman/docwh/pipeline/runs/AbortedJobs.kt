// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.ChangeRow
import org.tatrman.docwh.pipeline.state.JobRow
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.pgmq.Queues

/** The error of a step cancelled with its job, and the slug of what is refused for an aborted job. */
const val JOB_ABORTED = "job/aborted"

/**
 * The aborted job [plan] was planned for; null for registration traffic, for a job not aborted, and for a document or a
 * subject the job had promoted before: its plan is the live one and runs on. Nothing starts for a plan this answers.
 */
fun StateTx.abortedJobOf(plan: PlanRow): JobRow? {
    if (plan.generation == Planner.LIVE_GENERATION) return null
    val job = jobOfGeneration(plan.generation)?.takeIf { it.status == JobStatus.JOB_ABORTED } ?: return null
    val key = if (plan.kind == PlanRow.KIND_SUBJECT) AffectedRow.subjectKey(plan.subjectId) else plan.documentId
    return job.takeIf { affectedRow(job.changeId, key)?.state != AffectedRow.PROMOTED }
}

/**
 * The error of a cancelled step whose message had been read before: a worker may have outlived its hold on it, and then
 * its run goes on and costs.
 */
internal const val ABORTED_MAY_RUN = "$JOB_ABORTED: read by a worker before, its run may still go on"

/**
 * What an abort left of a job's steps: [cancelled], of which [mayRun] had been read before ([ABORTED_MAY_RUN]), and
 * [held] by a worker when the abort looked.
 */
data class AbortedSteps(
    val cancelled: Int,
    val mayRun: Int,
    val held: Int,
)

/**
 * Cancels what an aborted job has not started. One transaction per plan, after the one that committed the job's status:
 * a completion holds its plan's lock and then reads the job, so an abort that held the job and waited for the plans
 * could deadlock with it. The rule: whoever holds a plan's lock only reads the job, and never locks it. Whoever takes a plan's lock after this sees either the cancelled steps or, for one it makes
 * ready itself, the aborted job ([abortedJobOf], the dispatcher's guard). Safe to repeat.
 */
internal class StepCancellation(
    private val planner: Planner,
    private val state: ProcessingState,
) {
    fun cancel(
        job: JobRow,
        change: ChangeRow,
    ): AbortedSteps {
        val plans = state.tx { plansOf(this, job, change) }
        plans.forEach { state.tx { cancelPlan(this, it) } }
        val steps = plans.flatMap { state.tx { steps(it) } }
        return AbortedSteps(
            cancelled = steps.count { it.cancelled },
            mayRun = steps.count { it.cancelled && it.error == ABORTED_MAY_RUN },
            held = steps.count { it.state in SENT },
        )
    }

    /** Whether [job], aborted, still has a step that is neither ended nor cancelled. */
    fun unfinished(
        tx: StateTx,
        job: JobRow,
        change: ChangeRow,
    ): Boolean = plansOf(tx, job, change).any { id -> tx.steps(id).any { it.state in NOT_SENT || it.state in SENT } }

    /** The plans of [job]'s documents and subjects (every round of one) that are planned and not promoted. */
    private fun plansOf(
        tx: StateTx,
        job: JobRow,
        change: ChangeRow,
    ): List<String> =
        tx.affected(change.changeId).filter { it.state == AffectedRow.PLANNED }.flatMap { row ->
            if (row.isSubject) {
                tx.plansOfSubject(row.subjectId, job.generation, PlanRow.KIND_SUBJECT).map { it.planId }
            } else {
                listOfNotNull(row.planId)
            }
        }

    private fun cancelPlan(
        tx: StateTx,
        planId: String,
    ) {
        val plan = tx.lockPlan(planId) ?: return
        if (tx.abortedJobOf(plan) == null) return // promoted meanwhile
        val steps = tx.steps(planId)
        val reads = mutableMapOf<String?, Int>()
        steps.filter { it.state in SENT && it.runId != null }.groupBy { it.family }.forEach { (family, sent) ->
            // a reprocessing generation rides the lo lane
            reads += tx.deleteUnheld(Queues.work(family), sent.map { it.runId!! })
        }
        for (s in steps) {
            val read = reads[s.runId]
            if (s.state in NOT_SENT) {
                cancelStep(tx, s, JOB_ABORTED)
            } else if (s.state in SENT && read != null) {
                cancelStep(tx, s, if (read > 0) ABORTED_MAY_RUN else JOB_ABORTED)
            }
        }
        planner.refreshStatus(tx, planId)
    }

    private fun cancelStep(
        tx: StateTx,
        s: StepRow,
        why: String,
    ) {
        tx.putStep(
            s.copy(state = StepState.STEP_FAILED, error = why, notBefore = null, updatedAt = tx.now),
        )
        // a run left open would count as in flight, and refuse a withdrawal of its document for ever
        s.runId?.let(tx::run)?.takeIf { it.status == null }?.let {
            tx.putRun(it.copy(status = CompletionStatus.FAILED, finishedAt = tx.now, error = why))
        }
    }

    private companion object {
        val NOT_SENT = setOf(StepState.STEP_WAITING, StepState.STEP_READY)
        val SENT = setOf(StepState.STEP_QUEUED, StepState.STEP_RUNNING)
        val StepRow.cancelled get() = state == StepState.STEP_FAILED && error?.startsWith(JOB_ABORTED) == true
    }
}
