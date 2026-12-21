// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.relational

import org.tatrman.docwh.store.corpus.EmbeddingStatus
import org.tatrman.docwh.store.corpus.PageRecord
import org.tatrman.docwh.store.corpus.PartRecord
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.StoredWordLemmaAlignment
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.model.MetadataValue

/**
 * The relational plane (sources / units / pages). The only writer
 * of corpus node rows; ids are DB-generated and GLOBALLY UNIQUE across the
 * families (one shared sequence, which annotations share too).
 * A source holds a unit tree instead of a flat part list.
 *
 * Writes happen inside the caller's [org.tatrman.docwh.store.tx.Transactor]
 * boundary (the one-tx fan-out); these methods do not open their own transaction.
 */
interface RelationalPort {
    fun insertSource(source: NewSource): SourceRecord

    /**
     * Insert a source's unit tree. Each [NewUnit] names its parent by local id; the adapter inserts parents first and
     * returns the records in INPUT order. The tree's shape is the caller's to check ([UnitTree.check]).
     */
    fun insertUnits(
        sourceId: Long,
        tree: List<NewUnit>,
    ): List<UnitRecord>

    fun insertPages(pages: List<NewPage>): List<PageRecord>

    /**
     * The pages the `/load/pages` load keyed [loadKey] wrote, in the order it wrote them
     * (`page_loads`).
     */
    fun pagesOfLoad(loadKey: String): List<Long>

    /** Records that the load keyed [loadKey] wrote [pageId] as its [ordinal]-th page, in the transaction that wrote it. */
    fun recordPageLoad(
        loadKey: String,
        ordinal: Int,
        pageId: Long,
    )

    fun getSource(id: Long): SourceRecord?

    /**
     * A withdrawal: delete [sourceIds] and every unit of their trees. Nothing else goes here: the caller removes
     * the units' annotations, vectors, members and graph nodes first ([org.tatrman.docwh.store.service.WithdrawService]).
     * Answers how many sources went.
     */
    fun deleteSources(sourceIds: Collection<Long>): Int

    /** A withdrawal: delete [pageIds] with their `page_loads` rows; answers how many pages went. */
    fun deletePages(pageIds: Collection<Long>): Int

    fun getUnit(id: Long): UnitRecord?

    fun getPage(id: Long): PageRecord?

    /** The pages with these ids (unknown ids are absent), by id. */
    fun pagesByIds(ids: Collection<Long>): List<PageRecord>

    /**
     * Up to [limit] ids after [afterId], ascending, of the pages no keyed `/load/pages` load wrote (none in `page_loads`)
     * — the legacy page backfill's worklist. A page docwh-pipeline's compile wrote is embedded by its `embed` step and
     * by nothing else: the pipeline keys every page load by its compile step since 0.11.8.
     */
    fun legacyPageIdsAfter(
        afterId: Long?,
        limit: Int,
    ): List<Long>

    /** A source's units in document order ([org.tatrman.docwh.store.corpus.documentOrder]). */
    fun unitsOfSource(sourceId: Long): List<UnitRecord>

    /** The units with these ids (unknown ids are absent). */
    fun unitsByIds(ids: Collection<Long>): List<UnitRecord>

    /** The rows the lemma transaction may replace. The database adapter locks them in id order. */
    fun unitsForLemmaLoad(ids: Collection<Long>): List<UnitRecord> = unitsByIds(ids)

    /** The ids of every unit of these sources — a mart's units, for a mart-scoped graph walk; no text read. */
    fun unitIdsOfSources(sourceIds: Collection<Long>): Set<Long>

    /** How many units these sources hold — [unitIdsOfSources]' size, counted without reading the ids. */
    fun countUnitsOfSources(sourceIds: Collection<Long>): Long = unitIdsOfSources(sourceIds).size.toLong()

    /**
     * What a listing titles units by (`POST /traverse`): each unit's metadata `title` and the first [codePoints] code
     * points of its text with the whitespace Kotlin's `trim()` removes cut from both ends first — so a text led by
     * blank lines heads with its words. Only the head leaves the store, never the whole text.
     * Unknown ids are absent.
     */
    fun unitHeads(
        ids: Collection<Long>,
        codePoints: Int,
    ): List<UnitHead>

    /** The titles of the pages with these ids (unknown ids are absent) — one read, no content. */
    fun pageTitles(ids: Collection<Long>): Map<Long, String>

