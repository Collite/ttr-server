// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.state

import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.Usage
import java.time.Instant

/**
 * The rows of the `pipeline` DB (`docwh-pipeline-pg`, disposable — recovery rebuilds it from the
 * catalogue and the warehouse). Step and plan states are the proto's names (`STEP_*`, `PLAN_*`), so the DB, the
 * wire and the logs say the same thing.
 */
data class DocumentState(
    val documentId: String,
    val version: String,
    val feed: String,
    val subjectId: String,
    val assetId: String,
    val planId: String,
    val planHash: String,
    val status: String, // "planned", or WITHDRAWN
    val registeredAt: Instant,
) {
    companion object {
        /** Every version of a withdrawn document: no run starts for it again, and it is no subject's member. */
        const val WITHDRAWN = "withdrawn"
    }
}

/**
 * A plan: one feed graph instantiated for one document ([KIND_DOCUMENT]) or for one subject ([KIND_SUBJECT], the
 * subject-level families over every document of the subject; [round] counts the subject plans of one generation —
 * a document arriving after a round was dispatched opens the next one). [registryVersion] is the graph's, pinned;
 * [sourceId]/[documentUnitId] are what `split` loaded (null until it completes). [rerun] names the families a
 * reprocessing generation re-runs — empty for registration traffic.
 */
data class PlanRow(
    val planId: String,
    val kind: String,
    val documentId: String,
    val version: String,
    val subjectId: String,
    val feed: String,
    val generation: String,
    val round: Int,
    val status: PlanStatus,
    val registryVersion: String,
    val planHash: String,
    val sourceId: Long? = null,
    val documentUnitId: Long? = null,
    val createdAt: Instant,
    val rerun: List<String> = emptyList(),
) {
    companion object {
        const val KIND_DOCUMENT = "document"
        const val KIND_SUBJECT = "subject"
    }
}

/**
 * A step: one family at one unit scope — `document`, `section:<unit id>`, `subject:<id>`, or [SECTION_PENDING], the
 * one row a section-level family has until `split` completes and it expands into a row per section. [remaining] is
 * the barrier: how many of its source steps are not yet DONE or SKIPPED. [visibility] is the run visibility its
 * work items carry (`SHADOW` for a mentor or an auditor). [reused]: a reprocessing generation's step that did
 * not run — [runId] is the live run it reuses by reference. [errors]: the tick's consecutive failures
 * to decide or dispatch it, reset when it is dispatched. Its attempts' run ids are `<stepId>/<attempt>`
 * (`WorkItemDispatcher.runIdOf`), so the earlier ones need no column.
 */
data class StepRow(
    val stepId: String,
    val planId: String,
    val family: String,
    val versionHash: String,
    val unitScope: String,
    val unitId: Long?,
    val state: StepState,
    val remaining: Int,
    val dependsOn: List<String>,
    val whenExpr: String,
    val runId: String? = null,
    val attempt: Int = 1,
    val visibility: String,
    val notBefore: Instant? = null,
    val error: String? = null,
    val updatedAt: Instant,
    val reused: Boolean = false,
    val errors: Int = 0,
) {
    val terminalOk: Boolean get() = state == StepState.STEP_DONE || state == StepState.STEP_SKIPPED
    val active: Boolean
        get() = state == StepState.STEP_READY || state == StepState.STEP_QUEUED || state == StepState.STEP_RUNNING

    companion object {
        const val DOCUMENT = "document"
        const val SECTION_PENDING = "section:*"

        fun section(unitId: Long) = "section:$unitId"

        fun subject(subjectId: String) = "subject:$subjectId"
    }
}

/**
 * One attempt of one step. [status] is null while the run is in flight. [supersededBy] is the
 * run a promotion replaced it with (the warehouse's `runs_visibility` is the truth, this the operational copy).
 */
data class RunRow(
    val runId: String,
    val stepId: String,
    val planId: String,
    val family: String,
    val versionHash: String,
    val documentId: String,
    val visibility: String,
    val status: CompletionStatus? = null,
    val worker: String,
    val startedAt: Instant,
    val finishedAt: Instant? = null,
    val usage: Usage? = null,
    val artefactRef: String = "",
    val annotations: Int = 0,
    val generation: String,
    val error: String? = null,
    val verdictIds: List<String> = emptyList(),
    val supersededBy: String? = null,
)

data class RunQuery(
    val documentId: String? = null,
    val stepId: String? = null,
    val family: String? = null,
    val visibility: String? = null,
    val afterRunId: String? = null,
    val limit: Int = 100,
)

/**
 * A change (`AffectedSet`): one family at a version hash and visibility (a
 * role change is a change), and every family whose output follows from it ([familiesTransitive], the family first).
 * [roots] are the changed families as `family@hash/visibility` keys (a boot folds every family it finds
 * changed into one change; an aborted change's roots are not detected again).
 */
data class ChangeRow(
    val changeId: String,
    val family: String,
    val versionHash: String,
    val visibility: String,
    val familiesTransitive: List<String>,
    val createdAt: Instant,
    val roots: List<String> = emptyList(),
)

/**
 * A document a change affects: its newest registered [version], its candidate plan once planned, and how far it got.
 * A row with a [subjectId] is a **subject** of the job: the generation planned a candidate plan for
 * it ([planId], its last round), and the job is not promoted until that plan is COMPLETE and flipped. Its
 * [documentId] is the subject's scope ([subjectKey]), so it shares the table's key.
 */
data class AffectedRow(
    val changeId: String,
    val family: String,
    val versionHash: String,
    val documentId: String,
    val version: String,
    val planId: String? = null,
    val state: String = PENDING,
    val subjectId: String = "",
) {
    val isSubject: Boolean get() = subjectId.isNotEmpty()

    companion object {
        fun subjectKey(subjectId: String): String = "subject:$subjectId"

        const val PENDING = "pending"
        const val PLANNED = "planned"
        const val PROMOTED = "promoted"
        const val SKIPPED = "skipped"
    }
}

/**
 * A reprocessing job: one change, one candidate [generation] — empty while
 * `JOB_ESTIMATED`, taken at approval.
 */
data class JobRow(
    val jobId: String,
    val family: String,
    val versionHash: String,
    val generation: String,
    val scopeJson: String?,
    val documents: Long,
    val done: Long,
    val costEstimateUsd: Double,
    val status: JobStatus,
    val changeId: String,
    val priority: String,
    val verdict: String? = null,
    val reportRef: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** Why the job is where it is, when that is not plain from its counters (a held subject, nothing to promote). */
    val detail: String? = null,
)
