// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.DocumentState
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.StepState

/** What a reprocessing request narrows its affected set to (`ReprocessRequest.scope_json`); empty = everything. */
data class ReprocessScope(
    val feed: String? = null,
    val documentIds: Set<String> = emptySet(),
    val subjectIds: Set<String> = emptySet(),
) {
    fun admits(d: DocumentState): Boolean =
        (feed == null || d.feed == feed) &&
            (documentIds.isEmpty() || d.documentId in documentIds) &&
            (subjectIds.isEmpty() || d.subjectId in subjectIds)
}

/** One affected document and the steps of the change's families its current plans hold (the cost estimate's count). */
class AffectedDocument(
    val document: DocumentState,
    val steps: List<StepRow>,
)

/**
 * The affected set (`runs/AffectedSets.kt`): a change of one family re-runs that
 * family and every family that reads its output, transitively — the planner's own dependency rule
 * ([Planner.dependsOn]: `consumes` with its producer selectors, `when:`, the split, an embed's pages) over every feed of
 * the pack. A `Chunk[chunk-recursive]` consumer follows `chunk-recursive`, not `chunk-sentence`; a family whose output
 * nothing declares it reads (`lemmatize` → `content_lemmas`, a column) affects itself only. A mentor or an auditor
 * supplies nobody, so it only ever follows.
 *
 * The documents are the **newest registered version** of each document ([newestVersions]; an older version
 * neither gates nor feeds, and a withdrawn document is left out) whose current plan — or its subject's current plan
 * ([currentSubjectPlan]) — holds a step of one of the families; for a detected change only those whose step of a changed family is not at the
 * pack's version hash and visibility yet ([isStale]). When a subject-level family follows, every member of an affected
 * subject is affected too: the generation's subject plan consolidates over its own members only, so it must see all of
 * them.
 */