    /** The titles of the sources with these ids (unknown ids are absent) — one read. */
    fun sourceTitles(ids: Collection<Long>): Map<Long, String>

    /** The pages whose `conceptRef.metadataQname` is one of [qnames], as (page id, qname) — the mirror's late `ABOUT`. */
    fun pagesAbout(qnames: Collection<String>): List<Pair<Long, String>>

    /** The ids of [parentId]'s children in document order (`idx`, then id) — no text read. */
    fun childIds(parentId: Long): List<Long>

    /** `POST /load/lemmas` — a unit's lemmatized text and the metadata keys merged with it (`lemmatizer`, `lang`). */
    fun updateLemmas(
        unitId: Long,
        contentLemmas: String,
        metadata: Map<String, MetadataValue>,
        alignment: StoredWordLemmaAlignment? = null,
    )

    /**
     * Sources whose metadata `documentId` (and `version`, when given) match — newest `recordedAt` first, then newest
     * id (the pipeline's `diff` finds a document's previous version with it; its `split` writes the keys).
     */
    fun sourcesOfDocument(
        documentId: String,
        version: String?,
    ): List<SourceRecord>

    /**
     * Units awaiting lemmas — the `POST /admin/backfillLemmas` worklist: not a DOCUMENT root, some text, no
     * lemmas, never lemmatized (no `lemmaRunId`), and Czech (`lang` = `cs`) — or, with [unlabeled], without a `lang` —
     * in [sourceIds] when given; by id, at most [limit].
     *
     * With [redoExceptRun] (`relemmatize`), the units that already have lemmas are taken too — every unit but those
     * whose `lemmaRunId` is that run, so a run redoes each unit once and a paged backfill moves on.
     */
    fun unitsNeedingLemmas(
        sourceIds: Set<Long>?,
        unlabeled: Boolean,
        limit: Int,
        redoExceptRun: String? = null,
    ): List<UnitRecord>

    /**
     * Up to [limit] of the mart [notebookId]'s pages (its PAGE memberships), of [kind] when given,
     * after [after], in [MartListing.pageOrder]: kind rank · title by code point · id. No content is read.
     */
    fun pagesOfMart(
        notebookId: String,
        kind: String?,
        after: PageKey?,
        limit: Int,
    ): List<PageSummary>

    /**
     * Up to [limit] of the mart [notebookId]'s sources (its SOURCE memberships), after [after], in
     * [MartListing.sourceOrder]: title by code point · id. No unit is read.
     */
    fun sourcesOfMart(
        notebookId: String,
        after: SourceKey?,
        limit: Int,
    ): List<SourceRecord>

    /** v1: a section (or legacy chunk) unit seen as a part; the DOCUMENT root is no part. One release, then gone. */
    @Deprecated("read units: getUnit", ReplaceWith("getUnit(id)"))
    fun getPart(id: Long): PartRecord? = getUnit(id)?.takeIf { it.kind != UnitKind.DOCUMENT }?.toPart()

    /** v1: a source's sections in document order, seen as parts. One release, then gone. */
    @Deprecated("read units: unitsOfSource", ReplaceWith("unitsOfSource(sourceId)"))
    fun partsOfSource(sourceId: Long): List<PartRecord> =
        unitsOfSource(sourceId).filter { it.kind != UnitKind.DOCUMENT }.map { it.toPart() }
}

/**
 * A unit as a listing titles it ([RelationalPort.unitHeads]): its metadata `title`, if a single value, and the start of
 * its trimmed text.
 */
data class UnitHead(
    val id: Long,
    val title: String?,
    val textHead: String,
)

/** A page as a listing shows it ([RelationalPort.pagesOfMart]): no content, no provenance. */
data class PageSummary(
    val id: Long,
    val kind: String,
    val title: String,
    val conceptRef: String?,
    val updatedAt: String,
)

/** Where a page listing resumes: after the page with this stored kind, title and id. */
data class PageKey(
    val kind: String,
    val title: String,
    val id: Long,
)

/** Where a source listing resumes: after the source with this title and id. */
data class SourceKey(
    val title: String,
    val id: Long,
)

/**
 * The two mart listings' order, the same on both adapters. A page's kind ranks in the proto `PageKind` order
 * (ENTITY, CONCEPT, SUMMARY, OVERVIEW; a kind outside them last); titles compare by code point, which is Postgres'
 * `COLLATE "C"` over UTF-8 — never the database's locale.
 */
