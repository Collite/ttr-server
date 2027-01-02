// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.dispatch.WorkItemDispatcher
import org.tatrman.docwh.pipeline.errorNumber
import org.tatrman.docwh.pipeline.keptWords
import org.tatrman.docwh.pipeline.kinds.EmbedEngine
import org.tatrman.docwh.pipeline.kinds.EmbedKind
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.plan.ReprocessRefusedException
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.ChangeRow
import org.tatrman.docwh.pipeline.state.DocumentState
import org.tatrman.docwh.pipeline.state.JobRow
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.RunQuery
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.RunVisibility

/**
 * A lifecycle call refused: [kind] says which (the gRPC status and the HTTP code follow from it), [slug] is the answer.
 */
class LifecycleException(
    val kind: Kind,
    val slug: String,
    detail: String,
    /** `job/overlap`: every open job that holds one of the documents. */
    val jobs: List<String> = emptyList(),
) : RuntimeException("$slug: $detail") {
    enum class Kind { NOT_FOUND, INVALID, PRECONDITION, UNAVAILABLE }
}

/**
 * The runs lifecycle (candidate → active → superseded, never overwrite; a version bump re-runs the
 * affected set):
 *
 * - [reprocess] — a family at the version the pack has loaded → its change ([AffectedSets]: the families that follow,
 *   the documents) and a job, `JOB_ESTIMATED`, with its cost: Σ over the affected steps of their family's
 *   `budget.max_cost_per_run_usd`. The families the affected documents' plans cannot lend (another version hash or
 *   visibility: the planner re-runs them anyway) join the change with their readers, so the estimate and the approval
 *   cover them. Nothing runs before approval. At boot [detectChanges] folds every family whose loaded
 *   version hash or visibility differs from what the current plans ran into ONE change and job
 * over the documents not at it yet. A job may not share a document with another job that
 *   holds it: [reprocess] refuses `job/overlap` with any open job, so the operator sees a pending one; [approve] with
 *   an approved, running or evaluated one — approval takes the reservation, an ESTIMATED job holds nothing,
 *   one approval at a time ([StateTx.lockApprovals]).
 * - [approve] — `JOB_APPROVED` with the job's generation `g<n>`, taken now and not at the estimate (the
 *   reservation orders the approvals over a document, so its generations are promoted in number order — the order
 *   recovery ranks live runs by). Then [advance] plans the generation per document, one transaction each
 *   ([Planner.planGeneration]: the change's families CANDIDATE on the `lo` lane, the rest REUSED by reference, the
 *   split always reused), and the job is `JOB_RUNNING`. A document whose generation plans a subject plan
 *   adds the subject to the job. [advance] runs again on every tick, so an approval interrupted half-way goes on;
 *   a job left with nothing to promote is closed.
 * - [evaluate] — the gate's verdict (`POST /v1/jobs/{id}/evaluation`; the experiment machinery fills it later),
 *   `JOB_EVALUATED`. Until then an operator promotes by hand; a `no-go` holds the job back (`job/no-go`).
 * - [promoteJob] — per document whose candidate plan is COMPLETE, or PARTIAL through SHADOW steps alone
 *   ([promotable]): the warehouse's `POST /load/supersede {old, new}` for every pair of a re-run step and the live
 *   step it replaces (a pair the warehouse already flipped — read through `POST /runs/states` — is not sent again, so
 *   a retry never supersedes twice; a run the warehouse never recorded — docproc records one only when it loaded
 *   output — is registered empty first, and an unrecorded old run has nothing visible to retire), then ONE pipeline
 *   transaction: the runs flipped (`superseded_by`), the live steps SUPERSEDED, the document's current plan the
 *   candidate one, the job's `done` advanced, and the steps of [Planner.ACTIVE_ONLY_KINDS] (`record-etl`,
 *   `lemmatize`, `compile` — their sinks are not run-versioned, so a candidate wrote only its artefact, and the
 *   warehouse has nothing of theirs to flip) re-dispatched at ACTIVE. A candidate that reuses a run the warehouse has
 *   superseded since is refused `job/stale`. Then each subject of the job whose members are all promoted and whose
 *   candidate plan is so too is promoted the same way; one that is not done yet keeps the job `JOB_RUNNING` (PARTIAL
 *   or FAILED: named in the job's detail — `RetryPlan` or `AbortJob`). A warehouse failure stops the job there: what
 *   came before it is promoted, it and the rest untouched, the job `JOB_RUNNING`; the next [promoteJob] resumes at
 *   it. Every document and subject promoted → `JOB_PROMOTED`.
 * - [promoteRun] — one candidate run (a chunk run with the embed runs that embed it), the same way, outside any job's
 *   counters; never an aborted job's, nor a no-go job's. [abort] — `JOB_ABORTED`; the
 *   steps no worker holds are cancelled, the candidate runs stay CANDIDATE (never visible), and the boot does not
 *   detect the change again.
 *
 * A step the candidate SKIPPED (its `when:` turned false) whose live step had output retires that output: an empty
 * run (`<step>/retire`) is loaded and supersedes it — and so does a family demoted to mentor or auditor, whose
 * SHADOW run is recorded only (the warehouse would make it ACTIVE).
 */
