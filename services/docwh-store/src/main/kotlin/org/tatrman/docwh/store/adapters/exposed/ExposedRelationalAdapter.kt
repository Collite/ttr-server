// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.intParam
import org.jetbrains.exposed.v1.core.notInSubQuery
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.MartListing
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.relational.PageKey
import org.tatrman.docwh.store.adapters.relational.PageSummary
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.relational.SourceKey
import org.tatrman.docwh.store.adapters.relational.UnitHead
import org.tatrman.docwh.store.adapters.relational.UnitTree
import org.tatrman.docwh.store.corpus.EmbeddingStatus
import org.tatrman.docwh.store.corpus.PageRecord
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.StoredWordLemmaAlignment
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.contentHashOf
import org.tatrman.docwh.store.corpus.documentOrder
import org.tatrman.docwh.store.model.MetadataMapSerializer
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.model.MetadataValue
import java.time.OffsetDateTime

/**
 * The live relational adapter on the single Postgres (Exposed 1.0 DSL, not ORM).
 * Runs inside the caller's [org.tatrman.docwh.store.tx.Transactor] boundary —
 * these methods assume an active transaction (the one-tx fan-out). Ids come from
 * the shared `corpus_node_id` sequence, so they are globally unique across
 * sources + units + pages (+ annotations). Integration-verified (the unit gate
 * uses the in-memory adapter).
 */
class ExposedRelationalAdapter : RelationalPort {
    override fun insertSource(source: NewSource): SourceRecord {
        val id = nextNodeId()
        val now = OffsetDateTime.now()
        Sources.insert {
            it[Sources.id] = id
            it[assetRef] = source.assetRef
            it[mimeType] = source.mimeType
            it[title] = source.title
            it[metadata] = encodeMeta(source.metadata)
            it[embeddingStatus] = source.embeddingStatus.name
            it[createdAt] = now
        }
        return SourceRecord(
            id = id,
            assetRef = source.assetRef,
            mimeType = source.mimeType,
            title = source.title,
            metadata = source.metadata,
            embeddingStatus = source.embeddingStatus,
            createdAt = now.toString(),
        )
    }

    override fun insertUnits(
        sourceId: Long,
        tree: List<NewUnit>,
    ): List<UnitRecord> {
        // the ids in one query and the rows in one batch, parent first (the parent_id foreign key)
        val ordered = UnitTree.parentFirst(tree)
        val real = ordered.map { it.localId }.zip(nextCorpusIds(ordered.size)).toMap()
        val records =
            ordered.map { nu ->
                UnitRecord(
                    id = real.getValue(nu.localId),
                    sourceId = sourceId,
                    parentId = nu.parentLocalId?.let { real.getValue(it) },
                    idx = nu.idx,
                    kind = nu.kind,
                    contentText = nu.contentText,
                    contentHash = contentHashOf(nu.contentText),
                    metadata = nu.metadata,
                )
            }
        Units.batchInsert(records, shouldReturnGeneratedValues = false) { rec ->
            this[Units.id] = rec.id
            this[Units.sourceId] = sourceId
            this[Units.parentId] = rec.parentId
            this[Units.idx] = rec.idx
            this[Units.kind] = rec.kind.stored
            this[Units.contentText] = rec.contentText
            this[Units.contentLemmas] = ""
            this[Units.contentHash] = rec.contentHash
            this[Units.metadata] = encodeMeta(rec.metadata)
        }
        val byLocal = ordered.map { it.localId }.zip(records).toMap()
        return tree.map { byLocal.getValue(it.localId) }
    }

    override fun insertPages(pages: List<NewPage>): List<PageRecord> =
        pages.map { np ->
            val id = nextNodeId()
            val now = OffsetDateTime.now()
            Pages.insert {
                it[Pages.id] = id
                it[kind] = np.kind
                it[title] = np.title
                it[contentMd] = np.contentMd
                it[conceptRef] = np.conceptRef
                it[updatedAt] = now
            }
            PageRecord(
                id = id,
                kind = np.kind,
                title = np.title,
                contentMd = np.contentMd,
                conceptRef = np.conceptRef,
                updatedAt = now.toString(),
            )
        }

    override fun pagesOfLoad(loadKey: String): List<Long> =
        PageLoads
            .selectAll()
            .where { PageLoads.loadKey eq loadKey }
            .orderBy(PageLoads.ordinal)
            .map { it[PageLoads.pageId] }

    override fun recordPageLoad(
        loadKey: String,
        ordinal: Int,
        pageId: Long,
    ) {
        PageLoads.insert {
            it[PageLoads.loadKey] = loadKey
            it[PageLoads.ordinal] = ordinal
            it[PageLoads.pageId] = pageId
        }
    }

