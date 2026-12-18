// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.adapters.fulltext.FullTextPort
import org.tatrman.docwh.store.adapters.fulltext.IndexedPage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.tx.Transactor

/** A page to load + its provenance/edges (mirrors the LoadApi `LoadPagesRequest`). */
data class PageLoad(
    val localId: Int,
    val kind: String,
    val title: String,
    val contentMd: String,
    val derivedFromParts: List<Long>,
    val conceptRef: ConceptRefInput? = null,
)

data class ConceptRefInput(
    val entityType: String,
    val entityId: String,
    val displayLabel: String,
    val metadataQname: String = "",
)

/** A link from a page of the load to another of it, or ([toPageId]) to a page already in the corpus. */
data class LinkLoad(
    val fromLocalId: Int,
    val toLocalId: Int,
    val edgeKind: String,
    val toPageId: Long? = null,
)

/**
 * The LoadApi page write (`LoadPagesRequest`) — docwh-pipeline-only, the
 * pipeline compile step's warehouse landing. In ONE transaction: insert the LLM-authored
 * pages, write `DERIVED_FROM` provenance (page → source parts), the page↔page
 * content edges, and the mart membership. The pages join the wiki-graph so
 * graph-primary retrieval can lead with them.
 *
 * A page whose `conceptRef.metadataQname` names a mirrored concept is `ABOUT` it
 * (the qname is now filled); a qname the mirror does not hold
 * gets no edge, never an invented node.
 *
 * With a load key the write is **idempotent by the key alone**: the pages are recorded with
 * the key in the same transaction (`page_loads`, in load order), and a key that has recorded pages writes nothing again
 * — it is answered the page ids of its first load, whatever it drafts now. docwh-pipeline keys by the compile step, so a
 * step writes its pages once, whatever its attempt (R4). The repeat is a redelivered or retried compile that called the
 * LLM again: a SUMMARY's title or an ungrounded draft's wiki-local entity id can come back worded differently, and must
 * not become a second page. The first load wrote its edges and membership in the same transaction, so nothing is left
 * to write. The answer can therefore differ in length from the repeat's drafts, and a repeat with no pages (its drafts
 * merged into the first load's own pages) is answered them too.
 */
class PageLoadService(
    private val relational: RelationalPort,
    private val graph: GraphPort,
    private val notebooks: NotebookPort,
    private val transactor: Transactor,
    private val concepts: ConceptPort,
    /** The memory profile's page index (`searchPages`); Postgres indexes pages by trigger (V7), so null is fine there. */
    private val fullText: FullTextPort? = null,
) {
    fun loadPages(
        notebookId: String,
        pages: List<PageLoad>,
        links: List<LinkLoad>,
        loadKey: String? = null,
    ): List<Long> {
        val key = loadKey?.takeIf { it.isNotBlank() }
        if (pages.isEmpty() && key == null) return emptyList()
        // a keyed load with no pages only reads the key's pages — every ACTIVE compile asks it
        // first, and in the memory profile `inTransaction` copies every store
        if (pages.isEmpty()) return transactor.read { relational.pagesOfLoad(key!!) }
        return transactor.inTransaction {
            val earlier = key?.let { relational.pagesOfLoad(it) }.orEmpty()
            if (earlier.isNotEmpty() || pages.isEmpty()) return@inTransaction earlier
            val inserted =
                relational.insertPages(
                    pages.map { p ->
                        NewPage(
                            kind = p.kind,
                            title = p.title,
                            contentMd = p.contentMd,
                            conceptRef =
                                p.conceptRef?.let {
                                    encodeConceptRef(it)
                                },
                        )
                    },
                )
            inserted.forEach { fullText?.indexPage(IndexedPage(it.id, it.title, it.contentMd)) }
            val ids = inserted.map { it.id }
            key?.let { k -> ids.forEachIndexed { i, id -> relational.recordPageLoad(k, i, id) } }
            val localToId = pages.mapIndexed { i, p -> p.localId to ids[i] }.toMap()
            val about = pages.mapNotNull { p -> p.conceptRef?.metadataQname?.takeIf { it.isNotBlank() } }
            // a refresh adding one of these concepts either commits before `existing` or sees these pages (R1)
            if (about.isNotEmpty()) concepts.lockMirror(exclusive = false)
            val mirrored = concepts.existing(about)

            pages.forEachIndexed { i, p ->
                val pageId = ids[i]
                val pageNode = GraphNodeRef("page", pageId)
                graph.upsertNode(pageNode)
                p.derivedFromParts.forEach { partId ->
                    graph.relate(pageNode, GraphNodeRef(GraphNodeRef.UNIT, partId), GraphEdgeKind.DERIVED_FROM)
                }
                notebooks.addMember(notebookId, NodeKind.PAGE, pageId)
                p.conceptRef?.metadataQname?.takeIf { it in mirrored }?.let {
                    graph.relate(pageNode, GraphNodeRef.concept(it), GraphEdgeKind.ABOUT)
                }
            }

            links.forEach { l ->
                val from = localToId[l.fromLocalId]
                // a page already in the corpus is linked only when it exists (the compile's cross-document CONTRADICTS)
                val to =
                    if (l.toPageId !=
                        null
                    ) {
                        l.toPageId.takeIf { relational.getPage(it) != null }
                    } else {
                        localToId[l.toLocalId]
                    }
                if (from != null && to != null) {
                    graph.relate(
                        GraphNodeRef("page", from),
                        GraphNodeRef("page", to),
                        GraphEdgeKind.pageLink(l.edgeKind),
                    )
                }
            }
            ids
        }
    }

    private fun encodeConceptRef(ref: ConceptRefInput): String =
        Json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("entityType", JsonPrimitive(ref.entityType))
                put("entityId", JsonPrimitive(ref.entityId))
                put("displayLabel", JsonPrimitive(ref.displayLabel))
                put("metadataQname", JsonPrimitive(ref.metadataQname))
            },
        )
}