class AffectedSets(
    private val pack: Pack,
    private val planner: Planner,
) {
    /** [family] first, then every family that follows from it, in the feeds' topological order. */
    fun familiesTransitive(family: String): List<String> = familiesTransitive(listOf(family))

    /** [roots] first, then every family that follows from any of them, in the feeds' topological order. */
    fun familiesTransitive(roots: List<String>): List<String> {
        val out = LinkedHashSet(roots)
        var grew = true
        while (grew) {
            grew = false
            for (g in pack.feeds.values) {
                for (p in g.processors) {
                    if (p.role == RETIRED || p.family in out) continue
                    if (planner.dependsOn(g, p).any { it in out }) {
                        out += p.family
                        grew = true
                    }
                }
            }
        }
        return roots.distinct() + order().filter { it in out && it !in roots }
    }

    /** Every family of the pack's feeds, in their topological order. */
    fun order(): List<String> =
        pack.feeds.values
            .flatMap { g -> g.processors.map { it.family } }
            .distinct()

    /**
     * Whether the current step [s] is not what the pack runs now: another version hash or
     * visibility. CANDIDATE reads as ACTIVE: in a current plan it is a promoted candidate's step that skipped and
     * replaced nothing, so no pair flipped it. The split never is (the unit tree belongs to the document
     * version, so a split change applies to new registrations only), nor a retired family.
     */
    fun isStale(s: StepRow): Boolean {
        val def = pack.processors[s.family] ?: return false
        if (def.role == RETIRED || def.manifest.kind == Planner.SPLIT_KIND) return false
        val visibility = if (s.visibility == Planner.CANDIDATE) Planner.ACTIVE else s.visibility
        return s.versionHash != def.versionHash || visibility != planner.visibilityOf(def)
    }

    /**
     * Whether [d]'s current plan has split: its split DONE and its source loaded. A generation is planned from the live
     * unit tree, so a document without one is refused `reprocess/not-split` ([Planner.planGeneration]); detection skips
     * it, else every boot would open one more job that closes empty.
     */
    fun hasSplit(
        tx: StateTx,
        d: DocumentState,
    ): Boolean =
        tx.plan(d.planId)?.sourceId != null &&
            tx.steps(d.planId).any {
                it.unitScope == StepRow.DOCUMENT &&
                    it.state == StepState.STEP_DONE &&
                    pack.processors[it.family]?.manifest?.kind == Planner.SPLIT_KIND
            }

    /** The steps of [d]'s current plan and of its subject's current plan ([subjects] memoizes the latter per subject). */
    fun currentSteps(
        tx: StateTx,
        d: DocumentState,
        subjects: MutableMap<String, List<StepRow>> = HashMap(),
    ): List<StepRow> =
        tx.steps(d.planId) +
            if (d.subjectId.isEmpty()) {
                emptyList()
            } else {
                subjects.getOrPut(d.subjectId) {
                    currentSubjectPlan(tx, d.subjectId)?.let { tx.steps(it.planId) }.orEmpty()
                }
            }

    /** The documents a change of [families] (a [familiesTransitive] list) affects, within [scope]. */
    fun documents(
        tx: StateTx,
        families: List<String>,
        scope: ReprocessScope = ReprocessScope(),
        staleOf: Set<String>? = null,
    ): List<AffectedDocument> {
        val wanted = families.toSet()
        val subjectLevel =
            families.filter {
                pack.processors[it]
                    ?.manifest
                    ?.graph
                    ?.unit == SUBJECT
            }
        val newest = newestVersions(tx.documents())
        val stepsOf = HashMap<String, List<StepRow>>()
        val subjects = HashMap<String, List<StepRow>>()

        fun stepsOf(d: DocumentState): List<StepRow> =
            stepsOf.getOrPut(d.planId) {
                if (subjectLevel.isEmpty() && staleOf == null) {
                    tx.steps(d.planId).filter { it.family in wanted }
                } else {
                    currentSteps(tx, d, subjects).filter { it.family in wanted }
                }
            }

        fun hit(d: DocumentState): Boolean {
            val steps = stepsOf(d)
            return if (staleOf == null) steps.isNotEmpty() else steps.any { it.family in staleOf && isStale(it) }
        }
        // a detected change skips a document that has not split; an explicit Reprocess names it skipped
        val hit = newest.filter { scope.admits(it) && (staleOf == null || hasSplit(tx, it)) && hit(it) }.toMutableList()
        if (subjectLevel.isNotEmpty()) {
            val subjects = hit.map { it.subjectId }.filter { it.isNotEmpty() }.toSet()
            hit += newest.filter { it.subjectId in subjects && it !in hit }
        }
        // a subject plan's steps count once per subject (on its first member), the cost estimate's rule
        val counted = mutableSetOf<String>()
        return hit.sortedBy { it.documentId }.map { d ->
            AffectedDocument(d, stepsOf(d).filter { counted.add(it.stepId) })
        }
    }

    /**
     * The subject's current plan: the newest round, of the live generation or of a job's generation other than
     * [except], with an answered ACTIVE step — a promoted generation's round, or the live one.
     */
    fun currentSubjectPlan(
        tx: StateTx,
        subjectId: String,
        except: String? = null,
    ): PlanRow? =
        (listOf(Planner.LIVE_GENERATION) + tx.jobs(JOBS).map { it.generation })
            .filter { it.isNotEmpty() && it != except } // an ESTIMATED job has no generation yet
            .distinct()
            .flatMap { tx.plansOfSubject(subjectId, it, PlanRow.KIND_SUBJECT) }
            .filter { p ->
                tx.steps(p.planId).any { it.state == StepState.STEP_DONE && it.visibility == Planner.ACTIVE }
            }.maxByOrNull { it.createdAt }

    companion object {
        private const val RETIRED = "retired"
        private const val SUBJECT = "subject"
        private const val JOBS = 1000

        /**
         * The newest registered version of each document (`registered_at`, ties by version): what an affected
         * set and a detected change read — an older version neither gates nor feeds. A withdrawn document is left
         * out: nothing is planned for it, so its steps stay at their old versions and would be detected at every start.
         */
        fun newestVersions(docs: List<DocumentState>): List<DocumentState> =
            docs
                .groupBy { it.documentId }
                .values
                .filter { versions -> versions.none { it.status == DocumentState.WITHDRAWN } }
                .map { versions -> versions.maxWith(compareBy({ it.registeredAt }, { it.version })) }
    }
}
