// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.corpus

import org.tatrman.docwh.store.model.MetadataValue
import java.security.MessageDigest

/**
 * Internal corpus domain records (decoupled from the proto wire types — the
 * proto is the boundary contract, these are the in-process model). Mirror
 * Mapping to/from the proto happens at the HTTP edge.
 */

enum class EmbeddingStatus { OK, PENDING }

/** A corpus node family — the unit of mart membership + citation. */
enum class NodeKind {
    SOURCE,
    UNIT,
    PAGE,
    ;

    companion object {
        /** The pre-DX name of [UNIT], kept one release. */
        @Deprecated("a part is a SECTION unit since V5", ReplaceWith("NodeKind.UNIT"))
        val PART: NodeKind = UNIT
    }
}

/**
 * `UnitKind`, stored lowercase in `units.kind`. The engine writes DOCUMENT roots and SECTION units;
 * CHUNK is legacy only (a chunk is a `Chunk` annotation) and is never created.
 */
enum class UnitKind {
    DOCUMENT,
    SECTION,
    CHUNK,
    ;

    val stored: String get() = name.lowercase()

    companion object {
        fun ofStored(s: String): UnitKind = entries.firstOrNull { it.stored == s } ?: SECTION
    }
}

data class SourceRecord(
    val id: Long,
    val assetRef: String,
    val mimeType: String,
    val title: String,
    val metadata: Map<String, MetadataValue> = emptyMap(),
    /**
     * Vestigial: the store embeds no source, so it stays as it loaded (`PENDING`). The column and
     * proto `Source.embedding_status` stay until a release drops them; a chunk's vector is the pipeline's.
     */
    val embeddingStatus: EmbeddingStatus = EmbeddingStatus.PENDING,
    val createdAt: String = "",
)

/** A node of a source's unit tree: document → section. Offsets into [contentText] are code points. */
data class UnitRecord(
    val id: Long,
    val sourceId: Long,
    val parentId: Long?,
    val idx: Int,
    val kind: UnitKind,
    val contentText: String,
    val contentLemmas: String = "",
    val contentHash: String = contentHashOf(contentText),
    val metadata: Map<String, MetadataValue> = emptyMap(),
    internal val storedWordLemmaAlignment: StoredWordLemmaAlignment? = null,
) {
    val codePointLength: Int get() = contentText.codePointCount(0, contentText.length)

    /** A private read of the already-loaded unit. Invalid or legacy values leave literal matching available. */
    val wordLemmaAlignment: WordLemmaAlignment? get() = storedWordLemmaAlignment?.forUnit(this)

    /** The v1 view of a section: a part keeps its id, order and text (deprecated readers, one release). */
    fun toPart(): PartRecord = PartRecord(id, sourceId, idx, kind.stored, contentText, metadata)
}

/**
 * The v1 part — since V5 a SECTION [UnitRecord] seen through the deprecated `RelationalPort` wrappers, so the v1
 * retrieval path (`ContextService`, `HybridFusion`, `GraphWalk`) reads section units where parts stood.
 */
data class PartRecord(
    val id: Long,
    val sourceId: Long,
    val idx: Int,
    val kind: String,
    val contentText: String,
    val metadata: Map<String, MetadataValue> = emptyMap(),
)

/**
 * A mirrored cn concept (`Concept`) — a read copy keyed by its qname (`cn.<Name>`); canon is the
 * model text. [kind] is the cn stereotype (kind · role · event · phase · quality), [snapshotId] the model snapshot
 * that last wrote the row.
 */
data class ConceptRecord(
    val qname: String,
    val kind: String,
    val labels: Map<String, String>,
    val status: ConceptStatus,
    val snapshotId: String,
)

/** `ConceptStatus` (`CONCEPT_*` on the wire): a promoted concept, or a candidate. */
enum class ConceptStatus { PROMOTED, CANDIDATE }

data class PageRecord(
    val id: Long,
    val kind: String,
    val title: String,
    val contentMd: String,
    val conceptRef: String? = null, // the metadata bridge seam — JSON blob, null at v1
    val updatedAt: String = "",
)

data class NotebookRecord(
    val id: String,
    val displayName: String,
    val ownerUserId: String,
    val visibilityRoles: List<String> = emptyList(),
    val memberCount: Long = 0,
    val createdAt: String = "",
    /** The mart's retrieval profile (V7 `retrieval_profile`): a partial JSON object, `{}` = the defaults. */
    val retrievalProfile: String = "{}",
)

/** `Span`: `[start, end)` in code points of the unit's NFC text. */
data class SpanRecord(
    val unitId: Long,
    val start: Int,
    val end: Int,
)

/** `Annotation` — immutable; whether it is visible is its run's [RunState]. */
data class AnnotationRecord(
    val id: Long,
    val unitId: Long,
    val spans: List<SpanRecord>,
    val type: String,
    val payloadJson: String,
    val producer: String,
    val producerVersion: String = "",
    val runId: String,
    val derivedFrom: List<Long> = emptyList(),
    val confidence: Double? = null,
    val createdAt: String = "",
    val supersededBy: Long? = null,
    val reusedFrom: Long? = null,
)

/** One row of the registry copy the store validates against (`AnnotationType`). */
data class AnnotationTypeRecord(
    val key: String,
    val tier: AnnotationTier,
    val schemaJson: String,
    val unitLevel: String,
    val feedsRecords: Boolean,
    val version: String,
)

enum class AnnotationTier {
    STRUCTURAL,
    MODEL,
}

/**
 * A run's visibility (`runs_visibility.visibility`). [CANDIDATE], [ACTIVE] and [SHADOW] are the wire's
 * `RunVisibility`; [SUPERSEDED] is the store's own state for a run a promotion replaced (`POST /load/supersede`) —
 * it never appears on the wire.
 */
enum class RunState {
    CANDIDATE,
    ACTIVE,
    SHADOW,
    SUPERSEDED,
}

/** The content hash of the shared fixtures (`unit.json`): `"sha256:"` + lowercase hex of the UTF-8 text. */
fun contentHashOf(text: String): String =
    "sha256:" +
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

/** A source's units in document order: depth-first from the root, siblings by `idx` then id. */
fun documentOrder(units: List<UnitRecord>): List<UnitRecord> {
    val children = units.groupBy { it.parentId }
    val ids = units.map { it.id }.toSet()
    val out = ArrayList<UnitRecord>(units.size)

    fun visit(u: UnitRecord) {
        out += u
        children[u.id].orEmpty().sortedWith(compareBy({ it.idx }, { it.id })).forEach(::visit)
    }
    // roots: no parent, or a parent outside the set (a v1 part read before its root existed)
    units
        .filter { it.parentId == null || it.parentId !in ids }
        .sortedWith(compareBy({ it.kind != UnitKind.DOCUMENT }, { it.idx }, { it.id }))
        .forEach(::visit)
    return out
}
