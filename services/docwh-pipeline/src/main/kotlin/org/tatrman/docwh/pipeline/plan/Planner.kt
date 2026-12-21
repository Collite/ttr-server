// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.plan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PredicateAnnotation
import org.tatrman.docwh.pipeline.manifest.ProcessingGraph
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.state.DocumentState
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.docwh.pipeline.v1.StepState
import java.security.MessageDigest
import java.time.Duration

/**
 * A reprocessing request this release refuses ([slug] is the operator's answer): a split to re-run, a document
 * whose live plan has not split, a family the pack does not have.
 */
class ReprocessRefusedException(
    val slug: String,
    detail: String,
) : RuntimeException("$slug: $detail")

/** A document plan as [Planner.planDocument] left it: the plan, and the steps it made READY (the dispatcher's). */
class PlanResult(
    val plan: PlanRow,
    val ready: List<StepRow>,
    val created: Boolean,
)

/**
 * The planner: instantiates a feed's [ProcessingGraph] for a document
 * as rows of `plans`/`steps`, and advances it as steps finish. Every call runs inside the caller's [StateTx] — the
 * completion that finished a step, the registration that made the plan — with the plan row locked, so one plan's
 * completions apply one at a time.
 *
 * **Unit scopes.** A `unit: document` family is one step (`document`); a `unit: section` family is one
 * [StepRow.SECTION_PENDING] row until `split` completes, then one step per section unit (`section:<id>`), expanded
 * **lazily** from the split's `childUnitIds`; a `unit: subject` family lives in the subject's plan (below). The
 * family of `kind: split` runs first: every other step depends on it, through `Section` or implicitly (the unit tree
 * must exist; an `import` reads the bundle it stages).
 *
 * **Readiness.** A step reads the families [ProcessingGraph.sourcesOf] names for its `consumes` and those
 * [ProcessingGraph.whenSourcesOf] names for the types its `when:` reads — its `depends_on`. [StepRow.remaining] counts the source
 * steps of a compatible scope not yet DONE or SKIPPED (a section step reads the document's and its own section's; a
 * document step every scope's — the join barrier) and is decremented once per source finishing, guarded in the
 * consumer by the completion's `applied_completions` row. At 0 the `when:` is evaluated **lazily** (only now are its
 * types' producers done for that scope): the annotations of the scope are read from the warehouse
 * (`GET /annotations?unitId|sourceId&types`, active) and [ProcessorDef.predicate] decides READY or SKIPPED. A SKIPPED
 * step is an answer: its successors' barriers decrement as for DONE. An `import` step with no staged bundle is SKIPPED.
 * A FAILED step blocks its successors (they stay WAITING) and the plan ends PARTIAL; the other branches go on.
 *
 * **Visibility.** Registration traffic is generation [LIVE_GENERATION], visibility ACTIVE; a `mentor`/`auditor` is
 * planned SHADOW and gates nobody (the graph gives it no outbound edge). A `retired` family is not planned.
 *
 * **Subjects.** A document with a `subject_id` whose feed has `unit: subject` families joins the subject's open
 * plan — [subjectPlanId], one per subject and generation, and per **round**: a round is open while none of its steps
 * has left WAITING (decided under the round's plan lock, so a tick dispatching it and a registration joining it
 * serialize). Joining re-arms the root steps' `not_before` to now + [debounce], so a burst of documents makes one
 * step. The subject's **members** are [membersOf]: the newest plan of each document of the subject. A
 * **root** subject step (it reads no other subject-level family) is READY when its `not_before` has passed and every
 * member has its source families DONE or SKIPPED ([decideDue], called by the dispatcher's tick); a member's FAILED
 * source — its split included — fails it, naming the member. A subject step reading another subject-level family
 * waits only for that family (its barrier): the root step it reads already waited for the members. A due step whose
 * members are not done yet is re-armed to now + [debounce], so waiting rows never pin the head of the due queue; a
 * barrier-free subject step left undecided anywhere else gets `not_before = now`, so the tick revisits it. A
 * document arriving after a round left WAITING opens the next round over the whole subject.
 *
 * `plan_hash` is the SHA-256 over the ordered `(family, version_hash, unit)` of the planned families — the graph's
 * shape for this document, stable across restarts.
 */
