// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.fulltext

import org.tatrman.docwh.store.model.MetadataList
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.model.MetadataValue
import org.tatrman.docwh.store.tx.SnapshotStore

/**
 * In-memory full-text plane — the wired adapter for the memory profile and the
 * service-spec fake. Approximates `ts_rank_cd` with a token-overlap score (the
 * share of distinct query tokens present in the unit), which is monotone enough
 * to prove ranking + mart-scoping; a unit's tokens are its text's and its lemmas',
 * a query's its words' and its lemmas'. It always matches any term ([FullTextQuery.anyTerm]
 * is the postgres adapter's) and stems nothing: English stemming is the postgres profile's.
 */
class InMemoryFullTextAdapter :
    FullTextPort,
    SnapshotStore {
    private val index = linkedMapOf<Long, IndexedPart>()
    private val pages = linkedMapOf<Long, IndexedPage>()

    override fun index(part: IndexedPart) {
        index[part.partId] = part
    }

    override fun indexPage(page: IndexedPage) {
        pages[page.pageId] = page
    }

    override fun remove(
        partIds: Collection<Long>,
        pageIds: Collection<Long>,
    ) {
        partIds.forEach { index.remove(it) }
        pageIds.forEach { pages.remove(it) }
    }

    override fun searchPages(
        query: FullTextQuery,
        allowedPageIds: Set<Long>?,
    ): List<PageTextHit> {
        val queryTokens = queryTokens(query)
        if (queryTokens.isEmpty()) return emptyList()
        return pages.values
            .asSequence()
            .filter { allowedPageIds == null || it.pageId in allowedPageIds }
            .map { page ->
                val tokens = (tokenize(page.title) + tokenize(page.contentMd)).toSet()
                page to queryTokens.count { it in tokens }
            }.filter { (_, overlap) -> overlap > 0 }
            .sortedWith(compareByDescending<Pair<IndexedPage, Int>> { it.second }.thenBy { it.first.pageId })
            .take(query.limit.coerceAtLeast(1))
            .map { (page, overlap) -> PageTextHit(page.pageId, overlap.toDouble() / queryTokens.size) }
            .toList()
    }

    private fun queryTokens(query: FullTextQuery): Set<String> =
        (tokenize(query.text ?: "") + query.keywords.flatMap { tokenize(it) } + tokenize(query.lemmas ?: "")).toSet()

    override fun search(
        query: FullTextQuery,
        allowedSourceIds: Set<Long>?,
    ): List<FullTextHit> {
        val queryTokens = queryTokens(query)
        return index.values
            .asSequence()
            .filter { allowedSourceIds == null || it.sourceId in allowedSourceIds }
            .filter { matchesMetadata(it.metadata, query.metadataFilter) }
            .map { part ->
                val partTokens = (tokenize(part.contentText) + tokenize(part.contentLemmas)).toSet()
                val overlap = if (queryTokens.isEmpty()) 0 else queryTokens.count { it in partTokens }
                part to overlap
            }
            // An empty query (no text, no keywords) lists the mart; a non-empty
            // query keeps only parts that match at least one token.
            .filter { (_, overlap) -> queryTokens.isEmpty() || overlap > 0 }
            .sortedWith(compareByDescending<Pair<IndexedPart, Int>> { it.second }.thenBy { it.first.partId })
            .take(query.limit.coerceAtLeast(1))
            .map { (part, overlap) ->
                val denom = queryTokens.size.coerceAtLeast(1)
                FullTextHit(
                    partId = part.partId,
                    sourceId = part.sourceId,
                    score = overlap.toDouble() / denom,
                    snippet = part.contentText.take(200),
                    metadata = part.metadata,
                )
            }.toList()
    }

    override fun snapshot(): () -> Unit {
        val copy = LinkedHashMap(index)
        val pageCopy = LinkedHashMap(pages)
        return {
            index.clear()
            index.putAll(copy)
            pages.clear()
            pages.putAll(pageCopy)
        }
    }

    private fun tokenize(s: String): List<String> =
        s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }

    private fun matchesMetadata(
        meta: Map<String, MetadataValue>,
        filter: Map<String, MetadataValue>,
    ): Boolean =
        filter.all { (k, want) ->
            val have = meta[k] ?: return@all false
            valuesOf(have).any { it in valuesOf(want) }
        }

    private fun valuesOf(v: MetadataValue): Set<String> =
        when (v) {
            is MetadataSingle -> setOf(v.value)
            is MetadataList -> v.values.toSet()
        }
}
