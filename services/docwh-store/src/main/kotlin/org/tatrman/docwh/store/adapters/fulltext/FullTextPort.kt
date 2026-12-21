// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.fulltext

import org.tatrman.docwh.store.model.MetadataValue

/**
 * The full-text plane (`units.content_tsv`, and since V7 `pages.content_tsv`). Search is ALWAYS
 * mart-scoped at the service layer: `allowedSourceIds` / `allowedPageIds` restrict hits to a notebook's member sources
 * and pages (null only for the service identity and the admin "*" scope).
 *
 * The units' index follows their language (V7): Czech over its lemmas, English stemmed, the rest as written.
 * A query matches a unit through its words as written, stemmed (English), or lemmatized ([FullTextQuery.lemmas], the
 * query's Czech base forms) — so `prodejnách` finds a unit whose lemmas hold `prodejna`.
 */
interface FullTextPort {
    /** Index a unit (the memory profile; Postgres keeps `content_tsv` by trigger, so this is a no-op there). */
    fun index(part: IndexedPart)

    /** Index a page (the memory profile; a no-op on Postgres, as [index]). */
    fun indexPage(page: IndexedPage)

    /**
     * A withdrawal: forget [partIds] and [pageIds]. Where the text index is a column of the row (Postgres), it
     * leaves with the row, and this does nothing.
     */
    fun remove(
        partIds: Collection<Long>,
        pageIds: Collection<Long>,
    )

    fun search(
        query: FullTextQuery,
        allowedSourceIds: Set<Long>?,
    ): List<FullTextHit>

    /** The pages matching [query] (title + body), restricted to [allowedPageIds] when given. */
    fun searchPages(
        query: FullTextQuery,
        allowedPageIds: Set<Long>?,
    ): List<PageTextHit>
}

data class IndexedPart(
    val partId: Long,
    val sourceId: Long,
    val contentText: String,
    val metadata: Map<String, MetadataValue> = emptyMap(),
    /** The unit's lemmas (Czech units, `/load/lemmas`); empty when it has none. */
    val contentLemmas: String = "",
)

data class IndexedPage(
    val pageId: Long,
    val title: String,
    val contentMd: String,
)

/**
 * A keyword query. [lemmas] are the query's base forms (from nlp), matched against the lemmas of Czech units. With
 * [anyTerm] a unit matching any word is a hit, ranked by how many it matches (retrieval's recall); without, every
 * word must match (the `/query` search).
 */
data class FullTextQuery(
    val text: String? = null,
    val keywords: List<String> = emptyList(),
    val metadataFilter: Map<String, MetadataValue> = emptyMap(),
    val limit: Int = 10,
    val lemmas: String? = null,
    val anyTerm: Boolean = false,
)

data class FullTextHit(
    val partId: Long,
    val sourceId: Long,
    val score: Double,
    val snippet: String,
    val metadata: Map<String, MetadataValue> = emptyMap(),
)

data class PageTextHit(
    val pageId: Long,
    val score: Double,
)