class Planner(
    private val pack: Pack,
    private val store: StoreClient,
    val debounce: Duration = Duration.ofSeconds(30),
) {
    private val log = LoggerFactory.getLogger(Planner::class.java)

    /** Why [graph] cannot be planned by this release, or null. RegisterAsset refuses such a feed (`plan/unplannable`). */
    fun unplannable(graph: ProcessingGraph): String? {
        val planned = graph.processors.filter { it.role != RETIRED }
        val splits = planned.filter { it.manifest.kind == SPLIT_KIND }
        if (splits.size != 1) return "feed ${graph.feed} has ${splits.size} split families; a plan needs exactly one"
        if (splits
                .single()
                .manifest.graph.unit != StepRow.DOCUMENT
        ) {
            return "split runs at unit: document"
        }
        planned.firstOrNull { it.manifest.graph.unit !in UNITS }?.let {
            return "${it.family} has unit: ${it.manifest.graph.unit}; this release plans document | section | " +
                "subject " +
                "(a work item cannot name a chunk or an annotation yet)"
        }
        for (p in planned.filter { unitOf(it) != SUBJECT }) {
            dependsOn(graph, p).firstOrNull { unitOf(pack.processors.getValue(it)) == SUBJECT }?.let {
                return "${p.family} (unit ${unitOf(
                    p,
                )}) reads from $it (unit subject): a document plan cannot wait for a subject plan"
            }
        }
        return null
    }

    /**
     * Plans [doc] for [graph] (idempotent: an existing plan of this document version and generation is answered as it
     * is). Returns the steps that are READY at once — the split. Two concurrent calls for one version make one plan:
     * the plan row is inserted `ON CONFLICT DO NOTHING`, and the call that did not insert it answers the other's
     * plan (`created = false`) with no step written and nothing to dispatch.
     */
    fun planDocument(
        tx: StateTx,
        doc: SourceDocument,
        assetId: String,
        graph: ProcessingGraph,
        generation: String = LIVE_GENERATION,
    ): PlanResult {
        val planId = documentPlanId(doc.documentId, doc.version, generation)
        tx.plan(planId)?.let { return PlanResult(it, emptyList(), created = false) }
        val planned = graph.processors.filter { it.role != RETIRED }
        val docLevel = planned.filter { unitOf(it) != SUBJECT }
        val plan =
            PlanRow(
                planId = planId,
                kind = PlanRow.KIND_DOCUMENT,
                documentId = doc.documentId,
                version = doc.version,
                subjectId = doc.subjectId,
                feed = graph.feed,
                generation = generation,
                round = 1,
                status = PlanStatus.PLAN_PLANNING,
                registryVersion = graph.registryVersion,
                planHash = planHash(planned),
                createdAt = tx.now,
            )
        if (!tx.insertPlan(plan)) {
            // a concurrent registration of this version inserted it first (and committed: the insert waited for it)
            val theirs = tx.lockPlan(planId) ?: error("plan $planId was inserted concurrently and is gone")
            return PlanResult(theirs, emptyList(), created = false)
        }
        val steps =
            docLevel.map { p ->
                val deps = dependsOn(graph, p)
                StepRow(
                    stepId =
                        stepId(
                            planId,
                            p.family,
                            if (unitOf(p) ==
                                SECTION
                            ) {
                                StepRow.SECTION_PENDING
                            } else {
                                StepRow.DOCUMENT
                            },
                        ),
                    planId = planId,
                    family = p.family,
                    versionHash = p.versionHash,
                    unitScope = if (unitOf(p) == SECTION) StepRow.SECTION_PENDING else StepRow.DOCUMENT,
                    unitId = null,
                    state = StepState.STEP_WAITING,
                    remaining = deps.size,
                    dependsOn = deps,
                    whenExpr = p.manifest.graph.whenExpr,
                    visibility = visibilityOf(p),
                    updatedAt = tx.now,
                )
            }
        steps.forEach(tx::putStep)
        tx.putDocument(
            DocumentState(
                doc.documentId,
                doc.version,
                graph.feed,
                doc.subjectId,
                assetId,
                planId,
                plan.planHash,
                "planned",
                tx.now,
            ),
        )
        if (doc.subjectId.isNotEmpty() &&
            planned.any { unitOf(it) == SUBJECT }
        ) {
            joinSubject(tx, doc.subjectId, graph, generation)
        }
        val ready = settle(tx, plan, steps.filter { it.remaining == 0 })
        refreshStatus(tx, plan.planId)
        return PlanResult(tx.plan(planId)!!, ready, created = true)
    }

    /**
     * [step] finished in [state] (DONE, SKIPPED or FAILED). A DONE split expands the plan's section steps over
     * [childUnitIds]. Answers the steps this made READY. With [defer] (the completion consumer's
     * transaction kept throwing while it decided the successors), nothing is decided here: a successor whose barrier
     * reaches 0 stays WAITING with `not_before = now`, and the dispatcher's tick decides it on its own ([decideDue]).
     */
    fun onStepFinished(
        tx: StateTx,
        step: StepRow,
        state: StepState,
        childUnitIds: List<Long> = emptyList(),
        error: String? = null,
        defer: Boolean = false,
    ): List<StepRow> {
        val plan = tx.lockPlan(step.planId) ?: error("plan ${step.planId} of step ${step.stepId} is gone")
        val finished = step.copy(state = state, error = error, updatedAt = tx.now)
        tx.putStep(finished)
        val ready =
            when {
                state == StepState.STEP_DONE && pack.processors[step.family]?.manifest?.kind == SPLIT_KIND ->
                    expand(tx, plan, childUnitIds, defer)
                finished.terminalOk -> cascade(tx, plan, listOf(finished), defer)
                else -> emptyList()
            }
        refreshStatus(tx, plan.planId)
        return ready
    }

    /**
     * Skips, with [why], every step of [step]'s plan downstream of it that has not started (WAITING or READY): the
     * round [step] belongs to was retired on arrival by a later round, so its successors have nothing to add. A
     * successor already QUEUED or RUNNING is left to finish. Answers the skipped step ids.
     */
    fun skipSuccessors(
        tx: StateTx,
        step: StepRow,
        why: String,
    ): Set<String> {
        val steps = tx.steps(step.planId).associateBy { it.stepId }
        val readers = readersOf(steps.values)
        val skipped = linkedSetOf<String>()
        val queue = ArrayDeque(listOf(step))
        while (queue.isNotEmpty()) {
            val src = queue.removeFirst()
            for (id in readers[src.family].orEmpty()) {
                val e = steps[id] ?: continue
                if (id in skipped || !isSource(src, e)) continue
                if (e.state != StepState.STEP_WAITING && e.state != StepState.STEP_READY) continue
                tx.putStep(e.copy(state = StepState.STEP_SKIPPED, error = why, notBefore = null, updatedAt = tx.now))
                skipped += id
                queue.addLast(e)
            }
        }
        if (skipped.isNotEmpty()) refreshStatus(tx, step.planId)
        return skipped
    }

    /** The WAITING subject steps whose `not_before` has passed, oldest first (the dispatcher's tick decides each). */
    fun dueSteps(
        tx: StateTx,
        limit: Int = 100,
    ): List<StepRow> = tx.dueSteps(tx.now, limit)

    /**
     * Decides the due step [stepId] under its plan's lock — a subject step, or a document step whose decision was
     * deferred ([onStepFinished]'s `defer`): answers it when READY (the caller dispatches it in the same transaction);
     * a SKIPPED one cascades, a FAILED one blocks its successors; one still waiting for its members is re-armed to
     * now + [debounce]. Null when it is no longer due (another pass decided it) or not READY.
     */
    fun decideDue(
        tx: StateTx,
        stepId: String,
    ): StepRow? {
        val planId = tx.step(stepId)?.planId ?: return null
        val plan = tx.lockPlan(planId) ?: return null
        val current =
            tx.step(stepId)?.takeIf {
                it.state == StepState.STEP_WAITING && it.remaining == 0 && it.notBefore?.isAfter(tx.now) == false
            } ?: return null
        val decided =
            decide(tx, plan, current)?.let { if (plan.kind == PlanRow.KIND_DOCUMENT) it.copy(notBefore = null) else it }
        if (decided == null) {
            tx.putStep(current.copy(notBefore = tx.now.plus(debounce), updatedAt = tx.now))
            return null
        }
        tx.putStep(decided)
        if (decided.state == StepState.STEP_SKIPPED) cascade(tx, plan, listOf(decided))
        refreshStatus(tx, plan.planId)
        return decided.takeIf { it.state == StepState.STEP_READY }
    }

    /**
     * Plans [doc] again in the reprocessing [generation] from [live], the document's current plan:
     * every family of [rerun] — and every family [live] cannot lend: a step not DONE/SKIPPED, missing, or of another
     * version hash or visibility (a role change is a change) — is WAITING at CANDIDATE (SHADOW for a
     * mentor/auditor); every other step is **REUSED** by reference: DONE (or SKIPPED) with the live run's id, no work
     * item. A family is reused or re-run whole, so its work items' `consume.generationProducers` ([PlanRow.rerun]) can
     * hide its live output. The split is never re-run: the unit tree belongs to the document version, so a new split
     * is a new document version — a [rerun] naming it is `reprocess/split`; a live plan whose split has
     * not completed is `reprocess/not-split`. The live split is lent whatever its version hash (a split
     * change — a docwh-pipeline release moves its hash — applies to new registrations only), and the REUSED step
     * keeps the live split's own hash, so the plan shows what the tree was built with. The sections are the live
     * plan's. A subject's families join the generation's subject plan ([joinSubject]). Idempotent: the plan of
     * this generation, if it exists, is answered as it is. The document's current plan stays [live] until promotion.
     */
    fun planGeneration(
        tx: StateTx,
        doc: DocumentState,
        live: PlanRow,
        graph: ProcessingGraph,
        generation: String,
        rerun: Set<String>,
    ): PlanResult {
        val planId = documentPlanId(doc.documentId, doc.version, generation)
        tx.plan(planId)?.let { return PlanResult(it, emptyList(), created = false) }
        val planned = graph.processors.filter { it.role != RETIRED }
        val docLevel = planned.filter { unitOf(it) != SUBJECT }
        val liveSteps = tx.steps(live.planId).associateBy { it.family to it.unitScope }
        val split = planned.single { it.manifest.kind == SPLIT_KIND }
        val liveSplit = liveSteps[split.family to StepRow.DOCUMENT]
        val at = "${doc.documentId}@${doc.version}"
        if (split.family in rerun) {
            throw ReprocessRefusedException(
                "reprocess/split",
                "$at: ${split.family} cannot be re-run — the unit tree is not run-versioned; register a new version",
            )
        }
        if (liveSplit?.state != StepState.STEP_DONE || live.sourceId == null) {
            throw ReprocessRefusedException("reprocess/not-split", "$at: the live plan ${live.planId} has not split")
        }
        val sections =
            liveSteps.values
                .mapNotNull { s -> s.unitId.takeIf { s.unitScope.startsWith("section:") } }
                .ifEmpty {
                    if (docLevel.none { unitOf(it) == SECTION }) {
                        emptyList()
                    } else {
                        store
                            .unitsOf(live.sourceId)
                            .units
                            .filter { it.kind == SECTION_KIND }
                            .map { it.id }
                    }
                }.distinct()
                .sorted()

        fun scopesOf(p: ProcessorDef) =
            if (unitOf(p) == SECTION) sections.map(StepRow::section) else listOf(StepRow.DOCUMENT)
        val reusable =
            docLevel
                .filter { p ->
                    p.family == split.family ||
                        (p.family !in rerun && scopesOf(p).all { lends(liveSteps[p.family to it], p) })
                }.map { it.family }
                .toSet()
        val subjectRerun = planned.filter { unitOf(it) == SUBJECT && it.family in rerun }.map { it.family }
        val plan =
            PlanRow(
                planId = planId,
                kind = PlanRow.KIND_DOCUMENT,
                documentId = doc.documentId,
                version = doc.version,
                subjectId = doc.subjectId,
                feed = graph.feed,
                generation = generation,
                round = 1,
                status = PlanStatus.PLAN_PLANNING,
                registryVersion = graph.registryVersion,
                planHash = planHash(planned),
                sourceId = live.sourceId,
                documentUnitId = live.documentUnitId,
                createdAt = tx.now,
                rerun = (docLevel.map { it.family }.filter { it !in reusable } + subjectRerun).sorted(),
            )
        if (!tx.insertPlan(plan)) {
            val theirs = tx.lockPlan(planId) ?: error("plan $planId was inserted concurrently and is gone")
            return PlanResult(theirs, emptyList(), created = false)
        }
        val rows =
            docLevel.flatMap { p ->
                val deps = dependsOn(graph, p)
                scopesOf(p).map { scope ->
                    val id = stepId(planId, p.family, scope)
                    val l = liveSteps[p.family to scope]
                    if (p.family in reusable && l != null) {
                        l.copy(
                            stepId = id,
                            planId = planId,
                            remaining = 0,
                            dependsOn = deps,
                            notBefore = null,
                            reused = true,
                            updatedAt = tx.now,
                        )
                    } else {
                        StepRow(
                            stepId = id,
                            planId = planId,
                            family = p.family,
                            versionHash = p.versionHash,
                            unitScope = scope,
                            unitId = scope.removePrefix("section:").toLongOrNull(),
                            state = StepState.STEP_WAITING,
                            remaining = 0,
                            dependsOn = deps,
                            whenExpr = p.manifest.graph.whenExpr,
                            visibility = candidateVisibilityOf(p),
                            updatedAt = tx.now,
                        )
                    }
                }
            }
        val counted =
            rows.map { e ->
                if (e.state !=
                    StepState.STEP_WAITING
                ) {
                    e
                } else {
                    e.copy(remaining = rows.count { isSource(it, e) && !it.terminalOk })
                }
            }
        counted.forEach(tx::putStep)
        if (doc.subjectId.isNotEmpty() && planned.any { unitOf(it) == SUBJECT }) {
            joinSubject(tx, doc.subjectId, graph, generation, rerun, live.generation)
        }
        val ready = settle(tx, plan, counted.filter { it.state == StepState.STEP_WAITING && it.remaining == 0 })
        refreshStatus(tx, plan.planId)
        return PlanResult(tx.plan(planId)!!, ready, created = true)
    }

    /**
     * Promotion's re-dispatch: [stepIds] of [planId] — a promoted generation's steps whose
     * kind writes a sink the warehouse does not version by run (`record-etl`'s world rows, `lemmatize`'s
     * `content_lemmas`, `compile`'s pages; [ACTIVE_ONLY_KINDS]), which ran CANDIDATE and wrote only their artefact —
     * run again at ACTIVE: a new attempt, READY. Every step of the plan that reads one of them (transitively, the reused
     * ones aside) runs again at ACTIVE after it: WAITING behind a barrier of the re-armed sources. A SHADOW step keeps
     * its visibility: a SHADOW sink — a family demoted to mentor or auditor — is not re-armed at all,
     * since a mentor writes no sink, and a SHADOW reader runs again SHADOW. Answers the READY ones.
     */
    fun rearmActive(
        tx: StateTx,
        planId: String,
        stepIds: Set<String>,
    ): List<StepRow> {
        val plan = tx.lockPlan(planId) ?: return emptyList()
        val steps = tx.steps(planId)
        val byId = steps.associateBy { it.stepId }
        val readers = readersOf(steps)
        val closure = LinkedHashSet(stepIds.filter { byId[it]?.let { s -> s.visibility != SHADOW } == true })
        val queue = ArrayDeque(closure.mapNotNull(byId::get))
        while (queue.isNotEmpty()) {
            val x = queue.removeFirst()
            for (e in readers[x.family].orEmpty().mapNotNull(byId::get)) {
                if (e.stepId !in closure && !e.reused && e.terminalOk && isSource(x, e)) {
                    closure += e.stepId
                    queue.addLast(e)
                }
            }
        }
        val ready = mutableListOf<StepRow>()
        for (id in closure) {
            val s = byId.getValue(id)
            val sources = closure.count { src -> isSource(byId.getValue(src), s) }
            val next =
                s.copy(
                    state = if (sources == 0) StepState.STEP_READY else StepState.STEP_WAITING,
                    remaining = sources,
                    attempt = s.attempt + 1,
                    runId = null,
                    visibility = if (s.visibility == SHADOW) SHADOW else ACTIVE,
                    error = null,
                    updatedAt = tx.now,
                )
            tx.putStep(next)
            if (next.state == StepState.STEP_READY) ready += next
        }
        refreshStatus(tx, plan.planId)
        return ready
    }

    /**
     * The operator's retry: the FAILED step [stepId] runs again as its next attempt. It goes back to
     * WAITING behind the sources it still lacks and is decided as any step (a subject step re-checks its members, a
     * `when:` is evaluated again), so a retry never runs what is not ready. An earlier attempt the warehouse holds live
     * — it loaded output before failing — is superseded by the completion consumer when the new attempt is answered
     * (every attempt before it, by run id). Answers the steps this made READY; null when [stepId] is
     * not FAILED.
     */
    fun retry(
        tx: StateTx,
        stepId: String,
    ): List<StepRow>? {
        val s = tx.step(stepId)?.takeIf { it.state == StepState.STEP_FAILED } ?: return null
        val plan = tx.lockPlan(s.planId) ?: return null
        val steps = tx.steps(plan.planId)
        val waiting =
            s.copy(
                state = StepState.STEP_WAITING,
                remaining = steps.count { isSource(it, s) && !it.terminalOk },
                attempt = s.attempt + 1,
                runId = null,
                error = null,
                notBefore = null,
                updatedAt = tx.now,
                errors = 0,
            )
        tx.putStep(waiting)
        val ready = if (waiting.remaining == 0) settle(tx, plan, listOf(waiting)) else emptyList()
        refreshStatus(tx, plan.planId)
        return ready
    }

    /** Whether the live step [l] can be reused for [p]: answered, of [p]'s version hash and visibility. */
    private fun lends(
        l: StepRow?,
        p: ProcessorDef,
    ): Boolean = l != null && l.terminalOk && l.versionHash == p.versionHash && l.visibility == visibilityOf(p)

    /** A candidate generation's visibility: CANDIDATE, SHADOW for a mentor/auditor. */
    private fun candidateVisibilityOf(p: ProcessorDef): String = if (p.role in SHADOW_ROLES) SHADOW else CANDIDATE

    // ── internals ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** split is DONE: one step per section for every pending row, then every barrier recounted. */
    private fun expand(
        tx: StateTx,
        plan: PlanRow,
        sectionUnitIds: List<Long>,
        defer: Boolean = false,
    ): List<StepRow> {
        val steps = tx.steps(plan.planId)
        for (pending in steps.filter { it.unitScope == StepRow.SECTION_PENDING }) {
            tx.deleteStep(pending.stepId)
            sectionUnitIds.forEach { u ->
                val scope = StepRow.section(u)
                tx.putStep(
                    pending.copy(
                        stepId = stepId(plan.planId, pending.family, scope),
                        unitScope = scope,
                        unitId = u,
                        remaining = 0,
                        updatedAt = tx.now,
                    ),
                )
            }
        }
        val all = tx.steps(plan.planId)
        val waiting = all.filter { it.state == StepState.STEP_WAITING }
        val recounted = waiting.map { e -> e.copy(remaining = all.count { x -> isSource(x, e) && !x.terminalOk }) }
        recounted.forEach(tx::putStep)
        return settle(tx, plan, recounted.filter { it.remaining == 0 }, defer)
    }

    /**
     * Decrement the barriers [finished] steps release; settle those reaching 0 (SKIPPED ones cascade in turn). The
     * plan's steps are read once and indexed by the families they read.
     */
    private fun cascade(
        tx: StateTx,
        plan: PlanRow,
        finished: List<StepRow>,
        defer: Boolean = false,
    ): List<StepRow> {
        if (finished.isEmpty()) return emptyList()
        val ready = mutableListOf<StepRow>()
        val steps = tx.steps(plan.planId).associateByTo(LinkedHashMap()) { it.stepId }
        val readers = readersOf(steps.values)
        val queue = ArrayDeque(finished)
        while (queue.isNotEmpty()) {
            val src = queue.removeFirst()
            steps[src.stepId] = src
            val dependents =
                readers[src.family].orEmpty().mapNotNull { steps[it] }.filter {
                    it.state == StepState.STEP_WAITING && isSource(src, it)
                }
            for (e in dependents) {
                val left = tx.decrement(e.stepId) ?: continue
                if (left > 0) continue
                val current = tx.step(e.stepId)!!
                if (defer) {
                    due(tx, current)
                    continue
                }
                val decided = decide(tx, plan, current)
                if (decided == null) {
                    hold(tx, plan, current)
                    continue
                }
                tx.putStep(decided)
                steps[decided.stepId] = decided
                when (decided.state) {
                    StepState.STEP_READY -> ready += decided
                    StepState.STEP_SKIPPED -> queue.addLast(decided)
                    else -> Unit
                }
            }
        }
        return ready
    }

    /** Decide every barrier-free step of [candidates]: READY ones answered, SKIPPED ones cascaded. */
    private fun settle(
        tx: StateTx,
        plan: PlanRow,
        candidates: List<StepRow>,
        defer: Boolean = false,
    ): List<StepRow> {
        val ready = mutableListOf<StepRow>()
        val skipped = mutableListOf<StepRow>()
        for (c in candidates) {
            if (defer) {
                due(tx, c)
                continue
            }
            val decided = decide(tx, plan, c)
            if (decided == null) {
                hold(tx, plan, c)
                continue
            }
            tx.putStep(decided)
            if (decided.state == StepState.STEP_READY) ready += decided
            if (decided.state == StepState.STEP_SKIPPED) skipped += decided
        }
        return ready + cascade(tx, plan, skipped)
    }

    /**
     * A barrier-free subject step [decide] left undecided: it must not sit at `remaining = 0` with no `not_before`,
     * where nothing would revisit it — `not_before = now` hands it to the tick ([dueSteps]).
     */
    private fun hold(
        tx: StateTx,
        plan: PlanRow,
        s: StepRow,
    ) {
        if (plan.kind == PlanRow.KIND_SUBJECT && s.notBefore == null) {
            tx.putStep(s.copy(notBefore = tx.now, updatedAt = tx.now))
        }
    }

    /** A barrier-free step left for the tick ([decideDue]): `not_before = now`, unless it is armed already. */
    private fun due(
        tx: StateTx,
        s: StepRow,
    ) {
        if (s.notBefore == null) tx.putStep(s.copy(notBefore = tx.now, updatedAt = tx.now))
    }

    /** family → the steps whose `depends_on` names it. */
    private fun readersOf(steps: Collection<StepRow>): Map<String, List<String>> {
        val out = HashMap<String, MutableList<String>>()
        for (s in steps) s.dependsOn.forEach { out.getOrPut(it) { mutableListOf() } += s.stepId }
        return out
    }

    /** A barrier-free WAITING step → READY or SKIPPED; null = still waiting (a subject step before its debounce). */
    private fun decide(
        tx: StateTx,
        plan: PlanRow,
        s: StepRow,
    ): StepRow? {
        if (plan.kind == PlanRow.KIND_SUBJECT) return decideSubject(tx, plan, s)
        val def = pack.processors[s.family] ?: return notInPack(tx, s)
        if (def.manifest.kind == IMPORT_KIND && tx.bundleRefOf(plan.planId) == null) {
            return s.copy(state = StepState.STEP_SKIPPED, error = "no initial bundle to import", updatedAt = tx.now)
        }
        noRecords(tx, plan, s, def)?.let { return it }
        return evaluate(tx, def, s, plan, listOf(plan))
    }

    /**
     * A barrier-free subject step → READY, SKIPPED or FAILED over the subject's [membersOf]; null = still waiting
     * (before its debounce, or a root step whose members are not done). A step reading another subject-level family
     * does not re-check the members: that family's step already waited for them (the round's other members may be
     * mid-flight — a document of the next round — and must not strand it).
     */
    private fun decideSubject(
        tx: StateTx,
        plan: PlanRow,
        s: StepRow,
    ): StepRow? {
        if (s.notBefore != null && s.notBefore.isAfter(tx.now)) return null
        val def = pack.processors[s.family] ?: return notInPack(tx, s)
        val members = membersOf(tx, plan)
        if (members.isEmpty()) return null
        // the subject-level families it waits for in this plan (a reused one already waited for its members)
        val running =
            tx
                .steps(plan.planId)
                .filter { !it.reused }
                .map { it.family }
                .toSet()
        val inPlan = s.dependsOn.filter { f -> f in running && pack.processors[f]?.let(::unitOf) == SUBJECT }
        if (inPlan.isEmpty()) {
            // a root step: every member's sources (the split among them) DONE or SKIPPED; a FAILED one fails it
            val memberSteps = members.associateWith { m -> tx.steps(m.planId).filter { it.family in s.dependsOn } }
            for ((m, steps) in memberSteps) {
                steps.firstOrNull { it.state == StepState.STEP_FAILED }?.let { x ->
                    return s.copy(
                        state = StepState.STEP_FAILED,
                        error = "${m.documentId}@${m.version}: ${x.family} failed",
                        updatedAt = tx.now,
                    )
                }
            }
            for ((m, steps) in memberSteps) {
                if (m.documentUnitId == null) return null // its split has not completed: its sections do not exist yet
                if (steps.any { !it.terminalOk }) return null
            }
        }
        if (def.manifest.kind == RECORD_ETL_KIND && earlierRoundInFlight(tx, plan, s)) return null
        noRecords(tx, plan, s, def)?.let { return it }
        return evaluate(tx, def, s, plan, members)
    }

    /**
     * A live round's `record-etl` step waits while an earlier live round of the subject has the same family's step in
     * flight: that run read its round's Records already, and written after this one it would put the retired view back.
     */
    private fun earlierRoundInFlight(
        tx: StateTx,
        plan: PlanRow,
        s: StepRow,
    ): Boolean {
        if (plan.generation != LIVE_GENERATION) return false
        return tx
            .plansOfSubject(plan.subjectId, plan.generation, PlanRow.KIND_SUBJECT)
            .filter { it.round < plan.round }
            .any { p ->
                tx.steps(p.planId).any {
                    it.family == s.family &&
                        it.unitScope == s.unitScope &&
                        (it.state == StepState.STEP_QUEUED || it.state == StepState.STEP_RUNNING)
                }
            }
    }

    /**
     * a `record-etl` step whose in-plan sources all answered with Verdicts only (or nothing) is SKIPPED —
     * the ETL replaces a subject's rows wholesale, so zero Records would delete them. A source's run counts its
     * annotations with its verdicts (docproc's `annotationIds` include the `verdictIds`); a source reused from the live
     * generation is read the same way. Null = go on deciding.
     */
    private fun noRecords(
        tx: StateTx,
        plan: PlanRow,
        s: StepRow,
        def: ProcessorDef,
    ): StepRow? {
        if (def.manifest.kind != RECORD_ETL_KIND) return null
        val sources = tx.steps(plan.planId).filter { it.family in s.dependsOn && it.state == StepState.STEP_DONE }
        val runs = sources.mapNotNull { x -> x.runId?.let(tx::run) }
        if (runs.isEmpty() || runs.any { it.annotations > it.verdictIds.size }) return null
        log.info("{}: its sources wrote no Record (Verdicts only) — skipped, the subject's rows are kept", s.stepId)
        return s.copy(state = StepState.STEP_SKIPPED, error = "record-etl/no-records", updatedAt = tx.now)
    }

    private fun notInPack(
        tx: StateTx,
        s: StepRow,
    ): StepRow {
        log.warn("step {}: family {} is not in the loaded pack — the step fails", s.stepId, s.family)
        return s.copy(state = StepState.STEP_FAILED, error = "family/not-in-pack: ${s.family}", updatedAt = tx.now)
    }

    /** The `when:` of [def] over the annotations of [s]'s scope (the [scopePlans]' sources for a document/subject). */
    private fun evaluate(
        tx: StateTx,
        def: ProcessorDef,
        s: StepRow,
        plan: PlanRow,
        scopePlans: List<PlanRow>,
    ): StepRow {
        if (s.whenExpr.isBlank()) return s.copy(state = StepState.STEP_READY, updatedAt = tx.now)
        val types = def.whenTypes.map { it.name }.distinct()
        val generation = plan.generation.takeIf { it != LIVE_GENERATION }
        val annotations =
            if (s.unitId != null) {
                store.listAnnotations(
                    unitId = s.unitId,
                    types = types,
                    generation = generation,
                    generationProducers = plan.rerun,
                )
            } else {
                scopePlans
                    .mapNotNull {
                        it.sourceId
                    }.flatMap {
                        store.listAnnotations(
                            sourceId = it,
                            types = types,
                            generation = generation,
                            generationProducers = plan.rerun,
                        )
                    }
            }
        val seen =
            annotations.map {
                PredicateAnnotation(it.type, Json.parseToJsonElement(it.payloadJson.ifEmpty { "{}" }) as JsonObject)
            }
        val ok = def.predicate.evaluate(seen)
        log.debug("when {} of {} over {} annotations: {}", s.whenExpr, s.stepId, seen.size, ok)
        return if (ok) {
            s.copy(state = StepState.STEP_READY, updatedAt = tx.now)
        } else {
            s.copy(state = StepState.STEP_SKIPPED, error = "when: false", updatedAt = tx.now)
        }
    }

    /**
     * [subjectId]'s document joins the subject plan of [generation] (see the class KDoc). In a reprocessing generation
     * ([liveGeneration] set) a subject family outside [rerun] whose live step (the live generation's last round) can
     * lend its run is REUSED; with nothing to re-run, the generation has no subject plan.
     */
    private fun joinSubject(
        tx: StateTx,
        subjectId: String,
        graph: ProcessingGraph,
        generation: String,
        rerun: Set<String> = emptySet(),
        liveGeneration: String? = null,
    ) {
        val subjectLevel = graph.processors.filter { it.role != RETIRED && unitOf(it) == SUBJECT }
        val liveSteps =
            liveGeneration
                ?.let { g -> tx.plansOfSubject(subjectId, g, PlanRow.KIND_SUBJECT).lastOrNull() }
                ?.let { tx.steps(it.planId).associateBy { s -> s.family } }
        val reusable =
            if (liveSteps == null) {
                emptySet()
            } else {
                subjectLevel.filter { it.family !in rerun && lends(liveSteps[it.family], it) }.map { it.family }.toSet()
            }
        if (liveSteps != null && subjectLevel.all { it.family in reusable }) return
        var rounds = tx.plansOfSubject(subjectId, generation, PlanRow.KIND_SUBJECT)
        // lock first, then decide: a tick dispatching the last round holds this lock, so its steps are read after
        // its commit — a round it dispatched is closed, and this document opens the next one. The rounds are read again
        // under the lock: a registration that waited on it may find that the one before it opened the
        // next round meanwhile, and that round is the one to join (or to lock and check in turn)
        var last = rounds.lastOrNull()?.let { tx.lockPlan(it.planId) }
        while (last != null) {
            rounds = tx.plansOfSubject(subjectId, generation, PlanRow.KIND_SUBJECT)
            val newest = rounds.last()
            if (newest.planId == last.planId) break
            last = tx.lockPlan(newest.planId)
        }
        val notBefore = tx.now.plus(debounce)
        if (last != null && joinOpen(tx, last, notBefore)) return
        val round = (rounds.maxOfOrNull { it.round } ?: 0) + 1
        val plan =
            PlanRow(
                planId = subjectPlanId(subjectId, generation, round),
                kind = PlanRow.KIND_SUBJECT,
                documentId = "",
                version = "",
                subjectId = subjectId,
                feed = graph.feed,
                generation = generation,
                round = round,
                status = PlanStatus.PLAN_RUNNING,
                registryVersion = graph.registryVersion,
                planHash = planHash(subjectLevel),
                createdAt = tx.now,
                rerun = if (liveSteps == null) emptyList() else rerun.sorted(),
            )
        if (!tx.insertPlan(plan)) {
            // a concurrent registration opened this round first (the insert waited for its commit): join it
            tx.lockPlan(plan.planId)?.let { joinOpen(tx, it, notBefore) }
            return
        }
        val scope = StepRow.subject(subjectId)
        for (p in subjectLevel) {
            val deps = dependsOn(graph, p)
            val l = liveSteps?.get(p.family)
            if (p.family in reusable && l != null) {
                tx.putStep(
                    l.copy(
                        stepId = stepId(plan.planId, p.family, scope),
                        planId = plan.planId,
                        remaining = 0,
                        dependsOn = deps,
                        notBefore = null,
                        reused = true,
                        updatedAt = tx.now,
                    ),
                )
                continue
            }
            val inPlan = deps.count { it !in reusable && unitOf(pack.processors.getValue(it)) == SUBJECT }
            tx.putStep(
                StepRow(
                    stepId = stepId(plan.planId, p.family, scope),
                    planId = plan.planId,
                    family = p.family,
                    versionHash = p.versionHash,
                    unitScope = scope,
                    unitId = null,
                    state = StepState.STEP_WAITING,
                    remaining = inPlan,
                    dependsOn = deps,
                    whenExpr = p.manifest.graph.whenExpr,
                    visibility = if (liveSteps == null) visibilityOf(p) else candidateVisibilityOf(p),
                    notBefore = notBefore.takeIf { inPlan == 0 },
                    updatedAt = tx.now,
                ),
            )
        }
    }

    /**
     * Joins the subject round [round] (locked) when it is still open — none of its own steps has left WAITING: its
     * debounced steps re-armed to [notBefore]. False when it is closed (the caller opens the next round).
     */
    private fun joinOpen(
        tx: StateTx,
        round: PlanRow,
        notBefore: java.time.Instant,
    ): Boolean {
        val steps = tx.steps(round.planId)
        if (!steps.filter { !it.reused }.all { it.state == StepState.STEP_WAITING }) return false
        steps
            .filter { it.notBefore != null && it.state == StepState.STEP_WAITING }
            .forEach { tx.putStep(it.copy(notBefore = notBefore, updatedAt = tx.now)) }
        return true
    }

    /** Whether [x] is a source step of [e]: [e] reads [x]'s family, at a scope [e] sees. */
    private fun isSource(
        x: StepRow,
        e: StepRow,
    ): Boolean {
        if (x.planId != e.planId || x.family !in e.dependsOn || x.stepId == e.stepId) return false
        return when {
            e.unitScope == StepRow.DOCUMENT || e.unitScope.startsWith("subject:") -> true
            e.unitScope == StepRow.SECTION_PENDING -> x.unitScope == StepRow.DOCUMENT
            else -> x.unitScope == StepRow.DOCUMENT || x.unitScope == e.unitScope
        }
    }

    /**
     * PLANNING until the split completes, RUNNING while a step can still run, then COMPLETE (every step DONE or
     * SKIPPED), PARTIAL (a step FAILED, and what did not need it ran) or FAILED (the split failed: nothing could run).
     */
    fun refreshStatus(
        tx: StateTx,
        planId: String,
    ) {
        val plan = tx.plan(planId) ?: return
        val steps = tx.steps(planId)
        val failed = steps.filter { it.state == StepState.STEP_FAILED }
        // the WAITING steps a FAILED step blocks, transitively (none when nothing failed: the common case)
        val blocked = mutableSetOf<String>()
        if (failed.isNotEmpty()) {
            val byId = steps.associateBy { it.stepId }
            val readers = readersOf(steps)
            val queue = ArrayDeque(failed)
            while (queue.isNotEmpty()) {
                val x = queue.removeFirst()
                for (e in readers[x.family].orEmpty().mapNotNull { byId[it] }) {
                    if (e.state == StepState.STEP_WAITING && e.stepId !in blocked && isSource(x, e)) {
                        blocked += e.stepId
                        queue.addLast(e)
                    }
                }
            }
        }
        val progressing = steps.any { it.active || (it.state == StepState.STEP_WAITING && it.stepId !in blocked) }
        val split = steps.firstOrNull { pack.processors[it.family]?.manifest?.kind == SPLIT_KIND }
        val status =
            when {
                split?.state == StepState.STEP_FAILED -> PlanStatus.PLAN_FAILED
                progressing && plan.kind == PlanRow.KIND_DOCUMENT && split?.state != StepState.STEP_DONE ->
                    PlanStatus.PLAN_PLANNING
                progressing -> PlanStatus.PLAN_RUNNING
                failed.isNotEmpty() || blocked.isNotEmpty() -> PlanStatus.PLAN_PARTIAL
                else -> PlanStatus.PLAN_COMPLETE
            }
        if (status != plan.status) tx.putPlan(plan.copy(status = status))
    }

    /**
     * The families [p] waits for in [graph] — its `depends_on`: the sources of its `consumes` and of its `when:`, the
     * split (every step needs the unit tree), and — for an `embed` whose `engine.what` names `pages` — the
     * feed's `compile` families: a page is no registry type, so no `consumes` can name it, but the pages a document's
     * compile writes are what that embed reads.
     */
    fun dependsOn(
        graph: ProcessingGraph,
        p: ProcessorDef,
    ): List<String> {
        val fromConsumes = graph.sourcesOf(p.family).values.flatten()
        val fromWhen = graph.whenSourcesOf(p.family).values.flatten()
        val pages =
            if (p.manifest.kind == EMBED_KIND && embedsPages(p)) {
                graph.processors
                    .filter { it.manifest.kind == COMPILE_KIND && it.role != RETIRED && unitOf(it) != SUBJECT }
                    .map { it.family }
            } else {
                emptyList()
            }
        val deps = (fromConsumes + fromWhen + pages).distinct()
        val split = graph.processors.firstOrNull { it.manifest.kind == SPLIT_KIND }?.family
        return if (p.manifest.kind == SPLIT_KIND || split == null || split in deps) deps else listOf(split) + deps
    }

    private fun embedsPages(p: ProcessorDef): Boolean =
        (p.manifest.engine["what"] as? kotlinx.serialization.json.JsonArray)
            ?.any { (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "pages" } == true

    private fun unitOf(p: ProcessorDef): String = p.manifest.graph.unit

    /** A mentor or an auditor runs SHADOW: its output is read by the mentor loop, by nothing else. */
    fun visibilityOf(p: ProcessorDef): String = if (p.role in SHADOW_ROLES) SHADOW else ACTIVE

    private fun planHash(planned: List<ProcessorDef>): String =
        "sha256:" + sha256Hex(planned.joinToString("\n") { "${it.family}\t${it.versionHash}\t${unitOf(it)}" })

    companion object {
        /** The generation of registration traffic (a reprocessing job's candidate runs get their own). */
        const val LIVE_GENERATION = "g0"

        /** A generation's number (`g3` → 3); none or another form is 0, the live generation. */
        fun generationNumber(generation: String?): Long = generation.orEmpty().removePrefix("g").toLongOrNull() ?: 0L

        const val SPLIT_KIND = "split"
        const val IMPORT_KIND = "import"
        const val CHUNK_KIND = "chunk"
        const val EMBED_KIND = "embed"
        const val COMPILE_KIND = "compile"
        const val RECORD_ETL_KIND = "record-etl"
        const val CANDIDATE = "CANDIDATE"
        const val ACTIVE = "ACTIVE"
        const val SHADOW = "SHADOW"

        /** A role never planned. */
        const val RETIRED = "retired"
        private const val SECTION = "section"
        private const val SECTION_KIND = "SECTION"

        /** The kinds whose sink the warehouse does not version by run: a candidate writes only its artefact. */
        val ACTIVE_ONLY_KINDS = setOf(RECORD_ETL_KIND, "lemmatize", COMPILE_KIND)
        private const val SUBJECT = "subject"
        private val UNITS = setOf(StepRow.DOCUMENT, SECTION, SUBJECT)

        /** The roles planned SHADOW ([visibilityOf]). */
        val SHADOW_ROLES = setOf("mentor", "auditor")

        /**
         * The members of the subject plan [subjectPlan]: the newest plan (by `created_at`, ties by
         * `plan_id`) of each `document_id` among the subject's document plans in its generation, oldest first — an
         * older version's plan neither gates nor feeds the subject step. The planner's gating, its `when:` scope and
         * the work item's `unitIds` all read this one list. A withdrawn document is no member. With [locked] (the
         * subject dispatch's read of the members it sends) its status is read under `FOR KEY SHARE`
         * ([StateTx.documentWithdrawn]): the dispatch waits for a withdrawal in progress and leaves the document out,
         * and a withdrawal sees the subject run that dispatch wrote (`document/runs-in-flight`). Without it the read
         * takes no lock, so read-only transactions (the operator's job reads) can call this too.
         */
        fun membersOf(
            tx: StateTx,
            subjectPlan: PlanRow,
            locked: Boolean = false,
        ): List<PlanRow> =
            tx
                .plansOfSubject(subjectPlan.subjectId, subjectPlan.generation, PlanRow.KIND_DOCUMENT)
                .groupBy { it.documentId }
                .values
                .map { versions -> versions.maxWith(compareBy<PlanRow>({ it.createdAt }, { it.planId })) }
                .filterNot { p ->
                    if (locked) {
                        tx.documentWithdrawn(p.documentId)
                    } else {
                        tx.documentsOf(p.documentId).any { it.status == DocumentState.WITHDRAWN }
                    }
                }.sortedWith(compareBy({ it.createdAt }, { it.planId }))

        fun documentPlanId(
            documentId: String,
            version: String,
            generation: String,
        ): String = "p-" + sha256Hex("document\u0000$documentId\u0000$version\u0000$generation").take(16)

        fun subjectPlanId(
            subjectId: String,
            generation: String,
            round: Int,
        ): String = "subject:$subjectId/$generation" + if (round > 1) "/r$round" else ""

        /** `<plan>.<family>.<scope>`: `doc`, `s<unit id>`, `s*` (a pending section step) or `subj`. */
        fun stepId(
            planId: String,
            family: String,
            unitScope: String,
        ): String {
            val tag =
                when {
                    unitScope == StepRow.DOCUMENT -> "doc"
                    unitScope == StepRow.SECTION_PENDING -> "s*"
                    unitScope.startsWith("section:") -> "s" + unitScope.removePrefix("section:")
                    else -> "subj"
                }
            return "$planId.$family.$tag"
        }

        fun sha256Hex(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
