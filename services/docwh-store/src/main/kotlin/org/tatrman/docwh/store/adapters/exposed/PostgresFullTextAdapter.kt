// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tatrman.docwh.store.adapters.fulltext.FullTextHit
import org.tatrman.docwh.store.adapters.fulltext.FullTextPort
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.fulltext.IndexedPage
import org.tatrman.docwh.store.adapters.fulltext.IndexedPart
import org.tatrman.docwh.store.adapters.fulltext.PageTextHit

/**
 * The live full-text plane on Postgres. Indexing is FREE here — the V7/V8 triggers
 * maintain `units.content_tsv` (by language: Czech over its text and its lemmas, English stemmed, the rest `simple`) and
 * `pages.content_tsv` on every write — so [index] and [indexPage] are no-ops in the PG profile (the fan-out still
 * calls them; the in-memory profile needs them).
 *
 * A query is the OR of three tsqueries, so it meets each unit in the form it was indexed in: the words `simple`
 * (as written), the words `english` (stemmed), and the query's lemmas `simple` (Czech base forms). Each is a
 * `plainto_tsquery` — every word must match — or, with [FullTextQuery.anyTerm], the same lexemes OR-ed (retrieval's
 * recall: a question rarely holds every word of the section it should find). Ranked by `ts_rank_cd`, restricted to
 * the mart. Integration-verified.
 *
 * The mart-scope id filters are inlined (server-controlled Longs, never user input); the query text and lemmas are
 * bound. Metadata filtering is the in-memory profile's at v1 (text-only).
 */
class PostgresFullTextAdapter : FullTextPort {
    override fun index(part: IndexedPart) {
        // No-op: `units.content_tsv` is maintained by the V7 BEFORE-trigger.
    }

    /** The tsv columns of `units` and `pages` leave with their rows. */
    override fun remove(
        partIds: Collection<Long>,
        pageIds: Collection<Long>,
    ) = Unit

    override fun indexPage(page: IndexedPage) {
        // No-op: `pages.content_tsv` is maintained by the V7 BEFORE-trigger.
    }

    override fun search(
        query: FullTextQuery,
        allowedSourceIds: Set<Long>?,
    ): List<FullTextHit> {
        if (allowedSourceIds != null && allowedSourceIds.isEmpty()) return emptyList()
        val (tsquery, args) = tsquery(query) ?: return emptyList()
        val sourceFilter =
            if (allowedSourceIds == null) "" else "AND p.source_id IN (${allowedSourceIds.joinToString(",")})"
        val sql =
            "SELECT p.id AS id, p.source_id AS source_id, " +
                "ts_rank_cd(p.content_tsv, q) AS score, left(p.content_text, 200) AS snippet " +
                "FROM units p, ($tsquery) AS t(q) " +
                "WHERE p.content_tsv @@ q $sourceFilter " +
                "ORDER BY score DESC, p.id ASC LIMIT ${query.limit.coerceAtLeast(1)}"
        return TransactionManager.current().exec(sql, args = args.map { TextColumnType() to it }) { rs ->
            val hits = mutableListOf<FullTextHit>()
            while (rs.next()) {
                hits +=
                    FullTextHit(
                        partId = rs.getLong("id"),
                        sourceId = rs.getLong("source_id"),
                        score = rs.getDouble("score"),
                        snippet = rs.getString("snippet") ?: "",
                    )
            }
            hits.toList()
        } ?: emptyList()
    }

    override fun searchPages(
        query: FullTextQuery,
        allowedPageIds: Set<Long>?,
    ): List<PageTextHit> {
        if (allowedPageIds != null && allowedPageIds.isEmpty()) return emptyList()
        val (tsquery, args) = tsquery(query) ?: return emptyList()
        val pageFilter = if (allowedPageIds == null) "" else "AND p.id IN (${allowedPageIds.joinToString(",")})"
        val sql =
            "SELECT p.id AS id, ts_rank_cd(p.content_tsv, q) AS score " +
                "FROM pages p, ($tsquery) AS t(q) " +
                "WHERE p.content_tsv @@ q $pageFilter " +
                "ORDER BY score DESC, p.id ASC LIMIT ${query.limit.coerceAtLeast(1)}"
        return TransactionManager.current().exec(sql, args = args.map { TextColumnType() to it }) { rs ->
            val hits = mutableListOf<PageTextHit>()
            while (rs.next()) hits += PageTextHit(rs.getLong("id"), rs.getDouble("score"))
            hits.toList()
        } ?: emptyList()
    }

    /** `SELECT <the OR of the three tsqueries>` and its bound values; null for a query with no words. */
    private fun tsquery(query: FullTextQuery): Pair<String, List<String>>? {
        val text = (listOfNotNull(query.text) + query.keywords).joinToString(" ").trim()
        if (text.isBlank()) return null
        val lemmas = query.lemmas?.trim().orEmpty()

        fun one(config: String) =
            if (query.anyTerm) {
                "replace(plainto_tsquery('$config', ?)::text, '&', '|')::tsquery"
            } else {
                "plainto_tsquery('$config', ?)"
            }
        val parts =
            listOf(one("simple"), one("english")) + listOfNotNull(lemmas.ifEmpty { null }?.let { one("simple") })
        val args = listOf(text, text) + listOfNotNull(lemmas.ifEmpty { null })
        return "SELECT ${parts.joinToString(" || ")}" to args
    }
}
