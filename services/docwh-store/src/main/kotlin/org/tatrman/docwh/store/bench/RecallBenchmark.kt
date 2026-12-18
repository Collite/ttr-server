// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.bench

import org.tatrman.docwh.store.retrieval.ConceptSignal
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.service.ContextQuery
import org.tatrman.docwh.store.service.ContextService

/**
 * A retrieval question with its golden answer (the pack's `golden/<release>/queries.yaml`): the [mart] it is asked in,
 * the golden section ids that answer it ([expectUnits], `g:<doc>:s<n>`), and the concepts a resolver would hand
 * `getContext` ([concepts]).
 */
data class RecallQuery(
    val id: String,
    val text: String,
    val mart: String,
    val expectUnits: List<String>,
    val concepts: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
)

/** One question's answer: the golden section of each result, in rank order (null = a page or an unknown unit). */
data class QueryOutcome(
    val query: RecallQuery,
    val retrieved: List<String?>,
) {
    /** The share of the expected sections among the results. */
    val recall: Double get() = query.expectUnits.count { it in retrieved }.toDouble() / query.expectUnits.size

    /** 1 / the rank of the first result that is an expected section; 0 when none is. */
    val reciprocalRank: Double
        get() {
            val first = retrieved.indexOfFirst { it in query.expectUnits }
            return if (first < 0) 0.0 else 1.0 / (first + 1)
        }
}

/** An arm's numbers: recall@k and MRR over the questions, and each question's outcome. */
data class ArmReport(
    val arm: String,
    val k: Int,
    val outcomes: List<QueryOutcome>,
) {
    val recallAtK: Double get() = outcomes.map { it.recall }.average()
    val mrr: Double get() = outcomes.map { it.reciprocalRank }.average()

    /** Recall@k over the questions tagged [tag] (`concept-walk`, `colloquial`); NaN when none is. */
    fun recallOf(tag: String): Double = outcomes.filter { tag in it.query.tags }.map { it.recall }.average()
}

/**
 * The retrieval benchmark's recall arms (the RAG profile has its own arm):
 * run a pack's questions through `getContext` and score the first [k] distinct sections (and pages) against the golden
 * sections — recall@k and MRR. The questions ask with `parentReturn` (one chunk per section, the best, before the top
 * k), so a second chunk of a section already ranked takes no slot: scored at section
 * grain, a chunk-grain arm would otherwise spend slots a section-grain arm (v1) does not.
 * [RetrievalBenchmark] keeps the per-plane candidates and latency. An arm is a store
 * loaded one way (v1 sections + legacy chunks; the RAG profile's chunks; those plus the golden mentions and the
 * mirror) and the optional concept signals supplied for its questions.
 */
class RecallBenchmark(
    private val k: Int = 8,
) {
    suspend fun run(
        arm: String,
        context: ContextService,
        queries: List<RecallQuery>,
        goldIdOf: (Long) -> String?,
        signalOf: ((ContextQuery) -> ConceptSignal)? = null,
    ): ArmReport =
        ArmReport(
            arm,
            k,
            queries.map { q ->
                val query =
                    ContextQuery(
                        q.mart,
                        q.text,
                        conceptIds = q.concepts,
                        profile = ProfileOverrides(parentReturn = true, k = k),
                    )
                val result =
                    context.getContext(query.copy(conceptIds = emptyList(), conceptSignal = signalOf?.invoke(query)))
                QueryOutcome(q, result.chunks.take(k).map { if (it.pageId != null) null else goldIdOf(it.unitId) })
            },
        )

    companion object {
        /** The arms side by side: recall@k, MRR, and recall@k on the concept-walk and colloquial questions. */
        fun table(reports: List<ArmReport>): String {
            val header = "| arm | recall@${reports.firstOrNull()?.k ?: 8} | MRR | concept-walk | colloquial |"
            val rows =
                reports.map { r ->
                    "| ${r.arm} | ${"%.3f".format(r.recallAtK)} | ${"%.3f".format(r.mrr)} | " +
                        "${"%.3f".format(r.recallOf("concept-walk"))} | ${"%.3f".format(r.recallOf("colloquial"))} |"
                }
            return (listOf(header, "|---|---|---|---|---|") + rows).joinToString("\n")
        }
    }
}
