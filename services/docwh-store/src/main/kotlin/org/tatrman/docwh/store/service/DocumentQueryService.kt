// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.tatrman.docwh.store.adapters.fulltext.FullTextPort
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.PageRecord
import org.tatrman.docwh.store.corpus.PartRecord
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.model.MetadataValue
import org.tatrman.docwh.store.retrieval.QueryLemmas
import org.tatrman.docwh.store.retrieval.QueryLemmatizer
import org.tatrman.docwh.store.tx.Transactor

data class QuerySpec(
    val notebookId: String,
    val text: String? = null,
    val keywords: List<String> = emptyList(),
    val metadataFilter: Map<String, MetadataValue> = emptyMap(),
    val limit: Int = DEFAULT_LIMIT,
) {
    companion object {
        const val DEFAULT_LIMIT = 10
        const val ADMIN_SCOPE = "*"
    }
}

data class QueryHit(
    val id: Long,
    val kind: String,
    val score: Double,
    val snippet: String,
    val metadata: Map<String, MetadataValue> = emptyMap(),
)

/**
 * `getById` + the mart-scoped keyword/metadata `query`. Every
 * query is scoped to `notebook_id`: there is NO un-scoped search at v1. The scope
 * resolves to the mart's member source ids; the admin `"*"` scope alone may
 * search the whole corpus (null filter). A query against a non-existent,
 * non-admin mart yields no hits (the mart simply contains nothing visible).
 *
 * The text is searched as written and, through nlp when configured, lemmatized: every word
 * must match in one of the two, so `prodejnách` finds a Czech unit by its lemma `prodejna` and `prodejně` by its text.
 * Without nlp the as-written branch answers alone. The lemmas are asked outside the read transaction.
 */
class DocumentQueryService(
    private val relational: RelationalPort,
    private val fullText: FullTextPort,
    private val notebooks: NotebookPort,
    private val transactor: Transactor,
    lemmatizer: QueryLemmatizer? = null,
    meters: MeterRegistry = SimpleMeterRegistry(),
) {
    private val lemmas = QueryLemmas(lemmatizer, meters)

    fun getSource(id: Long): SourceRecord? = transactor.read { relational.getSource(id) }

    /**
     * Defence-in-depth for the RLS edge: confirm a source belongs to the scoped
     * mart before returning it. The edge already authorized the caller for
     * `notebookId`; this stops a source id from another mart being read by id.
     * Admin scope `"*"` sees the whole corpus.
     */
    fun sourceInNotebook(
        notebookId: String,
        sourceId: Long,
    ): Boolean =
        notebookId == QuerySpec.ADMIN_SCOPE || transactor.read { sourceId in notebooks.memberSourceIds(notebookId) }

    @Suppress("DEPRECATION") // the v1 `parts` of GET /sources/{id}, kept one release beside `units`
    fun getSourceParts(id: Long): List<PartRecord> = transactor.read { relational.partsOfSource(id) }

    fun getSourceUnits(id: Long): List<UnitRecord> = transactor.read { relational.unitsOfSource(id) }

    @Suppress("DEPRECATION")
    fun getPart(id: Long): PartRecord? = transactor.read { relational.getPart(id) }

    fun getPage(id: Long): PageRecord? = transactor.read { relational.getPage(id) }

    suspend fun query(spec: QuerySpec): List<QueryHit> {
        val lemmas = spec.text?.takeIf { it.isNotBlank() }?.let { lemmas.of(it) }
        return transactor.read { queryInTx(spec, lemmas) }
    }

    private fun queryInTx(
        spec: QuerySpec,
        lemmas: String?,
    ): List<QueryHit> {
        val allowedSourceIds: Set<Long>? =
            if (spec.notebookId == QuerySpec.ADMIN_SCOPE) {
                null // admin: whole corpus
            } else {
                notebooks.memberSourceIds(spec.notebookId)
            }
        // A non-admin mart with no members can match nothing — short-circuit.
        if (allowedSourceIds != null && allowedSourceIds.isEmpty()) return emptyList()

        return fullText
            .search(
                FullTextQuery(
                    text = spec.text,
                    keywords = spec.keywords,
                    metadataFilter = spec.metadataFilter,
                    limit = spec.limit,
                    lemmas = lemmas,
                ),
                allowedSourceIds,
            ).map {
                QueryHit(
                    id = it.partId,
                    kind = "part",
                    score = it.score,
                    snippet = it.snippet,
                    metadata = it.metadata,
                )
            }
    }
}