object MartListing {
    val PAGE_KINDS: List<String> = listOf("ENTITY", "CONCEPT", "SUMMARY", "OVERVIEW")

    fun kindRank(kind: String): Int = PAGE_KINDS.indexOf(kind).let { if (it < 0) PAGE_KINDS.size else it }

    /** Strings by code point (UTF-16 order differs from it past the BMP). */
    val byCodePoint: Comparator<String> =
        Comparator { a, b ->
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val ca = a.codePointAt(i)
                val cb = b.codePointAt(j)
                if (ca != cb) return@Comparator ca.compareTo(cb)
                i += Character.charCount(ca)
                j += Character.charCount(cb)
            }
            (a.length - i).compareTo(b.length - j)
        }

    val pageOrder: Comparator<PageKey> =
        compareBy<PageKey> { kindRank(it.kind) }.thenBy(byCodePoint) { it.title }.thenBy { it.id }

    val sourceOrder: Comparator<SourceKey> = compareBy(byCodePoint) { it: SourceKey -> it.title }.thenBy { it.id }
}

data class NewSource(
    val assetRef: String = "",
    val mimeType: String = "",
    val title: String = "",
    val metadata: Map<String, MetadataValue> = emptyMap(),
    val embeddingStatus: EmbeddingStatus = EmbeddingStatus.PENDING,
)

/**
 * A unit to insert: [localId] is the caller's (negative) id, [parentLocalId] its parent's — null only for the
 * DOCUMENT root. [contentText] is NFC already; the adapter stores its [org.tatrman.docwh.store.corpus.contentHashOf].
 */
data class NewUnit(
    val localId: Long,
    val parentLocalId: Long?,
    val idx: Int,
    val kind: UnitKind,
    val contentText: String,
    val metadata: Map<String, MetadataValue> = emptyMap(),
)

data class NewPage(
    val kind: String,
    val title: String,
    val contentMd: String,
    val conceptRef: String? = null,
)

/** The shape rules of a unit tree on load, shared by both adapters' callers. */
object UnitTree {
    /**
     * Why [tree] is not a loadable unit tree, or null when it is: local ids negative and unique; exactly one DOCUMENT
     * root and it has no parent; every other unit names a parent in the tree; no CHUNK units; no cycle;
     * `idx >= 0`.
     */
    fun check(tree: List<NewUnit>): String? {
        if (tree.isEmpty()) return "no units"
        val ids = tree.map { it.localId }
        if (ids.any { it >= 0 }) return "local unit ids must be negative"
        if (ids.toSet().size != ids.size) return "local unit ids repeat"
        val roots = tree.filter { it.kind == UnitKind.DOCUMENT }
        if (roots.size != 1) return "a tree has exactly one DOCUMENT unit, found ${roots.size}"
        if (roots.single().parentLocalId != null) return "the DOCUMENT unit has no parent"
        tree.firstOrNull { it.kind == UnitKind.CHUNK }?.let {
            return "unit ${it.localId}: CHUNK units are legacy; a chunk is a Chunk annotation"
        }
        tree.firstOrNull { it.idx < 0 }?.let { return "unit ${it.localId}: idx < 0" }
        val byId = tree.associateBy { it.localId }
        for (u in tree) {
            if (u.kind == UnitKind.DOCUMENT) continue
            if (u.parentLocalId == null || u.parentLocalId !in byId) return "unit ${u.localId}: parent not in the tree"
        }
        // every chain reaches the root (no cycle)
        for (u in tree) {
            var cur: NewUnit? = u
            var steps = 0
            while (cur != null && cur.kind != UnitKind.DOCUMENT) {
                if (++steps > tree.size) return "unit ${u.localId}: its parents form a cycle"
                cur = byId[cur.parentLocalId]
            }
        }
        return null
    }

    /** [tree] with every parent before its children (stable otherwise). */
    fun parentFirst(tree: List<NewUnit>): List<NewUnit> {
        val placed = LinkedHashSet<Long>()
        val out = ArrayList<NewUnit>(tree.size)
        var rest = tree
        while (rest.isNotEmpty()) {
            val (ready, waiting) = rest.partition { it.parentLocalId == null || it.parentLocalId in placed }
            require(ready.isNotEmpty()) { "unit tree has a parent outside it or a cycle" }
            ready.forEach {
                placed += it.localId
                out += it
            }
            rest = waiting
        }
        return out
    }
}
