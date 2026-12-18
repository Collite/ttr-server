// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import org.tatrman.docwh.store.retrieval.ConceptSignal
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.SignalCorroboration
import org.tatrman.docwh.store.retrieval.SignalNode
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import org.tatrman.docwh.store.corpus.NotebookRecord
import org.tatrman.docwh.store.corpus.PartRecord
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.model.MetadataList
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.model.MetadataValue
import org.tatrman.docwh.store.service.MartReading
import org.tatrman.docwh.store.service.QueryHit

/**
 * REST DTOs for the corpus surface. JSON mirrors of the proto
 * (camelCase); the proto remains the source of truth
 * and CI tests the REST shapes against it. `metadataJson` rides as a JSON
 * string (the metadata map is parsed via `parseMetadataJson`).
 */

@Serializable
data class NotebookCreateRequest(
    val displayName: String,
    val ownerUserId: String? = null,
    val visibilityRoles: List<String> = emptyList(),
    // Optional explicit id (ops/admin curation + docwh-pipeline feed marts). Server
    // assigns a UUID when absent.
    val id: String? = null,
    /** The mart's retrieval profile; absent = the defaults. */
    val retrievalProfile: ProfileOverrides? = null,
)

/**
 * proto `Notebook`. The walk fields — [nodeCount], [graphHops], [includePages], [conceptFloor] — on
 * `GET /notebooks/{id}?reading=walk` and each mart of `GET /notebooks`; absent otherwise, and when a mart's reading
 * cannot be computed (an older client ignores them either way).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class NotebookDto(
    val id: String,
    val displayName: String,
    val ownerUserId: String,
    val visibilityRoles: List<String>,
    val memberCount: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val nodeCount: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val graphHops: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val includePages: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val conceptFloor: Double? = null,
)

@Serializable
data class QueryRequest(
    val notebookId: String,
    val text: String? = null,
    val keywords: List<String> = emptyList(),
    val metadataJson: String? = null,
    val limit: Int = 10,
)

@Serializable
data class HitDto(
    val id: Long,
    val kind: String,
    val score: Double,
    val snippet: String,
    val metadata: Map<String, List<String>> = emptyMap(),
)

@Serializable
data class PartDto(
    val id: Long,
    val sourceId: Long,
    val idx: Int,
    val kind: String,
    val contentText: String,
)

@Serializable
data class SourceDto(
    val id: Long,
    val assetRef: String,
    val mimeType: String,
    val title: String,
    val embeddingStatus: String,
    val parts: List<PartDto> = emptyList(),
    val units: List<TreeUnitDto> = emptyList(), // proto `UnitSummary`, text included (the v2 tree, beside `parts`)
)

@Serializable
data class ErrorDto(
    val error: String,
    val detail: String? = null,
)

/**
 * The `/load/pages` answer: the page ids in draft order — for a load key that loaded before, its first load's
 *.
 * Its request is store.proto's `LoadPagesRequest`.
 */
@Serializable
data class LoadPagesResponse(
    val pageIds: List<Long>,
)

@Serializable
data class ContextRequestDto(
    val notebookId: String,
    val query: String,
    /** v1's top-level dials: the call's `profile.k`/`profile.graphHops` when the profile does not set them. */
    val k: Int? = null,
    val graphHops: Int? = null,
    val vectorBoost: Boolean = true,
    /** Seeds at Concept nodes — resolved by the caller (lexicon → concept ids). */
    val conceptIds: List<String> = emptyList(),
    /** Pages answer as well as chunks; absent = the profile's (default true). */
    val includePages: Boolean? = null,
    /** The call's retrieval-profile overrides. */
    val profile: ProfileOverrides? = null,
    /**
     * The concept plane, computed by the caller — when present it is the concept
     * plane of fusion and [conceptIds] seed nothing; its nodes outside the mart are dropped.
     */
    val conceptSignal: ConceptSignalDto? = null,
)

/** proto `ConceptSignal`: [nodes] seed candidates, [corroboration] only boosts what recall found. */
@Serializable
data class ConceptSignalDto(
    val nodes: List<SignalNodeDto> = emptyList(),
    val corroboration: List<SignalCorroborationDto> = emptyList(),
)

/**
 * proto `ConceptSignal.Node`: a unit or page ([kind] `unit` | `page`), its concept [score], its least hop count. Every
 * field defaults to proto3's zero value, which a proto-JSON printer omits: an omitted score is 0.0, an
 * omitted kind or distance reaches the store's check and is refused with its slug.
 */
