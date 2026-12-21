// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.relational

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.docwh.store.corpus.PageRecord
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.StoredWordLemmaAlignment
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.documentOrder
import org.tatrman.docwh.store.model.MetadataList
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.model.MetadataValue
import org.tatrman.docwh.store.tx.SnapshotStore
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory relational plane. The wired adapter for the single-PG-not-yet-live
 * profile (the default runs in-process; the Exposed/PG adapter is integration-verified
 * and switched in at deploy), and the test fake the service specs exercise.
 *
 * The shared [ids] mirror the `corpus_node_id` sequence — one counter across
 * sources + units + pages (+ annotations, which take theirs from it too), so node
 * ids are globally unique. Implements [SnapshotStore] so the one-tx rollback
 * invariant is provable with fakes.
 *
 * The mart listings ([pagesOfMart], [sourcesOfMart]) read membership from [notebooks] — the Postgres adapter joins
 * `notebook_members`; here the notebooks plane is a separate store, so it is handed in. Without one, a listing throws.
 */
class InMemoryRelationalAdapter(
    val ids: AtomicLong = AtomicLong(0),
    private val notebooks: NotebookPort? = null,
) : RelationalPort,
    SnapshotStore {
    private val sources = linkedMapOf<Long, SourceRecord>()
    private val units = linkedMapOf<Long, UnitRecord>()
    private val pages = linkedMapOf<Long, PageRecord>()

    override fun insertSource(source: NewSource): SourceRecord {
        val id = ids.incrementAndGet()
        val rec =
            SourceRecord(
                id = id,
                assetRef = source.assetRef,
                mimeType = source.mimeType,
                title = source.title,
                metadata = source.metadata,
                embeddingStatus = source.embeddingStatus,
            )
        sources[id] = rec
        return rec
    }

    override fun insertUnits(
        sourceId: Long,
        tree: List<NewUnit>,
    ): List<UnitRecord> {
        val real = HashMap<Long, Long>()
        val byLocal = HashMap<Long, UnitRecord>()
        for (nu in UnitTree.parentFirst(tree)) {
            val id = ids.incrementAndGet()
            real[nu.localId] = id
            val rec =
                UnitRecord(
                    id = id,
                    sourceId = sourceId,
                    parentId = nu.parentLocalId?.let { real.getValue(it) },
                    idx = nu.idx,
                    kind = nu.kind,
                    contentText = nu.contentText,
                    metadata = nu.metadata,
                )
            units[id] = rec
            byLocal[nu.localId] = rec
        }
        return tree.map { byLocal.getValue(it.localId) }
    }

    override fun insertPages(pages: List<NewPage>): List<PageRecord> =
        pages.map { np ->
            val id = ids.incrementAndGet()
            val rec =
                PageRecord(
                    id = id,
                    kind = np.kind,
                    title = np.title,
                    contentMd = np.contentMd,
                    conceptRef = np.conceptRef,
                )
            this.pages[id] = rec
            rec
        }

    private val pageLoads = linkedMapOf<Pair<String, Int>, Long>()

    override fun pagesOfLoad(loadKey: String): List<Long> =
        pageLoads.entries
            .filter { it.key.first == loadKey }
            .sortedBy { it.key.second }
            .map { it.value }

    override fun recordPageLoad(
        loadKey: String,
        ordinal: Int,
        pageId: Long,
    ) {
        pageLoads.putIfAbsent(loadKey to ordinal, pageId)
    }

    override fun getSource(id: Long): SourceRecord? = sources[id]

    override fun deleteSources(sourceIds: Collection<Long>): Int {
        val gone = sourceIds.toSet()
        units.values.removeIf { it.sourceId in gone }
        return gone.count { sources.remove(it) != null }
    }

    override fun deletePages(pageIds: Collection<Long>): Int {
        val gone = pageIds.toSet()
        pageLoads.values.removeIf { it in gone }
        return gone.count { pages.remove(it) != null }
    }

    override fun getUnit(id: Long): UnitRecord? = units[id]

    override fun getPage(id: Long): PageRecord? = pages[id]

    override fun pagesByIds(ids: Collection<Long>): List<PageRecord> = ids.distinct().sorted().mapNotNull { pages[it] }

    override fun legacyPageIdsAfter(
        afterId: Long?,
        limit: Int,
    ): List<Long> {
        val loaded = pageLoads.values.toSet()
        return pages.keys
            .filter { (afterId == null || it > afterId) && it !in loaded }
            .sorted()
            .take(limit)
    }

    override fun unitsOfSource(sourceId: Long): List<UnitRecord> =
        documentOrder(units.values.filter { it.sourceId == sourceId })

    override fun unitsByIds(ids: Collection<Long>): List<UnitRecord> = ids.mapNotNull { units[it] }

    override fun unitIdsOfSources(sourceIds: Collection<Long>): Set<Long> =
        sourceIds.toSet().let { wanted ->
            units.values
                .filter { it.sourceId in wanted }
                .map { it.id }
                .toSet()
        }

    override fun unitHeads(
        ids: Collection<Long>,
        codePoints: Int,
    ): List<UnitHead> =
        ids.distinct().mapNotNull { units[it] }.map { u ->
            val text = u.contentText.trim()
            UnitHead(
                u.id,
                (u.metadata["title"] as? MetadataSingle)?.value,
                if (text.codePointCount(0, text.length) <= codePoints) {
                    text
                } else {
                    text.substring(0, text.offsetByCodePoints(0, codePoints))
                },
            )
        }

    override fun pageTitles(ids: Collection<Long>): Map<Long, String> =
        ids.mapNotNull { pages[it] }.associate { it.id to it.title }

    override fun sourceTitles(ids: Collection<Long>): Map<Long, String> =
        ids.mapNotNull { sources[it] }.associate { it.id to it.title }

    override fun pagesAbout(qnames: Collection<String>): List<Pair<Long, String>> {
        val wanted = qnames.toSet()
        return pages.values.mapNotNull { p ->
            val qname =
                p.conceptRef?.let { json ->
                    ((Json.parseToJsonElement(json) as? JsonObject)?.get("metadataQname") as? JsonPrimitive)?.content
                }
            qname?.takeIf { it in wanted }?.let { p.id to it }
        }
    }

    override fun childIds(parentId: Long): List<Long> =
        units.values
            .filter { it.parentId == parentId }
            .sortedWith(compareBy({ it.idx }, { it.id }))
            .map { it.id }

    override fun updateLemmas(
        unitId: Long,
        contentLemmas: String,
        metadata: Map<String, MetadataValue>,
        alignment: StoredWordLemmaAlignment?,
    ) {
        units[unitId]?.let { unit ->
            units[unitId] =
                unit.copy(
                    contentLemmas = contentLemmas,
                    metadata = unit.metadata + metadata,
                    storedWordLemmaAlignment = alignment,
                )
        }
    }

    override fun sourcesOfDocument(
        documentId: String,
        version: String?,
    ): List<SourceRecord> =
        sources.values
            .filter { single(it.metadata["documentId"]) == documentId }
            .filter { version == null || single(it.metadata["version"]) == version }
            .sortedWith(
                compareByDescending<SourceRecord> {
                    single(
                        it.metadata["recordedAt"],
                    ) ?: ""
                }.thenByDescending { it.id },
            )

    override fun unitsNeedingLemmas(
        sourceIds: Set<Long>?,
        unlabeled: Boolean,
        limit: Int,
        redoExceptRun: String?,
    ): List<UnitRecord> =
        units.values
            .asSequence()
            .filter { it.kind != UnitKind.DOCUMENT && it.contentText.isNotEmpty() }
            .filter {
                if (redoExceptRun == null) {
                    it.contentLemmas.isEmpty() && "lemmaRunId" !in it.metadata
                } else {
                    (it.metadata["lemmaRunId"] as? MetadataSingle)?.value != redoExceptRun
                }
            }.filter { sourceIds == null || it.sourceId in sourceIds }
            .filter {
                when (val lang = (it.metadata["lang"] as? MetadataSingle)?.value) {
                    null -> unlabeled
                    else -> lang == "cs"
                }
            }.sortedBy { it.id }
            .take(limit)
            .toList()

    override fun pagesOfMart(
        notebookId: String,
        kind: String?,
        after: PageKey?,
        limit: Int,
    ): List<PageSummary> {
        val members = membership().memberPageIds(notebookId)
        return members
            .mapNotNull { pages[it] }
            .filter { kind == null || it.kind == kind }
            .map { PageKey(it.kind, it.title, it.id) to it }
            .filter { (key, _) -> after == null || MartListing.pageOrder.compare(key, after) > 0 }
            .sortedWith(compareBy(MartListing.pageOrder) { it.first })
            .take(limit)
            .map { (_, p) -> PageSummary(p.id, p.kind, p.title, p.conceptRef, p.updatedAt) }
    }

    override fun sourcesOfMart(
        notebookId: String,
        after: SourceKey?,
        limit: Int,
    ): List<SourceRecord> {
        val members = membership().memberSourceIds(notebookId)
        return members
            .mapNotNull { sources[it] }
            .map { SourceKey(it.title, it.id) to it }
            .filter { (key, _) -> after == null || MartListing.sourceOrder.compare(key, after) > 0 }
            .sortedWith(compareBy(MartListing.sourceOrder) { it.first })
            .take(limit)
            .map { it.second }
    }

    private fun membership(): NotebookPort =
        checkNotNull(notebooks) { "the in-memory relational plane was wired without its notebooks plane" }

    override fun snapshot(): () -> Unit {
        val s = LinkedHashMap(sources)
        val u = LinkedHashMap(units)
        val g = LinkedHashMap(pages)
        // The key's rows roll back with its pages — a kept row answered the repeat page ids
        // that existed nowhere
        val l = LinkedHashMap(pageLoads)
        return {
            sources.clear()
            sources.putAll(s)
            units.clear()
            units.putAll(u)
            pages.clear()
            pages.putAll(g)
            pageLoads.clear()
            pageLoads.putAll(l)
        }
    }

    private fun single(v: MetadataValue?): String? =
        when (v) {
            is MetadataSingle -> v.value
            is MetadataList -> v.values.firstOrNull()
            null -> null
        }
}
