// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.state

import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.pgmq.PgmqMessage
import org.tatrman.pgmq.QueueMetrics
import java.time.Instant

/**
 * The processing state and the queues beside it (pgmq lives in the same `pipeline` DB),
 * behind one transaction boundary: a [tx] block's state writes, its [StateTx.send]s and its [StateTx.delete]s
 * commit together or not at all (advance the plan, send the next work items
 * and delete the `done` message in ONE transaction), so a crash between them leaves nothing half-done and the
 * message comes back after its visibility timeout.
 *
 * [ExposedProcessingState] is the deploy path (Exposed over the pool, pgmq on the same JDBC connection);
 * [InMemoryProcessingState] is the unit-spec twin, with the same visibility-timeout semantics on its queues.
 */
interface ProcessingState {
    fun <T> tx(block: StateTx.() -> T): T

    /** Consistent read-only pipeline state. Materialize rows here; catalogue/ACL reads run after it returns. */
    fun <T> readSnapshot(block: StateTx.() -> T): T = tx(block)

    /** pgmq `read`: hides the messages for [vtSeconds]; its own (autocommit) statement, as pgmq's read is. */
    fun read(
        queue: String,
        vtSeconds: Int,
        qty: Int,
    ): List<PgmqMessage>

    /** Creates each queue that is not there yet (idempotent; boot creates the loaded graphs' queues). */
    fun ensureQueues(queues: List<String>)

    fun metrics(queue: String): QueueMetrics

    /** The run ids of the messages on [queue], visible or not (recovery: a QUEUED step whose message is gone). */
    fun queuedRunIds(queue: String): Set<String>
}

/** What one transaction can read and write. [now] is the transaction's clock. */
interface StateTx {
    val now: Instant

    fun document(
        documentId: String,
        version: String,
    ): DocumentState?

    fun putDocument(d: DocumentState)

    /** Every registered document version (affected sets, the catalogue view, recovery). */
    fun documents(): List<DocumentState>

    fun plan(planId: String): PlanRow?

    /** The plan row, locked for the rest of the transaction (`FOR UPDATE`): completions of one plan serialize. */
    fun lockPlan(planId: String): PlanRow?

    fun putPlan(p: PlanRow)

    /**
     * `INSERT … ON CONFLICT (plan_id) DO NOTHING`: true when this call inserted [p]. A concurrent insert of the same
     * id makes this one wait for its commit, then answer false — so of two registrations of one version, one plans.
     */
    fun insertPlan(p: PlanRow): Boolean

    /** The plans of [subjectId] in [generation] of [kind], oldest first. */
    fun plansOfSubject(
        subjectId: String,
        generation: String,
        kind: String,
    ): List<PlanRow>

    /** The subjects with at least [atLeast] plans in [generation] of [kind], by subject id. */
    fun subjectsWithPlans(
        generation: String,
        kind: String,
        atLeast: Int,
    ): List<String>

    fun step(stepId: String): StepRow?

    fun steps(planId: String): List<StepRow>

    fun putStep(s: StepRow)

    fun deleteStep(stepId: String)

    /** `UPDATE steps SET remaining = remaining - 1 WHERE step_id = ? AND remaining > 0` — the new value, null when it was 0. */
    fun decrement(stepId: String): Int?

    fun stepsInState(
        state: StepState,
        limit: Int,
    ): List<StepRow>

    /** WAITING steps with a `not_before` at or before [at] (the subject debounce), oldest first. */
    fun dueSteps(
        at: Instant,
        limit: Int,
    ): List<StepRow>

    /** Records [runId] as applied; false when it already was — the completion idempotency key. */
    fun applyOnce(runId: String): Boolean

    fun run(runId: String): RunRow?

    fun putRun(r: RunRow)

    fun runs(q: RunQuery): List<RunRow>

    /** Every version row of [documentId]. */
    fun documentsOf(documentId: String): List<DocumentState> = documents().filter { it.documentId == documentId }

    /**
     * Holds every version row of [documentId] until the transaction ends (`FOR UPDATE`): a withdrawal checks for runs in
     * flight and writes the status under it, so no run starts in between. The in-memory twin needs none (one lock).
     */
    fun lockDocument(documentId: String) {}

    /**
     * Whether [documentId] is withdrawn, read under `FOR KEY SHARE`: a run start waits for a withdrawal in progress
     * (`FOR UPDATE`) and then sees its status, while the planner's own row updates (no key change) do not wait on it.
     */
    fun documentWithdrawn(documentId: String): Boolean =
        documentsOf(documentId).any {
            it.status ==
                DocumentState.WITHDRAWN
        }