@Serializable
data class SignalNodeDto(
    val kind: String = "",
    val id: Long = 0,
    val score: Double = 0.0,
    val distance: Int = 0,
)

/** proto `ConceptSignal.Corroboration`: a unit or page a hub concept reaches, and its boost; proto3 zero defaults. */
@Serializable
data class SignalCorroborationDto(
    val kind: String = "",
    val id: Long = 0,
    val score: Double = 0.0,
)

internal fun ConceptSignalDto.toSignal() =
    ConceptSignal(
        nodes.map { SignalNode(it.kind, it.id, it.score, it.distance) },
        corroboration.map { SignalCorroboration(it.kind, it.id, it.score) },
    )

@Serializable
data class FindSimilarRequestDto(
    val notebookId: String,
    val query: String,
    val k: Int? = null,
    /** `chunk` | `page`; empty = both. */
    val nodeKinds: List<String> = emptyList(),
)

@Serializable
data class CitationDto(
    val sourceId: Long,
    /** = [unitId], the v1 name — one release. */
    val partId: Long,
    val pageId: Long? = null,
    val title: String,
    val locator: String,
    val sourceRef: String,
    val unitId: Long = partId,
)

@Serializable
data class ContextMatchDto(
    val unitId: Long,
    val start: Int,
    val end: Int,
    val term: String,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class ContextChunkDto(
    /** = [unitId], the v1 name — one release. */
    val partId: Long,
    val sourceId: Long,
    val pageId: Long? = null,
    val text: String,
    val score: Double,
    val lead: String,
    val citation: CitationDto,
    val unitId: Long = partId,
    /** The `Chunk` annotation (absent for a page). */
    val chunkId: Long? = null,
    /** Where the chunk sits in its unit's text (code points); with `parentReturn`, where it sits in [text]. */
    val span: SpanDto? = null,
    val mentionIds: List<Long> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val matches: List<ContextMatchDto>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val matchKind: String? = null,
)

@Serializable
data class ContextResponseDto(
    val chunks: List<ContextChunkDto>,
    val grounded: Boolean,
    /**
     * Field 99: e.g. `retrieval/concept-plane-off`. Absent from the JSON when none, even under
     * `encodeDefaults` (Ktor's default `Json`), so an answer without messages is byte for byte the answer before the messages field was added.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val messages: List<ResponseMessageDto> = emptyList(),
)

internal fun NotebookRecord.toDto() = NotebookDto(id, displayName, ownerUserId, visibilityRoles, memberCount)

internal fun MartReading.toDto() =
    record.toDto().copy(
        nodeCount = nodeCount,
        graphHops = graphHops,
        includePages = includePages,
        conceptFloor = conceptFloor,
    )

internal fun QueryHit.toDto() = HitDto(id, kind, score, snippet, metadata.flatten())

internal fun PartRecord.toDto() = PartDto(id, sourceId, idx, kind, contentText)

internal fun SourceRecord.toDto(
    parts: List<PartRecord>,
    units: List<UnitRecord> = emptyList(),
) = SourceDto(
    id,
    assetRef,
    mimeType,
    title,
    embeddingStatus.name,
    parts.map { it.toDto() },
    units.map { it.toTreeDto(withText = true) },
)

internal fun Map<String, MetadataValue>.flatten(): Map<String, List<String>> =
    mapValues { (_, v) ->
        when (v) {
            is MetadataSingle -> listOf(v.value)
            is MetadataList -> v.values
        }
    }

internal fun org.tatrman.docwh.store.retrieval.Citation.toDto() =
    CitationDto(sourceId, partId, pageId, title, locator, sourceRef, unitId)

internal fun org.tatrman.docwh.store.retrieval.RetrievedChunk.toDto() =
    ContextChunkDto(
        partId = partId,
        sourceId = sourceId,
        pageId = pageId,
        text = text,
        score = score,
        lead = lead.name,
        citation = citation.toDto(),
        unitId = unitId,
        chunkId = chunkId,
        span = span?.let { SpanDto(it.unitId, it.start, it.end) },
        mentionIds = mentionIds,
        matches = matchKind?.let { matches.map { m -> ContextMatchDto(m.unitId, m.start, m.end, m.term) } },
        matchKind = matchKind?.name?.lowercase(),
    )

internal fun org.tatrman.docwh.store.retrieval.ContextResult.toDto() =
    ContextResponseDto(
        chunks.map { it.toDto() },
        grounded,
        messages.map { ResponseMessageDto(severity = it.severity, code = it.code, humanMessage = it.message) },
    )
