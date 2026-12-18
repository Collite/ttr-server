// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.adapters.fulltext.FullTextHit
import org.tatrman.docwh.store.adapters.fulltext.FullTextPort
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.fulltext.PageTextHit
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.tx.Transactor

/** The keyword hits on units and on pages. */
data class KeywordHits(
    val units: List<FullTextHit>,
    val pages: List<PageTextHit>,
    val queryAlignment: WordLemmaAlignment? = null,
) {
    companion object {
        val NONE = KeywordHits(emptyList(), emptyList())
    }
}

data class QueryLemmaResult(
    val raw: String? = null,
    val alignment: WordLemmaAlignment? = null,
)

/**
 * The query's base forms, for matching the lemmas of Czech units: nlp's `BatchLemmatize` in production.
 * Best-effort — null when nlp is not configured or does not answer in time.
 */
fun interface QueryLemmatizer {
    suspend fun lemmas(text: String): String?

    suspend fun forMatches(text: String): QueryLemmaResult = QueryLemmaResult(lemmas(text))
}

/**
 * A question's lemmas for a search, counted: [LOOKUPS] tagged `result` = `ok`, `unavailable` (nlp
 * failed, timed out or gave nothing) or `unconfigured` (no nlp). Without lemmas a search runs as written only, so a
 * down nlp shows on the counter — logged at DEBUG only, as it would otherwise log every question.
 */
class QueryLemmas(
    private val lemmatizer: QueryLemmatizer?,
    private val meters: MeterRegistry = SimpleMeterRegistry(),
) {
    private val log = LoggerFactory.getLogger(QueryLemmas::class.java)

    suspend fun of(text: String): String? = lookup { QueryLemmaResult(it.lemmas(text)) }.raw

    suspend fun forMatches(text: String): QueryLemmaResult = lookup { it.forMatches(text) }

    private suspend fun lookup(fetch: suspend (QueryLemmatizer) -> QueryLemmaResult): QueryLemmaResult {
        if (lemmatizer == null) {
            count("unconfigured")
            return QueryLemmaResult()
        }
        val result =
            try {
                fetch(lemmatizer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.debug("query lemmas unavailable, matching words as written only: {}", e.message)
                QueryLemmaResult()
            }
        count(if (result.raw == null) "unavailable" else "ok")
        return result
    }

    private fun count(result: String) {
        meters.counter(LOOKUPS, "result", result).increment()
    }

    companion object {
        /** Lemma lookups for a search, tagged `result` = `ok` | `unavailable` | `unconfigured`. */
        const val LOOKUPS = "docwh.store.retrieval.query.lemmas"
    }
}

/**
 * The keyword recall plane (tsvector): units and — when the profile includes them — pages, matched by any of the
 * question's words (as written, stemmed for English units, or lemmatized for Czech ones). Always mart-scoped. The
 * lemmas are asked outside the transaction; only the searches read the store.
 */
class KeywordRecall(
    private val fullText: FullTextPort,
    private val transactor: Transactor,
    lemmatizer: QueryLemmatizer? = null,
    meters: MeterRegistry = SimpleMeterRegistry(),
) {
    private val lemmas = QueryLemmas(lemmatizer, meters)

    suspend fun recall(
        text: String,
        k: Int,
        allowedSourceIds: Set<Long>?,
        allowedPageIds: Set<Long>?,
        includePages: Boolean,
        includeAlignment: Boolean = false,
    ): KeywordHits {
        if (text.isBlank()) return KeywordHits.NONE
        val result = if (includeAlignment) lemmas.forMatches(text) else QueryLemmaResult(lemmas.of(text))
        val query = FullTextQuery(text = text, limit = k, lemmas = result.raw, anyTerm = true)
        return transactor.read {
            KeywordHits(
                fullText.search(query, allowedSourceIds),
                if (includePages) fullText.searchPages(query, allowedPageIds) else emptyList(),
                result.alignment,
            )
        }
    }
}