    /** The ids of [documentId]'s runs still in flight (no completion yet). */
    fun inFlightRuns(documentId: String): List<String> =
        runs(RunQuery(documentId = documentId, limit = Int.MAX_VALUE)).filter { it.status == null }.map { it.runId }

    /**
     * The ids of the runs still in flight of [subjectIds]' subject plans, every generation: a subject run reads every
     * member, so a member's withdrawal waits for it.
     */
    fun inFlightSubjectRuns(subjectIds: Collection<String>): List<String> =
        if (subjectIds.isEmpty()) {
            emptyList()
        } else {
            runs(RunQuery(limit = Int.MAX_VALUE))
                .filter { r ->
                    r.status == null &&
                        plan(r.planId)?.let { it.kind == PlanRow.KIND_SUBJECT && it.subjectId in subjectIds } == true
                }.map { it.runId }
                .sorted()
        }

    fun putBundle(
        ref: String,
        planId: String,
        body: String,
    )

    fun bundle(ref: String): String?

    fun bundleRefOf(planId: String): String?

    fun send(
        queue: String,
        json: String,
    ): Long

    fun delete(
        queue: String,
        msgId: Long,
    ): Boolean

    fun archive(
        queue: String,
        msgId: Long,
    ): Boolean

    /**
     * Deletes the messages of [runIds] on [queue] that no worker holds (visible now); answers each run id it removed
     * with how often its message had been read. A read going on at the same time wins: the message it takes stays. One
     * read before may still have a run that outlived its hold.
     */
    fun deleteUnheld(
        queue: String,
        runIds: Collection<String>,
    ): Map<String, Int>

    // ── The runs lifecycle ──────────────────────────────────────────────────────────────────────────────────

    fun putChange(c: ChangeRow)

    fun change(changeId: String): ChangeRow?

    fun putAffected(a: AffectedRow)

    /** The documents of [changeId], by document id. */
    fun affected(changeId: String): List<AffectedRow>

    /** One row of [changeId] — a document, or a subject by [AffectedRow.subjectKey]. */
    fun affectedRow(
        changeId: String,
        documentId: String,
    ): AffectedRow?

    fun putJob(j: JobRow)

    fun job(jobId: String): JobRow?

    /** The job row, locked for the rest of the transaction: one promotion of a job at a time. */
    fun lockJob(jobId: String): JobRow?

    /**
     * One approval at a time, held to the end of the transaction: the reservation an approval reads —
     * the other jobs' status — is the one it commits against. Taken before any job row.
     */
    fun lockApprovals()

    /** The newest [limit] jobs before [before] (exclusive), ordered by created time then id, both descending. */
    fun jobs(
        limit: Int,
        before: JobRow? = null,
    ): List<JobRow>

    /**
     * The job [generation] is the approval's of; none for `g0`, registration traffic. One job each: approval takes
     * [nextGeneration] from the `generations` sequence, which [seedSequences] only moves forward (`setval(…, true)`).
     * No index enforces it, so the read relies on no order.
     */
    fun jobOfGeneration(generation: String): JobRow?

    /** A fresh reprocessing generation, `g<n>` (n ≥ 1; `g0` is registration traffic). */
    fun nextGeneration(): String

    /**
     * The generation and job sequences moved past [n] — a rebuilt `pipeline` DB never hands out a
     * generation or a job id the durable lineage and the warehouse already hold. Never moves one back.
     */
    fun seedSequences(n: Long)

    /** A fresh job id, `job-<n>`. */
    fun nextJobId(): String

    /** Records the `Processor` JSON of [family] at [versionHash] unless it is there (a manifest is immutable by hash). */
    fun putProcessorVersion(
        family: String,
        versionHash: String,
        json: String,
    )

    fun processorVersion(
        family: String,
        versionHash: String,
    ): String?

    fun putRegistryVersion(
        version: String,
        body: String,
    )

    fun registryVersion(version: String): String?

    // ── Run artefacts (hot) ──────────────────────────────────────────────────────────────────────────────

    /** `INSERT … ON CONFLICT (run_id) DO NOTHING` — a redelivered run writes its artefact once. */
    fun putArtefact(
        runId: String,
        json: String,
    )

    fun artefact(runId: String): String?

    /** The run ids of artefacts created before [before], oldest first (the sweeper's batch). */
    fun artefactsBefore(
        before: Instant,
        limit: Int,
    ): List<String>

    fun deleteArtefact(runId: String)
}