class RunLifecycle(
    private val pack: Pack,
    private val planner: Planner,
    private val dispatcher: WorkItemDispatcher,
    private val state: ProcessingState,
    private val store: StoreClient,
    /** How many runs one read of [liveSteps] takes (paged, never capped). */
    private val runsPage: Int = RUNS_PAGE,
) {
    private val log = LoggerFactory.getLogger(RunLifecycle::class.java)
    private val affectedSets = AffectedSets(pack, planner)
    private val cancellation = StepCancellation(planner, state)

    init {
        // a page of 0 runs never comes back short, and the read would never end
        require(runsPage > 0) { "runsPage must be at least 1: $runsPage" }
    }

    fun reprocess(
        family: String,
        version: String,
        scopeJson: String?,
        priority: String,
    ): JobRow {
        val def =
            pack.processors[family]
                ?: throw LifecycleException(LifecycleException.Kind.NOT_FOUND, "reprocess/unknown-family", family)
        if (version.isNotEmpty() && version != def.manifest.version) {
            throw LifecycleException(
                LifecycleException.Kind.PRECONDITION,
                "reprocess/version-not-loaded",
                "the pack has $family v${def.manifest.version}; reprocess names the loaded version (or none)",
            )
        }
        if (priority.isNotEmpty() && priority != WorkItemDispatcher.LO) {
            throw LifecycleException(
                LifecycleException.Kind.INVALID,
                "reprocess/priority",
                "a reprocessing generation rides the lo lane; '$priority' is not served",
            )
        }
        val scope = parseScope(scopeJson)
        val families = affectedSets.familiesTransitive(family)
        val split = families.firstOrNull { pack.processors[it]?.manifest?.kind == Planner.SPLIT_KIND }
        if (split != null) {
            throw LifecycleException(
                LifecycleException.Kind.PRECONDITION,
                "reprocess/split",
                "$family reaches $split: the unit tree is not run-versioned — register a new document version",
            )
        }
        return state.tx { estimate(this, listOf(family), scope, scopeJson, detected = false) }
    }

    /**
     * The families a subject's rebuild starts at: the subject-level families no other subject-level family feeds
     * (`consolidate-review` in hartland-mini; the affected set brings the ones after it). Read from the pack.
     */
    fun subjectRebuildRoots(): List<String> =
        pack.feeds.values
            .flatMap { g ->
                val subjectLevel =
                    g.processors
                        .filter { it.role != RETIRED_ROLE && it.manifest.graph.unit == SUBJECT_UNIT }
                        .map { it.family }
                        .toSet()
                g.processors.filter { p ->
                    p.family in subjectLevel && planner.dependsOn(g, p).none { it in subjectLevel && it != p.family }
                }
            }.map { it.family }
            .distinct()

    /**
     * A withdrawal's rebuild of [subjectIds]: ONE job over all of them, `JOB_ESTIMATED` as [reprocess] leaves it, from
     * [subjectRebuildRoots], scoped `{"subjectIds": [...]}`. Never approved here. `job/overlap` (its [LifecycleException.jobs]
     * the open jobs that hold one of the subjects' documents) as [reprocess] refuses it.
     */
    fun prepareRebuild(subjectIds: List<String>): JobRow {
        val roots = subjectRebuildRoots()
        if (roots.isEmpty()) refuse("rebuild/no-subject-family", "the pack has no subject-level family to rebuild")
        val scopeJson = JsonObject(mapOf("subjectIds" to JsonArray(subjectIds.map(::JsonPrimitive)))).toString()
        val scope = ReprocessScope(subjectIds = subjectIds.toSet())
        return state.tx { estimate(this, roots, scope, scopeJson, detected = false) }
    }

    /**
     * At boot (a pack reload): every family whose loaded version hash or visibility differs from a step of the current
     * plans of the newest document versions ([AffectedSets.isStale]) is a change — all of them together ONE change and
     * one job in `JOB_ESTIMATED` (two jobs over one document would promote each other's superseded
     * runs), over the documents not at it yet that have split (one that has not is refused
     * `reprocess/not-split`, so its job would close empty at every boot) and are not withdrawn. A family an
     * open job covers is left to it; a family at a hash whose job was aborted is not detected again (an explicit
     * [reprocess] still is). A split change opens nothing: it applies to new registrations. Never runs anything.
     */
    fun detectChanges(): List<JobRow> =
        state.tx {
            val subjects = HashMap<String, List<StepRow>>()
            val current =
                AffectedSets
                    .newestVersions(documents())
                    .filter { affectedSets.hasSplit(this, it) }
                    .flatMap { affectedSets.currentSteps(this, it, subjects) }
            val jobs = jobs(OPEN_JOBS)
            val covered =
                jobs.filter { it.status in OPEN }.flatMap {
                    change(
                        it.changeId,
                    )?.familiesTransitive.orEmpty()
                }
            val aborted =
                jobs.filter { it.status == JobStatus.JOB_ABORTED }.flatMap { change(it.changeId)?.roots.orEmpty() }
            val split = pack.processors.values.filter { it.manifest.kind == Planner.SPLIT_KIND }
            for (def in split) {
                val was = current.filter { it.family == def.family && it.versionHash != def.versionHash }
                if (was.isNotEmpty()) {
                    log.info(
                        "pack change: {} @ {} — the unit tree belongs to the document version: new registrations " +
                            "split with it, {} live documents keep theirs",
                        def.family,
                        def.versionHash,
                        was.size,
                    )
                }
            }
            val roots =
                affectedSets.order().filter { family ->
                    val def = pack.processors[family] ?: return@filter false
                    def.role != Planner.RETIRED &&
                        def.manifest.kind != Planner.SPLIT_KIND &&
                        family !in covered &&
                        rootKey(family) !in aborted &&
                        current.any { it.family == family && affectedSets.isStale(it) } &&
                        affectedSets.familiesTransitive(family).none {
                            pack.processors[it]?.manifest?.kind == Planner.SPLIT_KIND
                        }
                }
            if (roots.isEmpty()) return@tx emptyList()
            val job = estimate(this, roots, ReprocessScope(), null, detected = true)
            log.info(
                "pack change: {} → job {} (JOB_ESTIMATED, {} documents)",
                roots.joinToString { rootKey(it) },
                job.jobId,
                job.documents,
            )
            listOf(job)
        }

    fun approve(jobId: String): JobRow {
        state.tx {
            lockApprovals() // two approvals over one document would each read the other ESTIMATED
            val job = lockJob(jobId) ?: notFound(jobId)
            when (job.status) {
                JobStatus.JOB_ESTIMATED -> {
                    val docs = affected(job.changeId).filter { it.state == AffectedRow.PENDING }.map { it.documentId }
                    refuseOverlap(this, jobId, docs.toSet(), RESERVING)
                    // the generation is the approval's — the reservation orders a document's approvals, so its
                    // generations are planned and promoted in number order (recovery ranks by the number)
                    putJob(job.copy(status = JobStatus.JOB_APPROVED, generation = nextGeneration(), updatedAt = now))
                }
                JobStatus.JOB_ABORTED -> refuse("job/aborted", jobId)
                JobStatus.JOB_PROMOTED -> refuse("job/promoted", jobId)
                else -> Unit // approved already: advance
            }
        }
        advance(jobId)
        return state.tx { job(jobId)!! }
    }

    /** Plans the pending documents of the approved/running jobs (each in its own transaction); the tick calls it. */
    fun advance() {
        state
            .tx { jobs(OPEN_JOBS) }
            .filter { it.status == JobStatus.JOB_APPROVED || it.status == JobStatus.JOB_RUNNING }
            .forEach { j ->
                runCatching {
                    advance(
                        j.jobId,
                    )
                }.onFailure { log.error("advancing {} failed: {}", j.jobId, it.message, it) }
            }
    }

    private fun advance(jobId: String) {
        val job = state.tx { job(jobId) } ?: return
        if (job.status != JobStatus.JOB_APPROVED && job.status != JobStatus.JOB_RUNNING) return
        val change = state.tx { change(job.changeId) } ?: return
        for (row in state.tx { affected(job.changeId) }.filter { it.state == AffectedRow.PENDING }) {
            try {
                state.tx { planOne(this, job, change, row) }
            } catch (e: ReprocessRefusedException) {
                log.warn("{}: {} not planned ({})", jobId, row.documentId, e.message)
                state.tx { putAffected(row.copy(state = AffectedRow.SKIPPED)) }
            }
        }
        state.tx {
            val j = lockJob(jobId)!!
            if (j.status == JobStatus.JOB_ABORTED) return@tx
            val rows = affected(j.changeId)
            when {
                rows.none { it.state == AffectedRow.PENDING || it.state == AffectedRow.PLANNED } &&
                    rows.none { it.state == AffectedRow.PROMOTED } -> {
                    // Nothing was planned (every document refused or gone) — nothing to promote, ever
                    val skipped = rows.count { it.state == AffectedRow.SKIPPED }
                    putJob(
                        j.copy(
                            status = JobStatus.JOB_PROMOTED,
                            updatedAt = now,
                            detail =
                                "nothing to promote: $skipped of ${j.documents} documents were not planned " +
                                    "(refused or gone — the log names each)",
                        ),
                    )
                    log.warn("{}: closed with nothing to promote ({} documents not planned)", jobId, skipped)
                }
                j.status == JobStatus.JOB_APPROVED && rows.none { it.state == AffectedRow.PENDING } ->
                    putJob(j.copy(status = JobStatus.JOB_RUNNING, updatedAt = now))
            }
        }
    }

    private fun planOne(
        tx: StateTx,
        job: JobRow,
        change: ChangeRow,
        row: AffectedRow,
    ) {
        // the job's row held to the end: an abort waits for this document, or this document sees the abort
        if (tx.lockJob(job.jobId)?.status == JobStatus.JOB_ABORTED) return
        val doc =
            tx.document(row.documentId, row.version)?.takeIf { _ ->
                tx.documentsOf(row.documentId).none { it.status == DocumentState.WITHDRAWN }
            }
                ?: return tx.putAffected(row.copy(state = AffectedRow.SKIPPED))
        val live = tx.plan(doc.planId) ?: return tx.putAffected(row.copy(state = AffectedRow.SKIPPED))
        val graph =
            pack.feeds[doc.feed]
                ?: throw ReprocessRefusedException(
                    "reprocess/unknown-feed",
                    "${doc.documentId}: feed ${doc.feed} left the pack",
                )
        val r = planner.planGeneration(tx, doc, live, graph, job.generation, change.familiesTransitive.toSet())
        dispatcher.dispatch(tx, r.ready)
        tx.putAffected(row.copy(planId = r.plan.planId, state = AffectedRow.PLANNED))
        // the generation planned the subject's candidate plan — the job is not promoted before it is
        if (doc.subjectId.isNotEmpty()) {
            val subjectPlan = tx.plansOfSubject(doc.subjectId, job.generation, PlanRow.KIND_SUBJECT).lastOrNull()
            val key = AffectedRow.subjectKey(doc.subjectId)
            if (subjectPlan != null && tx.affectedRow(change.changeId, key) == null) {
                tx.putAffected(
                    AffectedRow(
                        change.changeId,
                        change.family,
                        change.versionHash,
                        key,
                        "",
                        subjectPlan.planId,
                        AffectedRow.PLANNED,
                        doc.subjectId,
                    ),
                )
            }
        }
    }

    fun evaluate(
        jobId: String,
        verdict: String,
        reportRef: String,
    ): JobRow =
        state.tx {
            val job = lockJob(jobId) ?: notFound(jobId)
            if (verdict !in VERDICTS) {
                throw LifecycleException(LifecycleException.Kind.INVALID, "job/verdict", "'$verdict' is not go | no-go")
            }
            if (job.status != JobStatus.JOB_RUNNING && job.status != JobStatus.JOB_EVALUATED) {
                refuse("job/not-running", "$jobId is ${job.status.name}")
            }
            job
                .copy(
                    status = JobStatus.JOB_EVALUATED,
                    verdict = verdict,
                    reportRef = reportRef,
                    updatedAt = now,
                ).also(::putJob)
        }

    /**
     * `JOB_ABORTED`, then every step of the job that no worker holds is cancelled ([StepCancellation]; the plans of what
     * the job has promoted are left alone). A step a worker holds is answered as usual, its cost recorded, and nothing
     * starts after it. The detail counts both. The same abort again finishes one that was cut off after the status, and
     * so does the next start ([finishAborts]).
     */
    fun abort(jobId: String): JobRow {
        val (job, change) =
            state.tx {
                val job = lockJob(jobId) ?: notFound(jobId)
                if (job.status == JobStatus.JOB_PROMOTED) refuse("job/promoted", jobId)
                val aborted =
                    if (job.status == JobStatus.JOB_ABORTED) {
                        job
                    } else {
                        job
                            .copy(
                                status = JobStatus.JOB_ABORTED,
                                updatedAt = now,
                                detail = ABORTED_DETAIL,
                            ).also(::putJob)
                    }
                aborted to change(job.changeId)
            }
        if (job.generation.isEmpty() || change == null) return job // never approved: no step of it exists
        val steps = cancellation.cancel(job, change)
        val detail =
            "aborted: ${steps.cancelled} steps cancelled" +
                (if (steps.mayRun > 0) " (${steps.mayRun} read before, whose runs may still go on)" else "") +
                ", ${steps.held} held by a worker (what has started runs to its " +
                "end, and its cost is recorded); $NOT_DETECTED_AGAIN"
        log.info("{}: {}", jobId, detail)
        return state.tx {
            val current = lockJob(jobId)!!
            if (current.detail == detail) current else current.copy(detail = detail, updatedAt = now).also(::putJob)
        }
    }

    /** At the start: every aborted job that still has open steps is cancelled to its end (an abort that was cut off). */
    fun finishAborts() {
        val open =
            state.tx {
                jobs(OPEN_JOBS).filter { j ->
                    j.status == JobStatus.JOB_ABORTED &&
                        j.generation.isNotEmpty() &&
                        change(j.changeId)?.let { cancellation.unfinished(this, j, it) } == true
                }
            }
        open.forEach { j ->
            runCatching {
                abort(
                    j.jobId,
                )
            }.onFailure { log.error("finishing the abort of {}: {}", j.jobId, it.message, it) }
        }
    }

    fun job(jobId: String): JobRow = state.tx { job(jobId) } ?: notFound(jobId)

    fun jobs(limit: Int): List<JobRow> = state.tx { jobs(limit) }

    /** The job's change with its documents. */
    fun affectedSet(jobId: String): Pair<ChangeRow, List<AffectedRow>> =
        state.tx {
            val job = job(jobId) ?: notFound(jobId)
            (change(job.changeId) ?: notFound(job.changeId)) to affected(job.changeId)
        }

    fun promoteJob(jobId: String): JobRow {
        val job = state.tx { job(jobId) } ?: notFound(jobId)
        when (job.status) {
            JobStatus.JOB_ESTIMATED -> refuse("job/not-approved", "$jobId is JOB_ESTIMATED: ApproveJob first")
            JobStatus.JOB_ABORTED -> refuse("job/aborted", jobId)
            JobStatus.JOB_PROMOTED -> return job
            JobStatus.JOB_EVALUATED ->
                if (job.verdict == NO_GO) {
                    refuse("job/no-go", "$jobId was evaluated no-go (${job.reportRef}): EvaluateJob{go} or AbortJob")
                }
            else -> Unit
        }
        advance(jobId)
        for (row in state.tx { affected(job.changeId) }.filter { !it.isSubject && it.state == AffectedRow.PLANNED }) {
            refuseAborted(jobId)
            val (plan, promotable) =
                state.tx { row.planId?.let { plan(it) }?.let { it to promotable(this, it) } } ?: continue
            if (!promotable) {
                log.info("{}: {} is {} — not promoted yet", jobId, row.documentId, plan.status.name)
                continue
            }
            interruptible(jobId, job, row.documentId) { promoteDocument(jobId, row, plan) }
        }
        for (row in state.tx { affected(job.changeId) }.filter { it.isSubject && it.state == AffectedRow.PLANNED }) {
            refuseAborted(jobId)
            interruptible(jobId, job, row.documentId) { promoteSubject(jobId, row, job.generation) }
        }
        return state.tx { job(jobId)!! }
    }

    /** An abort during a promotion stops it before the next document; what was promoted before stays promoted. */
    private fun refuseAborted(jobId: String) {
        if (state.tx { job(jobId) }?.status == JobStatus.JOB_ABORTED) refuse(JOB_ABORTED, jobId)
    }

    /**
     * Whether [plan] can be promoted: it is COMPLETE, or PARTIAL through SHADOW steps alone. A mentor or an auditor gates
     * nobody, so its failure does not hold back what the other steps wrote; the plan stays PARTIAL, which shows it.
     */
    private fun promotable(
        tx: StateTx,
        plan: PlanRow,
    ): Boolean =
        plan.status == PlanStatus.PLAN_COMPLETE ||
            plan.status == PlanStatus.PLAN_PARTIAL &&
            tx.steps(plan.planId).all { it.terminalOk || it.visibility == Planner.SHADOW }

    /** A warehouse failure on [what] stops the job there (`job/promote-interrupted`); a refusal passes as it is. */
    private fun interruptible(
        jobId: String,
        job: JobRow,
        what: String,
        promote: () -> Unit,
    ) {
        try {
            promote()
        } catch (e: LifecycleException) {
            throw e
        } catch (e: Exception) {
            val why = keptWords(e, errorNumber())
            log.error("{}: the promotion of {} was interrupted ({})", jobId, what, why, e)
            val done = state.tx { job(jobId)!!.done }
            throw LifecycleException(
                LifecycleException.Kind.UNAVAILABLE,
                "job/promote-interrupted",
                "$what: $why — $done of ${job.documents} documents promoted; " +
                    "PromoteJob again resumes here",
            )
        }
    }

    /**
     * `PromoteRun`: one candidate run active, the live run of its step superseded — with the runs of its step's
     * [promotionSet], in one flip, whichever is asked for: a chunk run alone
     * would supersede the live chunks while the new chunks' vectors stay in a CANDIDATE embed run retrieval does not
     * read, and an embed run alone would supersede the live vectors while their chunks are live. Each member is refused
     * `run/not-candidate` or `run/not-done` as the asked one is, naming it; the answer is the asked run. A run of an
     * aborted job is refused `job/aborted`, and one of a job evaluated no-go `job/no-go`, as PromoteJob refuses the job
     *.
     */
    fun promoteRun(runId: String): RunRow {
        val (run, pairs) =
            state.tx {
                val run = run(runId) ?: notFound(runId)
                val step = step(run.stepId) ?: notFound(run.stepId)
                val plan = plan(run.planId) ?: notFound(run.planId)
                if (plan.generation == Planner.LIVE_GENERATION || run.visibility != Planner.CANDIDATE) {
                    refuse("run/not-candidate", "$runId is ${run.visibility} in ${plan.generation}")
                }
                if (step.runId != runId || step.state != StepState.STEP_DONE) {
                    refuse("run/not-done", "$runId is not its step's finished attempt (${step.state.name})")
                }
                // An aborted job's run is not promoted, as PromoteJob refuses the
                // job; nor a no-go job's. A plan's generation is its job's, and the run's
                // plan is its partners' too: one check for the set
                val job = jobOfGeneration(plan.generation)
                job?.takeIf { it.status == JobStatus.JOB_ABORTED }?.let {
                    refuse(
                        "job/aborted",
                        "$runId is of ${it.jobId}, which was aborted: Reprocess opens the change again",
                    )
                }
                job?.takeIf { it.status == JobStatus.JOB_EVALUATED && it.verdict == NO_GO }?.let {
                    refuse(
                        "job/no-go",
                        "$runId is of ${it.jobId}, evaluated no-go (${it.reportRef}): EvaluateJob{go} or AbortJob",
                    )
                }
                val partners = promotionSet(this, plan, step)
                val live = liveSteps(this, plan, listOf(step) + partners)
                // a document's generations are promoted in number order (recovery ranks live
                // runs by it), so a run of an older generation than its step's live run is stale. The live run, not the
                // document's plan: a PromoteRun leaves that behind. The backstop behind job/aborted
                live[step.stepId]?.runId?.let { run(it) }?.let { liveRun ->
                    if (Planner.generationNumber(liveRun.generation) > Planner.generationNumber(plan.generation)) {
                        refuse(
                            "run/stale",
                            "$runId is ${plan.generation}; the live run ${liveRun.runId} is ${liveRun.generation}",
                        )
                    }
                }
                for (p in partners) {
                    val why =
                        "${p.stepId} is promoted with $runId (a chunk run and the embed runs of its chunks go together)"
                    if (p.state != StepState.STEP_DONE || p.runId == null) {
                        refuse("run/not-done", "$why and is ${p.state.name}")
                    }
                    val partner = run(p.runId!!)
                    if (partner?.visibility != Planner.CANDIDATE) {
                        refuse("run/not-candidate", "$why and its run ${p.runId} is ${partner?.visibility}")
                    }
                }
                run to (listOf(step) + partners).map { s -> live[s.stepId]?.runId to s }
            }
        flip(pairs, run.generation)
        state.tx { record(this, pairs) }
        return state.tx { run(run.runId)!! }
    }

    /**
     * The steps of [plan] promoted with [first]: until nothing more joins, a
     * `chunk` step brings in each `embed` step that reads its family, and an `embed` step each `chunk` step whose
     * family it reads, at a covering scope — the same unit, or either step at the document, so a document embed over
     * section chunks brings in every section's chunk step. A reused step is left out: the live plan lent it, and
     * its run is the live one. So is a SHADOW step: `flip` sends none, so it has nothing to promote.
     */
    private fun promotionSet(
        tx: StateTx,
        plan: PlanRow,
        first: StepRow,
    ): List<StepRow> {
        val steps = tx.steps(plan.planId).filter { !it.reused && it.visibility != Planner.SHADOW }
        val set = linkedMapOf(first.stepId to first)
        val todo = ArrayDeque(listOf(first))
        while (todo.isNotEmpty()) {
            val s = todo.removeFirst()
            for (o in steps) {
                if (o.stepId !in set && covers(s, o) && (embedReads(s, o) || embedReads(o, s))) {
                    set[o.stepId] = o
                    todo += o
                }
            }
        }
        return set.values.drop(1)
    }

    /**
     * Whether [embed] is an `embed` step that reads [chunk]'s chunks, as [EmbedKind] reads its engine: `chunks` in
     * `what`, and `chunks.producer` [chunk]'s family or absent (every chunk family).
     */
    private fun embedReads(
        embed: StepRow,
        chunk: StepRow,
    ): Boolean {
        val m = pack.processors[embed.family]?.manifest?.takeIf { it.kind == Planner.EMBED_KIND } ?: return false
        if (pack.processors[chunk.family]?.manifest?.kind != Planner.CHUNK_KIND) return false
        val engine = EmbedEngine.of(m.engine)
        return EmbedEngine.CHUNKS in engine.what && (engine.producer == null || engine.producer == chunk.family)
    }

    private fun covers(
        a: StepRow,
        b: StepRow,
    ): Boolean = a.unitScope == b.unitScope || a.unitScope == StepRow.DOCUMENT || b.unitScope == StepRow.DOCUMENT

    // ── internals ─────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The change of [roots] and its job, `JOB_ESTIMATED`. The families are the roots' [AffectedSets.familiesTransitive],
     * widened by every family an affected document's plans cannot lend, with their readers, until nothing more
     * joins. A [detected] change covers the documents not at its roots yet; an explicit one every document with a
     * step of its families. An explicit one sharing a document with another open job is refused.
     */
    private fun estimate(
        tx: StateTx,
        roots: List<String>,
        scope: ReprocessScope,
        scopeJson: String?,
        detected: Boolean,
    ): JobRow {
        val first = pack.processors.getValue(roots.first())
        var families = affectedSets.familiesTransitive(roots)
        var docs: List<AffectedDocument>
        val subjects = HashMap<String, List<StepRow>>()
        while (true) {
            docs = affectedSets.documents(tx, families, scope, staleOf = roots.toSet().takeIf { detected })
            val unlendable =
                docs
                    .flatMap { affectedSets.currentSteps(tx, it.document, subjects) }
                    .filter { it.family !in families && affectedSets.isStale(it) }
                    .map { it.family }
                    .distinct()
            if (unlendable.isEmpty()) break
            log.info("{}: the live plans cannot lend {} — they join the change", roots, unlendable)
            families = affectedSets.familiesTransitive(families + unlendable)
        }
        if (!detected) refuseOverlap(tx, null, docs.map { it.document.documentId }.toSet(), OPEN)
        val n = tx.nextJobId().removePrefix("job-")
        val change =
            ChangeRow(
                "chg-$n",
                first.family,
                first.versionHash,
                planner.visibilityOf(first),
                families,
                tx.now,
                roots.map(::rootKey),
            ).also(tx::putChange)
        docs.forEach {
            tx.putAffected(
                AffectedRow(
                    change.changeId,
                    first.family,
                    first.versionHash,
                    it.document.documentId,
                    it.document.version,
                ),
            )
        }
        val cost = CostEstimate.of(pack, planner, affectedSets, docs.flatMap { d -> d.steps.map { it.family } })
        return JobRow(
            jobId = "job-$n",
            family = first.family,
            versionHash = first.versionHash,
            generation = "", // taken at approval
            scopeJson = scopeJson,
            documents = docs.size.toLong(),
            done = 0,
            costEstimateUsd = cost.usd,
            status = JobStatus.JOB_ESTIMATED,
            changeId = change.changeId,
            priority = WorkItemDispatcher.LO,
            createdAt = tx.now,
            updatedAt = tx.now,
            detail =
                listOfNotNull(
                    if (roots.size > 1) "one change for ${roots.size} families: ${change.roots}" else null,
                    cost.text(),
                ).joinToString("; ").ifEmpty { null },
        ).also(tx::putJob)
    }

    /**
     * `job/overlap` when another job in [holding] (not [jobId]) still has one of [documents] to plan or promote.
     * [reprocess] passes [OPEN], [approve] [RESERVING]: two ESTIMATED jobs over one document — a second release before
     * the first approval — would otherwise refuse each other's approval.
     */
    private fun refuseOverlap(
        tx: StateTx,
        jobId: String?,
        documents: Set<String>,
        holding: Set<JobStatus>,
    ) {
        if (documents.isEmpty()) return
        val holders =
            tx.jobs(OPEN_JOBS).filter { it.status in holding && it.jobId != jobId }.mapNotNull { other ->
                tx
                    .affected(other.changeId)
                    .filter { !it.isSubject && it.state in UNFINISHED && it.documentId in documents }
                    .map { it.documentId }
                    .takeIf { it.isNotEmpty() }
                    ?.let { other to it }
            }
        val (other, shared) = holders.firstOrNull() ?: return
        val then =
            if (jobId == null) {
                "promote or abort it first"
            } else {
                "approve $jobId once ${other.jobId} is promoted or aborted: $jobId then re-runs every " +
                    "family it was estimated with, those it shares with ${other.jobId} included (its " +
                    "estimate counts them)"
            }
        throw LifecycleException(
            LifecycleException.Kind.PRECONDITION,
            "job/overlap",
            "${other.jobId} (${other.status.name}) holds ${shared.size} of these documents " +
                "(${shared.take(3).joinToString()}…): $then",
            holders.map { it.first.jobId },
        )
    }

    private fun rootKey(family: String): String {
        val def = pack.processors.getValue(family)
        return "$family@${def.versionHash}/${planner.visibilityOf(def)}"
    }

    /**
     * The repair for subjects whose earlier live rounds an earlier release left live: for each of [subjectIds] (null:
     * every subject with two live rounds or more), the run of each earlier live round of a family that is DONE, ACTIVE
     * and not superseded, retired by the newest DONE round's run of the family at the same scope — in the warehouse
     * first (a run it holds ACTIVE is superseded, the newest registered empty if it does not know it), then here
     * (`runs.superseded_by`, the step SUPERSEDED). A family of [Planner.ACTIVE_ONLY_KINDS] loads nothing to retire.
     * [dryRun] changes nothing. Safe to repeat: a retired run is superseded, so a repeat finds nothing more.
     */
    fun retireEarlierRounds(
        subjectIds: List<String>?,
        dryRun: Boolean,
    ): List<EarlierRound> {
        val found =
            state.tx {
                val subjects =
                    subjectIds?.distinct()
                        ?: subjectsWithPlans(Planner.LIVE_GENERATION, PlanRow.KIND_SUBJECT, atLeast = 2)
                subjects.flatMap { earlierLiveRounds(this, it) }
            }
        if (dryRun || found.isEmpty()) return found
        val known = store.runStates(found.flatMap { listOf(it.runId, it.by) }.distinct())
        val registered = mutableSetOf<String>()
        for (r in found) {
            if (known[r.runId]?.state != ACTIVE) continue
            if (known[r.by] == null && registered.add(r.by)) {
                store.loadAnnotations(r.by, RunVisibility.ACTIVE, emptyList(), null)
            }
            store.supersede(r.runId, r.by)
        }
        state.tx {
            for (r in found) {
                val run = run(r.runId)?.takeIf { it.supersededBy == null } ?: continue
                putRun(run.copy(supersededBy = r.by))
                step(run.stepId)?.takeIf { it.runId == r.runId }?.let {
                    putStep(it.copy(state = StepState.STEP_SUPERSEDED, updatedAt = now))
                }
            }
        }
        log.info("retired {} earlier live round run(s): {}", found.size, found.map { "${it.runId} by ${it.by}" })
        return found
    }

    /** [subjectId]'s earlier live rounds' runs that [retireEarlierRounds] retires, per family and scope. */
    private fun earlierLiveRounds(
        tx: StateTx,
        subjectId: String,
    ): List<EarlierRound> {
        val done =
            tx.plansOfSubject(subjectId, Planner.LIVE_GENERATION, PlanRow.KIND_SUBJECT).flatMap { p ->
                tx
                    .steps(p.planId)
                    .filter {
                        it.state == StepState.STEP_DONE &&
                            it.runId != null &&
                            it.visibility == Planner.ACTIVE &&
                            pack.processors[it.family]?.manifest?.kind !in Planner.ACTIVE_ONLY_KINDS
                    }.map { p.round to it }
            }
        return done
            .groupBy { (_, s) -> s.family to s.unitScope }
            .values
            .flatMap { rounds ->
                val newest = rounds.maxBy { it.first }
                rounds
                    .filter { (round, s) ->
                        round < newest.first &&
                            tx.run(s.runId!!)?.let { it.supersededBy == null && it.visibility == Planner.ACTIVE } ==
                            true
                    }.map { (round, s) -> EarlierRound(subjectId, s.family, round, s.runId!!, newest.second.runId!!) }
            }.sortedWith(compareBy({ it.family }, { it.round }))
    }

    /** One document of [jobId]: the warehouse first (idempotent), then one pipeline transaction. */
    private fun promoteDocument(
        jobId: String,
        row: AffectedRow,
        candidate: PlanRow,
    ) {
        val pairs = state.tx { pairsOf(this, candidate) }
        refuseStale(candidate, row.documentId)
        flip(pairs, candidate.generation)
        state.tx {
            val j = lockJob(jobId)!!
            val current = affectedRow(j.changeId, row.documentId)!!
            if (current.state == AffectedRow.PROMOTED) return@tx
            record(this, pairs)
            val doc = document(row.documentId, row.version)!!
            putDocument(doc.copy(planId = candidate.planId, planHash = candidate.planHash))
            putAffected(current.copy(state = AffectedRow.PROMOTED))
            settleJob(this, j.copy(done = j.done + 1))
            rearm(this, candidate, pairs.map { it.second })
            log.info("{}: {}@{} promoted ({} runs)", jobId, row.documentId, row.version, pairs.size)
        }
    }

    /**
     * a subject of [jobId]: its generation's last round, once every member is the current plan and the
     * round is COMPLETE, flipped like a document; until then the job stays `JOB_RUNNING` (a PARTIAL or FAILED round is
     * named in the job's detail: `RetryPlan` or `AbortJob` — never a silent `JOB_PROMOTED`).
     */
    private fun promoteSubject(
        jobId: String,
        row: AffectedRow,
        generation: String,
    ) {
        val ready =
            state.tx {
                val plan = plansOfSubject(row.subjectId, generation, PlanRow.KIND_SUBJECT).lastOrNull()
                if (plan == null) {
                    // nothing of the subject was planned in the generation after all: nothing to hold the job for
                    putAffected(row.copy(state = AffectedRow.SKIPPED))
                    settleJob(this, lockJob(jobId)!!)
                    return@tx null
                }
                val members = Planner.membersOf(this, plan)
                if (members.any { m -> document(m.documentId, m.version)?.planId != m.planId }) return@tx null
                if (!promotable(this, plan)) {
                    if (plan.status == PlanStatus.PLAN_PARTIAL || plan.status == PlanStatus.PLAN_FAILED) {
                        val j = lockJob(jobId)!!
                        val why =
                            "subject ${row.subjectId}: ${plan.planId} is ${plan.status.name} — RetryPlan or AbortJob"
                        if (j.detail != why &&
                            j.status != JobStatus.JOB_ABORTED
                        ) {
                            putJob(j.copy(detail = why, updatedAt = now))
                        }
                    }
                    log.info("{}: subject {} is {} — not promoted yet", jobId, row.subjectId, plan.status.name)
                    return@tx null
                }
                plan to pairsOf(this, plan)
            } ?: return
        val (plan, pairs) = ready
        refuseStale(plan, row.documentId)
        flip(pairs, generation)
        state.tx {
            val j = lockJob(jobId)!!
            val current = affectedRow(j.changeId, row.documentId)!!
            if (current.state == AffectedRow.PROMOTED) return@tx
            record(this, pairs)
            putAffected(current.copy(planId = plan.planId, state = AffectedRow.PROMOTED))
            settleJob(this, j.copy(detail = j.detail?.takeIf { !it.startsWith("subject ${row.subjectId}:") }))
            rearm(this, plan, pairs.map { it.second })
            log.info("{}: subject {} promoted in {} ({} runs)", jobId, row.subjectId, generation, pairs.size)
        }
    }

    /** [j] written back: `JOB_PROMOTED` when no document or subject is left to plan or promote. */
    private fun settleJob(
        tx: StateTx,
        j: JobRow,
    ) {
        val left = tx.affected(j.changeId).count { it.state in UNFINISHED }
        val status =
            when {
                // aborted while the warehouse switched this one: it is promoted, the job stays aborted
                j.status == JobStatus.JOB_ABORTED -> j.status
                left == 0 -> JobStatus.JOB_PROMOTED
                j.status == JobStatus.JOB_APPROVED -> JobStatus.JOB_RUNNING
                else -> j.status
            }
        tx.putJob(j.copy(status = status, updatedAt = tx.now))
    }

    /**
     * The backstop for a reused run: a run [candidate] reuses that the warehouse has superseded since it was planned (another job's
     * promotion replaced it) — the candidate would put superseded output back as the current plan: `job/stale`.
     */
    private fun refuseStale(
        candidate: PlanRow,
        what: String,
    ) {
        val reused = state.tx { steps(candidate.planId) }.filter { it.reused }.mapNotNull { it.runId }
        if (reused.isEmpty()) return
        val gone =
            store
                .runStates(reused.distinct())
                .values
                .filter { it.state == SUPERSEDED }
                .map { it.runId }
        if (gone.isNotEmpty()) {
            refuse(
                "job/stale",
                "$what: ${candidate.planId} reuses ${gone.size} run(s) the warehouse has superseded since " +
                    "(${gone.take(3).joinToString()}): AbortJob, then Reprocess",
            )
        }
    }

    /**
     * The re-run steps of [candidate] that ran (DONE), each with the live run it replaces (null = none); a SKIPPED one,
     * or a SHADOW one whose live step was ACTIVE (a family demoted to mentor or auditor, whether its run answered or
     * failed), retires the live run through an empty `<step>/retire` run.
     */
    private fun pairsOf(
        tx: StateTx,
        candidate: PlanRow,
    ): List<Pair<String?, StepRow>> {
        val steps = tx.steps(candidate.planId).filter { !it.reused }
        val live = liveSteps(tx, candidate, steps)
        val pairs =
            steps.flatMap { s ->
                val old = live[s.stepId]

                fun retire() = old!!.runId to s.copy(runId = s.stepId + RETIRE, visibility = Planner.CANDIDATE)
                when {
                    s.state == StepState.STEP_SKIPPED -> listOfNotNull(old?.let { retire() })
                    s.state == StepState.STEP_FAILED && s.visibility == Planner.SHADOW ->
                        listOfNotNull(old?.takeIf { it.visibility == Planner.ACTIVE }?.let { retire() })
                    s.state != StepState.STEP_DONE || s.runId == null || s.visibility == Planner.ACTIVE -> emptyList()
                    s.visibility == Planner.SHADOW ->
                        listOfNotNull(null to s, old?.takeIf { it.visibility == Planner.ACTIVE }?.let { retire() })
                    else -> listOf(old?.runId to s)
                }
            }
        return if (candidate.kind == PlanRow.KIND_SUBJECT) pairs + earlierRounds(tx, candidate, pairs) else pairs
    }

    /**
     * A subject candidate also retires every earlier live round of its subject, not only the current plan's
     * ([liveSteps]): each live-generation round's run of a paired family at the same scope that is DONE, ACTIVE and not
     * superseded — rounds that ran before a later live round retired them, or whose retirement failed.
     */
    private fun earlierRounds(
        tx: StateTx,
        candidate: PlanRow,
        pairs: List<Pair<String?, StepRow>>,
    ): List<Pair<String?, StepRow>> {
        val paired = pairs.mapNotNull { it.first }.toSet()
        val rounds = tx.plansOfSubject(candidate.subjectId, Planner.LIVE_GENERATION, PlanRow.KIND_SUBJECT)
        return pairs
            .filter { (_, s) -> s.visibility != Planner.SHADOW }
            .flatMap { (_, s) ->
                rounds
                    .flatMap { p ->
                        tx.steps(p.planId).filter {
                            it.family == s.family &&
                                it.unitScope == s.unitScope &&
                                it.state == StepState.STEP_DONE &&
                                it.runId != null &&
                                it.runId !in paired &&
                                tx.run(it.runId)?.let { r ->
                                    r.supersededBy == null && r.visibility == Planner.ACTIVE
                                } ==
                                true
                        }
                    }.map { it.runId to s }
            }
    }

    /**
     * The live step each of [steps] replaces, keyed by step id (absent = none), found from the
     * runs: a `PromoteRun` makes its run live but leaves `document.planId` on the plan before it (only PromoteJob moves
     * it), so a document's plan no longer says where its live runs are. Of the document's ACTIVE runs of a step's
     * family (live-born or promoted: a candidate generation's runs are CANDIDATE or SHADOW until then),
     * in a document plan of [candidate]'s version at the step's scope: one not superseded, its step's finished attempt
     * (a failed earlier attempt is not) — the highest generation's. A scope with no ACTIVE run keeps the current plan's
     * step if that is SHADOW (a mentor or auditor goes live only by registration or PromoteJob, which moves the plan).
     * A subject plan keeps the subject's current plan ([livePlanOf]). That plan's steps are read once, and only if a
     * step needs them.
     */
    private fun liveSteps(
        tx: StateTx,
        candidate: PlanRow,
        steps: List<StepRow>,
    ): Map<String, StepRow> {
        // a step's counterpart: its family at its scope, the first in the plan's order
        val pointerSteps by lazy {
            livePlanOf(tx, candidate)
                ?.let { tx.steps(it.planId) }
                .orEmpty()
                .groupBy { it.family to it.unitScope }
                .mapValues { it.value.first() }
        }

        fun current(s: StepRow) =
            pointerSteps[s.family to s.unitScope]?.takeIf { it.runId != null && it.state == StepState.STEP_DONE }
        if (candidate.kind != PlanRow.KIND_DOCUMENT) {
            return steps.mapNotNull { s -> current(s)?.let { s.stepId to it } }.toMap()
        }
        val plans = mutableMapOf<String, PlanRow?>()

        fun ofVersion(planId: String) =
            plans.getOrPut(planId) { tx.plan(planId) }?.let {
                it.kind == PlanRow.KIND_DOCUMENT && it.version == candidate.version
            } == true
        return steps
            .groupBy { it.family }
            .flatMap { (family, ofFamily) ->
                val byScope =
                    activeRuns(tx, candidate.documentId, family)
                        .filter { it.supersededBy == null && it.planId != candidate.planId && ofVersion(it.planId) }
                        .mapNotNull { r ->
                            tx.step(r.stepId)?.takeIf { it.runId == r.runId && it.state == StepState.STEP_DONE }?.let {
                                r to it
                            }
                        }.groupBy { it.second.unitScope }
                        .mapValues { (scope, live) ->
                            if (live.size > 1) {
                                log.warn(
                                    "{} {} at {}: {} live runs ({}) — the highest generation's is paired, the rest stay",
                                    candidate.documentId,
                                    family,
                                    scope,
                                    live.size,
                                    live.joinToString { it.first.runId },
                                )
                            }
                            live.maxBy { Planner.generationNumber(it.first.generation) }.second
                        }
                ofFamily.mapNotNull { s ->
                    val live = byScope[s.unitScope] ?: current(s)?.takeIf { it.visibility == Planner.SHADOW }
                    live?.let { s.stepId to it }
                }
            }.toMap()
    }

    /** [documentId]'s ACTIVE runs of [family], every page of [runsPage]. */
    private fun activeRuns(
        tx: StateTx,
        documentId: String,
        family: String,
    ): List<RunRow> {
        val runs = mutableListOf<RunRow>()
        do {
            val page =
                tx.runs(
                    RunQuery(
                        documentId = documentId,
                        family = family,
                        visibility = Planner.ACTIVE,
                        afterRunId = runs.lastOrNull()?.runId,
                        limit = runsPage,
                    ),
                )
            runs += page
        } while (page.size == runsPage)
        return runs
    }

    /** The plan [candidate] replaces: the document's current plan, or the subject's current plan. */
    private fun livePlanOf(
        tx: StateTx,
        candidate: PlanRow,
    ): PlanRow? =
        if (candidate.kind == PlanRow.KIND_DOCUMENT) {
            tx.document(candidate.documentId, candidate.version)?.let { tx.plan(it.planId) }?.takeIf {
                it.planId != candidate.planId
            }
        } else {
            affectedSets.currentSubjectPlan(tx, candidate.subjectId, except = candidate.generation)
        }

    /**
     * The warehouse half: each pair not flipped yet is superseded. A SHADOW run is not sent (the warehouse would make
     * it ACTIVE), nor a run of [Planner.ACTIVE_ONLY_KINDS] (its candidate wrote only its artefact: nothing to flip).
     * The warehouse records a run only when it loaded something (docproc's `if output:`), so a new run it does not
     * know is registered empty first (CANDIDATE, in [generation]), and an old run it does not know has nothing visible
     * to retire: `supersede(null, new)`.
     */
    private fun flip(
        pairs: List<Pair<String?, StepRow>>,
        generation: String,
    ) {
        val sent =
            pairs.filter { (_, s) ->
                s.visibility != Planner.SHADOW &&
                    pack.processors[s.family]?.manifest?.kind !in Planner.ACTIVE_ONLY_KINDS
            }
        if (sent.isEmpty()) return
        val known = store.runStates(sent.flatMap { listOfNotNull(it.first, it.second.runId) }.distinct())
        for ((old, s) in sent) {
            val new = s.runId!!
            val n = known[new]
            val o = old?.let(known::get)
            if (n?.state == ACTIVE && (o == null || o.state == SUPERSEDED)) continue
            if (n == null) store.loadAnnotations(new, RunVisibility.CANDIDATE, emptyList(), generation)
            store.supersede(old?.takeIf { o != null }, new)
        }
    }

    /** The pipeline half: the runs and steps of [pairs] flipped. */
    private fun record(
        tx: StateTx,
        pairs: List<Pair<String?, StepRow>>,
    ) {
        for ((old, s) in pairs) {
            val new = s.runId!!
            tx.run(new)?.let {
                tx.putRun(it.copy(visibility = if (s.visibility == Planner.SHADOW) Planner.SHADOW else Planner.ACTIVE))
            }
            old?.let { o ->
                tx.run(o)?.let { tx.putRun(it.copy(supersededBy = new)) }
                tx.steps(tx.run(o)?.planId ?: "").firstOrNull { it.runId == o }?.let {
                    tx.putStep(it.copy(state = StepState.STEP_SUPERSEDED, updatedAt = tx.now))
                }
            }
            tx.step(s.stepId)?.takeIf { it.visibility == Planner.CANDIDATE }?.let {
                tx.putStep(it.copy(visibility = Planner.ACTIVE, updatedAt = tx.now))
            }
        }
    }

    /** The promoted plan's ACTIVE-only sinks run again at ACTIVE, and what reads them after them. */
    private fun rearm(
        tx: StateTx,
        plan: PlanRow,
        promoted: List<StepRow>,
    ) {
        val sinks =
            promoted
                .filter {
                    it.state == StepState.STEP_DONE &&
                        !it.runId.orEmpty().endsWith(RETIRE) &&
                        pack.processors[it.family]?.manifest?.kind in Planner.ACTIVE_ONLY_KINDS
                }.map { it.stepId }
                .toSet()
        if (sinks.isEmpty()) return
        dispatcher.dispatch(tx, planner.rearmActive(tx, plan.planId, sinks))
    }

    private fun parseScope(scopeJson: String?): ReprocessScope {
        if (scopeJson.isNullOrBlank()) return ReprocessScope()
        val o =
            runCatching { Json.parseToJsonElement(scopeJson) as JsonObject }.getOrNull()
                ?: throw LifecycleException(
                    LifecycleException.Kind.INVALID,
                    "reprocess/scope",
                    "scope_json is not a JSON object",
                )
        val unknown = o.keys - setOf("feed", "documentIds", "subjectIds")
        if (unknown.isNotEmpty()) {
            throw LifecycleException(
                LifecycleException.Kind.INVALID,
                "reprocess/scope",
                "unknown keys ${unknown.sorted()}",
            )
        }

        // a present key that is not an array of strings is refused — never read as "no narrowing"
        fun list(k: String): Set<String> {
            val v = o[k] ?: return emptySet()
            val items = (v as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            if (items == null || items.any { it == null }) {
                throw LifecycleException(
                    LifecycleException.Kind.INVALID,
                    "reprocess/scope",
                    "$k must be an array of strings",
                )
            }
            return items.filterNotNull().toSet()
        }
        val feed =
            o["feed"]?.let {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                    ?: throw LifecycleException(
                        LifecycleException.Kind.INVALID,
                        "reprocess/scope",
                        "feed must be a string",
                    )
            }
        if (feed != null && feed !in pack.feeds) {
            throw LifecycleException(
                LifecycleException.Kind.INVALID,
                "reprocess/scope",
                "feed $feed is not in the pack",
            )
        }
        return ReprocessScope(feed, list("documentIds"), list("subjectIds"))
    }

    private fun notFound(id: String): Nothing =
        throw LifecycleException(
            LifecycleException.Kind.NOT_FOUND,
            if (id.startsWith("job-")) "job/not-found" else "run/not-found",
            id,
        )

    private fun refuse(
        slug: String,
        detail: String,
    ): Nothing = throw LifecycleException(LifecycleException.Kind.PRECONDITION, slug, detail)

    private companion object {
        const val ACTIVE = "ACTIVE"
        const val SUPERSEDED = "SUPERSEDED"
        const val RETIRE = "/retire"
        private const val RETIRED_ROLE = "retired"
        private const val SUBJECT_UNIT = "subject"
        const val OPEN_JOBS = 1000

        const val RUNS_PAGE = 1000
        const val NO_GO = "no-go"
        private const val NOT_DETECTED_AGAIN = "a boot does not open this change again; Reprocess opens it explicitly"
        private const val ABORTED_DETAIL = "aborted: $NOT_DETECTED_AGAIN"
        val OPEN =
            setOf(JobStatus.JOB_ESTIMATED, JobStatus.JOB_APPROVED, JobStatus.JOB_RUNNING, JobStatus.JOB_EVALUATED)

        /** The open jobs that hold their documents: approved and on. */
        val RESERVING = OPEN - JobStatus.JOB_ESTIMATED
        val UNFINISHED = setOf(AffectedRow.PENDING, AffectedRow.PLANNED)
        val VERDICTS = setOf("go", NO_GO)
    }
}

/** An earlier live round's run of [family] that the repair retires (a dry run: would retire) by the newest round's [by]. */
data class EarlierRound(
    val subjectId: String,
    val family: String,
    val round: Int,
    val runId: String,
    val by: String,
)