    /** The units go first, children before roots by `parent_id`'s cascade; `sources` would cascade them too (V1). */
    override fun deleteSources(sourceIds: Collection<Long>): Int {
        updateByIds("DELETE FROM units WHERE source_id = ANY(?)", sourceIds)
        return updateByIds("DELETE FROM sources WHERE id = ANY(?)", sourceIds)
    }

    /** `page_loads.page_id` has no cascade (V10): its rows go first. */
    override fun deletePages(pageIds: Collection<Long>): Int {
        updateByIds("DELETE FROM page_loads WHERE page_id = ANY(?)", pageIds)
        return updateByIds("DELETE FROM pages WHERE id = ANY(?)", pageIds)
    }

    override fun getSource(id: Long): SourceRecord? =
        Sources
            .selectAll()
            .where { Sources.id eq id }
            .singleOrNull()
            ?.toSource()

    override fun getUnit(id: Long): UnitRecord? =
        Units
            .selectAll()
            .where { Units.id eq id }
            .singleOrNull()
            ?.toUnit()

    override fun getPage(id: Long): PageRecord? =
        Pages
            .selectAll()
            .where { Pages.id eq id }
            .singleOrNull()
            ?.toPage()

    override fun pagesByIds(ids: Collection<Long>): List<PageRecord> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            Pages
                .selectAll()
                .where { Pages.id inList ids.distinct() }
                .orderBy(Pages.id)
                .map { it.toPage() }
        }

    override fun legacyPageIdsAfter(
        afterId: Long?,
        limit: Int,
    ): List<Long> =
        Pages
            .select(Pages.id)
            .where {
                (if (afterId == null) Op.TRUE else Pages.id greater afterId) and
                    (Pages.id notInSubQuery PageLoads.select(PageLoads.pageId))
            }.orderBy(Pages.id)
            .limit(limit)
            .map { it[Pages.id] }

    override fun unitsOfSource(sourceId: Long): List<UnitRecord> =
        documentOrder(
            Units
                .selectAll()
                .where { Units.sourceId eq sourceId }
                .map { it.toUnit() },
        )

    override fun countUnitsOfSources(sourceIds: Collection<Long>): Long =
        if (sourceIds.isEmpty()) 0 else Units.selectAll().where { Units.sourceId inList sourceIds.distinct() }.count()

    override fun unitIdsOfSources(sourceIds: Collection<Long>): Set<Long> =
        if (sourceIds.isEmpty()) {
            emptySet()
        } else {
            Units
                .select(Units.id)
                .where { Units.sourceId inList sourceIds.distinct() }
                .map { it[Units.id] }
                .toSet()
        }

    override fun unitsByIds(ids: Collection<Long>): List<UnitRecord> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            Units
                .selectAll()
                .where { Units.id inList ids.distinct() }
                .map { it.toUnit() }
        }

    override fun unitsForLemmaLoad(ids: Collection<Long>): List<UnitRecord> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            Units
                .selectAll()
                .where { Units.id inList ids.distinct() }
                .orderBy(Units.id)
                .forUpdate()
                .map { it.toUnit() }
        }

    override fun unitHeads(
        ids: Collection<Long>,
        codePoints: Int,
    ): List<UnitHead> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            // left(btrim(…)) counts characters — code points in the UTF8 database — so only the head leaves the server;
            // btrim takes Kotlin's whitespace, so a head is what the memory profile's trim() and take give
            val trimmed = CustomFunction("btrim", TextColumnType(), Units.contentText, stringParam(KOTLIN_WHITESPACE))
            val head = CustomFunction("left", TextColumnType(), trimmed, intParam(codePoints))
            Units
                .select(Units.id, Units.metadata, head)
                .where { Units.id inList ids.distinct() }
                .map { row ->
                    UnitHead(
                        row[Units.id],
                        decodeMeta(row[Units.metadata])["title"].let { (it as? MetadataSingle)?.value },
                        row[head],
                    )
                }
        }

    override fun pageTitles(ids: Collection<Long>): Map<Long, String> =
        if (ids.isEmpty()) {
            emptyMap()
        } else {
            Pages
                .select(Pages.id, Pages.title)
                .where { Pages.id inList ids.distinct() }
                .associate { it[Pages.id] to it[Pages.title] }
        }

    override fun sourceTitles(ids: Collection<Long>): Map<Long, String> =
        if (ids.isEmpty()) {
            emptyMap()
        } else {
            Sources
                .select(Sources.id, Sources.title)
                .where { Sources.id inList ids.distinct() }
                .associate { it[Sources.id] to it[Sources.title] }
        }

    override fun pagesAbout(qnames: Collection<String>): List<Pair<Long, String>> {
        val wanted = qnames.distinct()
        if (wanted.isEmpty()) return emptyList()
        val sql =
            "SELECT id, concept_ref->>'metadataQname' FROM pages " +
                "WHERE concept_ref->>'metadataQname' IN (${wanted.joinToString(",") { "?" }}) ORDER BY id"
        return TransactionManager.current().exec(sql, args = wanted.map { TextColumnType() to it }) { rs ->
            val out = mutableListOf<Pair<Long, String>>()
            while (rs.next()) out += rs.getLong(1) to rs.getString(2)
            out
        } ?: emptyList()
    }

    override fun childIds(parentId: Long): List<Long> =
        Units
            .select(Units.id)
            .where { Units.parentId eq parentId }
            .orderBy(Units.idx to SortOrder.ASC, Units.id to SortOrder.ASC)
            .map { it[Units.id] }

    override fun updateLemmas(
        unitId: Long,
        contentLemmas: String,
        metadata: Map<String, MetadataValue>,
        alignment: StoredWordLemmaAlignment?,
    ) {
        val current = getUnit(unitId) ?: return
        Units.update({ Units.id eq unitId }) {
            it[Units.contentLemmas] = contentLemmas
            it[Units.metadata] = encodeMeta(current.metadata + metadata)
            it[Units.wordLemmaAlignment] = alignment?.toJson()
        }
    }

    override fun sourcesOfDocument(
        documentId: String,
        version: String?,
    ): List<SourceRecord> {
        // metadata is the MetadataValue JSON form, {"documentId": {"value": "…"}} (model/Metadata.kt)
        val versionClause = if (version == null) "" else "AND metadata->'version'->>'value' = ? "
        val sql =
            "SELECT id FROM sources WHERE metadata->'documentId'->>'value' = ? $versionClause" +
                "ORDER BY metadata->'recordedAt'->>'value' DESC NULLS LAST, id DESC"
        val args = listOfNotNull(documentId, version).map { TextColumnType() to it }
        val ids =
            TransactionManager.current().exec(sql, args = args) { rs ->
                val out = mutableListOf<Long>()
                while (rs.next()) out += rs.getLong("id")
                out
            } ?: emptyList()
        return ids.mapNotNull { getSource(it) }
    }

    override fun unitsNeedingLemmas(
        sourceIds: Set<Long>?,
        unlabeled: Boolean,
        limit: Int,
        redoExceptRun: String?,
    ): List<UnitRecord> {
        if (sourceIds != null && sourceIds.isEmpty()) return emptyList()
        val lang = "metadata -> 'lang' ->> 'value'"
        val langFilter = if (unlabeled) "($lang = 'cs' OR $lang IS NULL)" else "$lang = 'cs'"
        val sourceFilter = sourceIds?.let { "AND source_id IN (${it.joinToString(",")})" }.orEmpty()
        val lemmaFilter =
            if (redoExceptRun == null) {
                "content_lemmas = '' AND metadata -> 'lemmaRunId' IS NULL"
            } else {
                "(metadata -> 'lemmaRunId' ->> 'value') IS DISTINCT FROM ?"
            }
        val ids =
            TransactionManager.current().exec(
                "SELECT id FROM units WHERE kind <> '${UnitKind.DOCUMENT.stored}' AND content_text <> '' " +
                    "AND $lemmaFilter AND $langFilter $sourceFilter ORDER BY id LIMIT $limit",
                args = listOfNotNull(redoExceptRun).map { TextColumnType() to it },
            ) { rs ->
                val out = mutableListOf<Long>()
                while (rs.next()) out += rs.getLong(1)
                out
            } ?: emptyList()
        return unitsByIds(ids).sortedBy { it.id }
    }

    /*
     * The mart listings: the mart's members through `notebook_members`' primary key (notebook_id, node_kind,
     * node_id), each joined to its row by the row's primary key, sorted and cut in the database — no new index. The
     * order is MartListing's: titles `COLLATE "C"` (code point order over UTF-8, whatever the database's locale), a
     * page's kind by its PageKind rank. The keyset is one row comparison; the rows are then read by id.
     */
    override fun pagesOfMart(
        notebookId: String,
        kind: String?,
        after: PageKey?,
        limit: Int,
    ): List<PageSummary> {
        val rank =
            "CASE p.kind " +
                MartListing.PAGE_KINDS.withIndex().joinToString(" ") { (i, k) -> "WHEN '$k' THEN $i" } +
                " ELSE ${MartListing.PAGE_KINDS.size} END"
        val sql =
            "SELECT p.id FROM notebook_members m JOIN pages p ON p.id = m.node_id " +
                "WHERE m.notebook_id = ? AND m.node_kind = 'page'" +
                (if (kind == null) "" else " AND p.kind = ?") +
                (if (after == null) "" else " AND ($rank, p.title COLLATE \"C\", p.id) > (?, ? COLLATE \"C\", ?)") +
                " ORDER BY $rank, p.title COLLATE \"C\", p.id LIMIT ?"
        val args =
            buildList {
                add(TextColumnType() to notebookId)
                kind?.let { add(TextColumnType() to it) }
                after?.let {
                    add(IntegerColumnType() to MartListing.kindRank(it.kind))
                    add(TextColumnType() to it.title)
                    add(LongColumnType() to it.id)
                }
                add(IntegerColumnType() to limit)
            }
        val ids = idsOf(sql, args)
        if (ids.isEmpty()) return emptyList()
        val rows =
            Pages
                .select(Pages.id, Pages.kind, Pages.title, Pages.conceptRef, Pages.updatedAt)
                .where { Pages.id inList ids }
                .associate {
                    it[Pages.id] to
                        PageSummary(
                            it[Pages.id],
                            it[Pages.kind],
                            it[Pages.title],
                            it[Pages.conceptRef],
                            it[Pages.updatedAt].toString(),
                        )
                }
        return ids.mapNotNull { rows[it] }
    }

    override fun sourcesOfMart(
        notebookId: String,
        after: SourceKey?,
        limit: Int,
    ): List<SourceRecord> {
        val sql =
            "SELECT s.id FROM notebook_members m JOIN sources s ON s.id = m.node_id " +
                "WHERE m.notebook_id = ? AND m.node_kind = 'source'" +
                (if (after == null) "" else " AND (s.title COLLATE \"C\", s.id) > (? COLLATE \"C\", ?)") +
                " ORDER BY s.title COLLATE \"C\", s.id LIMIT ?"
        val args =
            buildList {
                add(TextColumnType() to notebookId)
                after?.let {
                    add(TextColumnType() to it.title)
                    add(LongColumnType() to it.id)
                }
                add(IntegerColumnType() to limit)
            }
        val ids = idsOf(sql, args)
        if (ids.isEmpty()) return emptyList()
        val rows =
            Sources
                .selectAll()
                .where { Sources.id inList ids }
                .associate { it[Sources.id] to it.toSource() }
        return ids.mapNotNull { rows[it] }
    }

    private fun idsOf(
        sql: String,
        args: List<Pair<org.jetbrains.exposed.v1.core.IColumnType<*>, Any?>>,
    ): List<Long> =
        TransactionManager.current().exec(sql, args = args) { rs ->
            val out = mutableListOf<Long>()
            while (rs.next()) out += rs.getLong(1)
            out
        } ?: emptyList()

    // ── helpers ──────────────────────────────────────────────────────────────
    private fun nextNodeId(): Long =
        TransactionManager.current().exec("SELECT nextval('corpus_node_id') AS id") { rs ->
            rs.next()
            rs.getLong("id")
        } ?: error("corpus_node_id sequence returned no value")

    private fun encodeMeta(m: Map<String, MetadataValue>): String = Json.encodeToString(MetadataMapSerializer, m)

    private fun decodeMeta(s: String?): Map<String, MetadataValue> =
        if (s.isNullOrBlank()) emptyMap() else Json.decodeFromString(MetadataMapSerializer, s)

    private fun ResultRow.toSource() =
        SourceRecord(
            id = this[Sources.id],
            assetRef = this[Sources.assetRef],
            mimeType = this[Sources.mimeType],
            title = this[Sources.title],
            metadata = decodeMeta(this[Sources.metadata]),
            embeddingStatus =
                runCatching {
                    EmbeddingStatus.valueOf(this[Sources.embeddingStatus])
                }.getOrDefault(EmbeddingStatus.PENDING),
            createdAt = this[Sources.createdAt].toString(),
        )

    private fun ResultRow.toUnit() =
        UnitRecord(
            id = this[Units.id],
            sourceId = this[Units.sourceId],
            parentId = this[Units.parentId],
            idx = this[Units.idx],
            kind = UnitKind.ofStored(this[Units.kind]),
            contentText = this[Units.contentText],
            contentLemmas = this[Units.contentLemmas],
            contentHash = this[Units.contentHash],
            metadata = decodeMeta(this[Units.metadata]),
            storedWordLemmaAlignment = StoredWordLemmaAlignment.fromJson(this[Units.wordLemmaAlignment]),
        )

    private fun ResultRow.toPage() =
        PageRecord(
            id = this[Pages.id],
            kind = this[Pages.kind],
            title = this[Pages.title],
            contentMd = this[Pages.contentMd],
            conceptRef = this[Pages.conceptRef],
            updatedAt = this[Pages.updatedAt].toString(),
        )
}

/** Every character Kotlin's `trim()` removes (`Char.isWhitespace`; none lies outside the BMP) — `unitHeads`' `btrim`. */
private val KOTLIN_WHITESPACE: String = (0..0xFFFF).map(Int::toChar).filter(Char::isWhitespace).joinToString("")
