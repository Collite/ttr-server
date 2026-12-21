// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.relational.PageKey
import org.tatrman.docwh.store.adapters.relational.SourceKey
import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.model.MetadataList
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.model.MetadataValue
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.LemmaInput
import org.tatrman.docwh.store.service.LoadRefusedException
import org.tatrman.docwh.store.service.MartSource
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.RunVisibility
import java.util.Base64

/**
 * The DX REST shapes of the unit tree and the annotation plane. They follow the proto JSON names of
 * `org.tatrman.docwh.store.v1` and the DX JSON rules: camelCase, int64 ids as
 * numbers, a field at its default ABSENT — so they are printed with `DxJson` and read with the tolerant `DxReadJson`,
 * never with Ktor's default `Json` (which writes defaults out). `DxRestFixturesSpec` holds them to the shared fixtures.
 * Each names the proto message it mirrors; `DxRestFixturesSpec` round-trips the shared fixtures through them.
 */

@Serializable
data class SpanDto(
    val unitId: Long = 0,
    val start: Int = 0,
    val end: Int = 0,
)

/** proto `Annotation`. */
@Serializable
data class AnnotationDto(
    val id: Long = 0,
    val unitId: Long = 0,
    val spans: List<SpanDto> = emptyList(),
    val type: String = "",
    val payloadJson: String = "",
    val producer: String = "",
    val producerVersion: String = "",
    val runId: String = "",
    val derivedFrom: List<Long> = emptyList(),
    val confidence: Double? = null,
    val createdAt: String = "",
    val supersededBy: Long? = null,
    val reusedFrom: Long? = null,
    val derivedFromLocal: List<Int> = emptyList(),
)

/** proto `LoadAnnotationsRequest`. */
@Serializable
data class LoadAnnotationsRequestDto(
    val runId: String = "",
    val annotations: List<AnnotationDto> = emptyList(),
    val visibility: RunVisibility = RunVisibility.RUN_VISIBILITY_UNSPECIFIED,
    val generation: String? = null,
)

/** proto `org.tatrman.common.v1.ResponseMessage` (field 99 of every response). */
@Serializable
data class ResponseMessageDto(
    val severity: String = "SEVERITY_UNSPECIFIED",
    val code: String = "",
    val humanMessage: String = "",
    val sourceFile: String = "",
)

/** proto `LoadAnnotationsResponse` — [mentionsLinked] the `MENTIONS` edges written, [messages] e.g. an unknown concept. */
@Serializable
data class LoadAnnotationsResponseDto(
    val ids: List<Long> = emptyList(),
    val mentionsLinked: Int = 0,
    val messages: List<ResponseMessageDto> = emptyList(),
)

/** proto `ListAnnotationsResponse`; [nextPageToken] is opaque (base64url of the last id). */
@Serializable
data class ListAnnotationsResponseDto(
    val annotations: List<AnnotationDto> = emptyList(),
    val nextPageToken: String = "",
)

/** proto `StringList` / `MetadataValue` (`oneof single | list`). */
@Serializable
data class StringListDto(
    val values: List<String> = emptyList(),
)

@Serializable
data class MetadataValueDto(
    val single: String? = null,
    val list: StringListDto? = null,
)

/** proto `Unit`; `kind` by enum name. */
@Serializable
data class UnitDto(
    val id: Long = 0,
    val sourceId: Long = 0,
    val idx: Int = 0,
    val kind: String = "",
    val contentText: String = "",
    val metadata: Map<String, MetadataValueDto> = emptyMap(),
    val parentId: Long? = null,
    val contentLemmas: String = "",
    val contentHash: String = "",
)

/** proto `GetUnitResponse` (`GET /units/{id}`). */
@Serializable
data class UnitViewDto(
    val unit: UnitDto,
    val childIds: List<Long> = emptyList(),
)

/** proto `UnitSummary` — one unit of `GET /sources/{id}/units`; the text only with `text=true`. */
@Serializable
data class TreeUnitDto(
    val id: Long = 0,
    val kind: String = "",
    val parentId: Long? = null,
    val idx: Int = 0,
    val contentHash: String = "",
    val codePointLength: Int = 0,
    val lang: String = "",
    val contentText: String = "",
)

/** proto `ListUnitsResponse`: the tree in document order, and the source itself with its mart. */
@Serializable
data class SourceTreeDto(
    val sourceId: Long = 0,
    val units: List<TreeUnitDto> = emptyList(),
    val source: SourceMsgDto? = null,
)

/** proto `Source` (`embeddingStatus` by enum name). */
@Serializable
data class SourceMsgDto(
    val id: Long = 0,
    val assetRef: String = "",
    val mimeType: String = "",
    val title: String = "",
    val metadata: Map<String, MetadataValueDto> = emptyMap(),
    val createdAt: String = "",
    val embeddingStatus: String = "",
    /** Read-only: the source's mart, as [org.tatrman.docwh.store.service.MartSource] has it; a load ignores it. */
    val notebookId: String = "",
)

/** proto `ListSourcesResponse`; [nextPageToken] only in the mart form, "" on its last page. */
@Serializable
data class SourcesDto(
    val sources: List<SourceMsgDto> = emptyList(),
    val nextPageToken: String = "",
)

/** `POST /load/source` v2 = proto `LoadSourceRequest`: `source` without the ids the store assigns, `units`
 * with NEGATIVE local ids and local parent ids (ids do not exist yet). An empty `mimeType` reads as text/plain. */
@Serializable
data class LoadSourceV2Dto(
    val notebookId: String = "",
    val source: SourceMsgDto = SourceMsgDto(),
    val units: List<UnitDto> = emptyList(),
)

/** proto `LoadSourceResponse`: each local id (a JSON object key) to its real id. */
@Serializable
data class LoadSourceV2ResponseDto(
    val sourceId: Long = 0,
    val unitIds: Map<String, Long> = emptyMap(),
)

/** proto `SupersedeRunRequest` (`POST /load/supersede`) — without [oldRunId] a promotion only (the Pipeline's `PromoteRun`). */
@Serializable
data class SupersedeRequestDto(
    val oldRunId: String? = null,
    val newRunId: String = "",
)

/** proto `SupersedeRunResponse` — the runs the call promoted and, when named, retired. */
@Serializable
data class SupersedeRunResponseDto(
    val newRunId: String = "",
    val oldRunId: String? = null,
)

/** proto `UnitLemmas`. */
@Serializable
data class LemmaDto(
    val unitId: Long = 0,
    val contentLemmas: String = "",
    val lang: String = "",
    val lemmatizer: String = "",
    val wordLemmaAlignment: JsonObject? = null,
)

internal fun LemmaDto.toInput(): LemmaInput {
    val alignment =
        wordLemmaAlignment?.let { envelope ->
            val version =
                (envelope["version"] as? JsonPrimitive)?.intOrNull
                    ?: throw LoadRefusedException(422, "lemmas/alignment", "unit $unitId: alignment version required")
            // Decode the version before the payload so a future shape leaves the raw writer usable.
            if (version != WordLemmaAlignment.VERSION) {
                null
            } else {
                try {
                    DxReadJson.decodeFromJsonElement(WordLemmaAlignment.serializer(), envelope)
                } catch (_: SerializationException) {
                    throw LoadRefusedException(422, "lemmas/alignment", "unit $unitId: invalid v1 payload")
                }
            }
        }
    return LemmaInput(unitId, contentLemmas, lang, lemmatizer, alignment)
}

/** proto `LoadLemmasRequest` (`POST /load/lemmas`) — the `lemmatize` processor's sink. */
@Serializable
data class LoadLemmasRequestDto(
    val runId: String = "",
    val lemmas: List<LemmaDto> = emptyList(),
)

/** proto `LoadLemmasResponse`. */
@Serializable
data class LoadLemmasResponseDto(
    val updated: Int = 0,
    val skipped: Int = 0,
)

/** proto `NodeVector`: `nodeKind` `chunk` (a `Chunk` annotation id) | `page`; the embed run's `runId`. */
@Serializable
data class NodeVectorDto(
    val nodeKind: String = "",
    val nodeId: Long = 0,
    val vector: List<Float> = emptyList(),
    val modelId: String = "",
    val modelVersion: String = "",
    val runId: String = "",
)

/** proto `LoadVectorsRequest` (`POST /load/vectors`) — the `embed` family's one sink. */
@Serializable
data class LoadVectorsRequestDto(
    val vectors: List<NodeVectorDto> = emptyList(),
)

/** proto `LoadVectorsResponse`. */
@Serializable
data class LoadVectorsResponseDto(
    val upserted: Int = 0,
)

/**
 * proto `BackfillLemmasRequest` (`POST /admin/backfillLemmas`): a mart or every source; `unlabeledAs: "cs"`;
 * `relemmatize` also redoes the units that have lemmas; `runId` names the run (empty = derived from today).
 */
@Serializable
data class BackfillLemmasRequestDto(
    val notebookId: String = "",
    val limit: Int = 0,
    val unlabeledAs: String = "",
    val relemmatize: Boolean = false,
    val runId: String = "",
)

/** proto `RetrievalProfileResponse` (`GET|PUT /notebooks/{id}/retrievalProfile`): the mart's profile as stored. */
@Serializable
data class RetrievalProfileResponseDto(
    val profile: ProfileOverrides = ProfileOverrides.EMPTY,
    val messages: List<ResponseMessageDto> = emptyList(),
)

/** proto `BackfillEmbeddingsResponse` (its warning in [messages], field 99). */
@Serializable
data class BackfillEmbeddingsResponseDto(
    val pagesEmbedded: Int = 0,
    val pagesSkipped: Int = 0,
    val messages: List<ResponseMessageDto> = emptyList(),
)

/** proto `BackfillLemmasResponse`. */
@Serializable
data class BackfillLemmasResponseDto(
    val runId: String = "",
    val lemmatized: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
)

/** proto `AnnotationType`; `tier` by enum name (`STRUCTURAL` | `MODEL`). */
@Serializable
data class AnnotationTypeDto(
    val key: String = "",
    val tier: String = "",
    val schemaJson: String = "",
    val unitLevel: String = "",
    val feedsRecords: Boolean = false,
    val version: String = "",
)

/** proto `LoadTypesRequest` (`POST /load/types`) — a pack's registry at pack load. */
@Serializable
data class LoadTypesRequestDto(
    val version: String = "",
    val types: List<AnnotationTypeDto> = emptyList(),
)

/** proto `LoadTypesResponse`. */
@Serializable
data class LoadTypesResponseDto(
    val version: String = "",
    val count: Int = 0,
)

// ── mapping ─────────────────────────────────────────────────────────────────────────────────────────────────────

internal fun AnnotationRecord.toDxDto() =
    AnnotationDto(
        id = id,
        unitId = unitId,
        spans = spans.map { SpanDto(it.unitId, it.start, it.end) },
        type = type,
        payloadJson = payloadJson,
        producer = producer,
        producerVersion = producerVersion,
        runId = runId,
        derivedFrom = derivedFrom,
        confidence = confidence,
        createdAt = createdAt,
        supersededBy = supersededBy,
        reusedFrom = reusedFrom,
    )

/** A span without a unit (proto default 0) lies on the annotation's own unit. */
internal fun AnnotationDto.toInput() =
    AnnotationInput(
        annotation =
            NewAnnotation(
                unitId = unitId,
                spans = spans.map { SpanRecord(if (it.unitId == 0L) unitId else it.unitId, it.start, it.end) },
                type = type,
                payloadJson = payloadJson,
                producer = producer,
                producerVersion = producerVersion,
                derivedFrom = derivedFrom,
                confidence = confidence,
                reusedFrom = reusedFrom,
                derivedFromLocal = derivedFromLocal,
            ),
        runId = runId,
    )

internal fun Map<String, MetadataValue>.toDxMetadata(): Map<String, MetadataValueDto> =
    mapValues { (_, v) ->
        when (v) {
            is MetadataSingle -> MetadataValueDto(single = v.value)
            is MetadataList -> MetadataValueDto(list = StringListDto(v.values))
        }
    }

internal fun UnitRecord.toDxDto() =
    UnitDto(
        id = id,
        sourceId = sourceId,
        idx = idx,
        kind = kind.name,
        contentText = contentText,
        metadata = metadata.toDxMetadata(),
        parentId = parentId,
        contentLemmas = contentLemmas,
        contentHash = contentHash,
    )

internal fun UnitRecord.toTreeDto(withText: Boolean) =
    TreeUnitDto(
        id = id,
        kind = kind.name,
        parentId = parentId,
        idx = idx,
        contentHash = contentHash,
        codePointLength = codePointLength,
        lang = (metadata["lang"] as? MetadataSingle)?.value.orEmpty(),
        contentText = if (withText) contentText else "",
    )

internal fun Map<String, MetadataValueDto>.toMetadata(): Map<String, MetadataValue> =
    mapValues { (_, v) -> v.list?.let { MetadataList(it.values) } ?: MetadataSingle(v.single.orEmpty()) }

internal fun SourceRecord.toDxDto(notebookId: String = "") =
    SourceMsgDto(
        id = id,
        assetRef = assetRef,
        mimeType = mimeType,
        title = title,
        metadata = metadata.toDxMetadata(),
        createdAt = createdAt,
        embeddingStatus = embeddingStatus.name,
        notebookId = notebookId,
    )

/** A source as `GET /sources` and `GET /sources/{id}/units` answer it: with its mart. */
internal fun MartSource.toDxDto() = source.toDxDto(notebookId)

/**
 * The opaque page tokens: base64url (no padding) of a JSON object — `GET /annotations`' `{"after":<last id>}` (the
 * fixtures' form), and the mart listings' keyset: `{"id":…,"kind":"…","title":"…"}` for `GET /pages`,
 * `{"id":…,"title":"…"}` for `GET /sources`. Each list takes only its own form.
 */
internal object PageTokens {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    private fun encode(o: JsonObject) = encoder.encodeToString(o.toString().toByteArray())

    /** The object a token holds, its keys exactly [keys]; [IllegalArgumentException] for a token we never wrote. */
    private fun decode(
        token: String,
        keys: Set<String>,
    ): JsonObject =
        try {
            Json.parseToJsonElement(String(decoder.decode(token))).jsonObject.also {
                require(it.keys == keys) { "unexpected keys" }
            }
        } catch (e: Exception) {
            throw IllegalArgumentException("page token is not one this store issued", e)
        }

    private fun JsonObject.string(key: String): String {
        val p = getValue(key) as JsonPrimitive
        require(p.isString) { "$key is not a string" }
        return p.content
    }

    fun ofPage(key: PageKey?): String =
        key
            ?.let {
                encode(
                    JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(it.id),
                            "kind" to JsonPrimitive(it.kind),
                            "title" to JsonPrimitive(it.title),
                        ),
                    ),
                )
            }.orEmpty()

    fun ofSource(key: SourceKey?): String =
        key
            ?.let {
                encode(
                    JsonObject(mapOf("id" to JsonPrimitive(it.id), "title" to JsonPrimitive(it.title))),
                )
            }.orEmpty()

    /** Where `GET /pages` resumes; null for no token. */
    fun pageKey(token: String?): PageKey? {
        if (token.isNullOrEmpty()) return null
        val o = decode(token, setOf("id", "kind", "title"))
        return try {
            PageKey(o.string("kind"), o.string("title"), (o.getValue("id") as JsonPrimitive).long)
        } catch (e: Exception) {
            throw IllegalArgumentException("page token is not one this store issued", e)
        }
    }

    /** Where `GET /sources` (the mart form) resumes; null for no token. */
    fun sourceKey(token: String?): SourceKey? {
        if (token.isNullOrEmpty()) return null
        val o = decode(token, setOf("id", "title"))
        return try {
            SourceKey(o.string("title"), (o.getValue("id") as JsonPrimitive).long)
        } catch (e: Exception) {
            throw IllegalArgumentException("page token is not one this store issued", e)
        }
    }

    fun of(afterId: Long?): String =
        afterId?.let { encoder.encodeToString("""{"after":$it}""".toByteArray()) }.orEmpty()

    /** The id a token resumes after; null for no token; throws [IllegalArgumentException] for a token we never wrote. */
    fun afterId(token: String?): Long? {
        if (token.isNullOrEmpty()) return null
        return try {
            val o = Json.parseToJsonElement(String(decoder.decode(token))).jsonObject
            require(o.keys == setOf("after")) { "unexpected keys" }
            (o.getValue("after") as JsonPrimitive).long
        } catch (e: Exception) {
            throw IllegalArgumentException("page token is not one this store issued", e)
        }
    }
}

// ── concepts, browse, the graph admin ───────────────────────────────────────────────────────────────────────

/** proto `Concept`; [status] is the `ConceptStatus` name (`CONCEPT_PROMOTED` | `CONCEPT_CANDIDATE`). */
@Serializable
data class ConceptDto(
    val qname: String = "",
    val kind: String = "",
    val labels: Map<String, String> = emptyMap(),
    val status: String = "CONCEPT_STATUS_UNSPECIFIED",
    val snapshotId: String = "",
)

/** proto `RefreshConceptsRequest` (`POST /admin/refreshConcepts`; an empty body or id = the source's current). */
@Serializable
data class RefreshConceptsRequestDto(
    val snapshotId: String = "",
)

/** proto `RefreshConceptsResponse`. */
@Serializable
data class RefreshConceptsResponseDto(
    val snapshotId: String = "",
    val unchanged: Boolean = false,
    val upserted: Int = 0,
    val kept: Int = 0,
    val skippedEdges: Int = 0,
    val removedEdges: Int = 0,
    val linked: Int = 0,
    val messages: List<ResponseMessageDto> = emptyList(),
)

/** proto `MigrateGraphResponse` (`POST /admin/migrateGraph?to=`). */
@Serializable
data class MigrateGraphResponseDto(
    val to: String = "",
    val nodes: Int = 0,
    val edges: Int = 0,
    val skippedOutsideEndpointSchema: Int = 0,
    val removed: Int = 0,
    val messages: List<ResponseMessageDto> = emptyList(),
)

/** proto `TraverseRequest`; [edges] are `EdgeKind` names. */
@Serializable
data class TraverseRequestDto(
    val fromNodeId: Long = 0,
    val edges: List<String> = emptyList(),
    val hops: Int = 0,
    val notebookId: String = "",
    val fromQname: String = "",
)

/** proto `GraphNode` — a concept is id 0 with its [qname]; [distance] the least hop count from the walk's start. */
@Serializable
data class GraphNodeDto(
    val id: Long = 0,
    val kind: String = "",
    val title: String = "",
    val qname: String = "",
    val distance: Int = 0,
)

/** proto `ReachRequest`. */
@Serializable
data class ReachRequestDto(
    val notebookId: String = "",
    val concepts: List<String> = emptyList(),
    val edges: List<String> = emptyList(),
    val hops: Int = 0,
    /** proto `optional bool include_pages`: absent = true (a printed `false` fences the pages out). */
    val includePages: Boolean? = null,
)

/** proto `ConceptReach`: a concept's nearest nodes (no title) and its direct non-concept neighbour count. */
@Serializable
data class ConceptReachDto(
    val concept: String = "",
    val nodes: List<GraphNodeDto> = emptyList(),
    val directCount: Int = 0,
)

/** proto `ReachResult`. */
@Serializable
data class ReachResultDto(
    val concepts: List<ConceptReachDto> = emptyList(),
    /** The walk's N: the mart's units, and its pages when walked; absent for the service identity's corpus walk. */
    val nodeCount: Long? = null,
    val messages: List<ResponseMessageDto> = emptyList(),
)

/** proto `GraphEdge` — a concept endpoint is id 0 with its qname. */
@Serializable
data class GraphEdgeDto(
    val from: Long = 0,
    val to: Long = 0,
    val kind: String = "EDGE_KIND_UNSPECIFIED",
    val weight: Double = 0.0,
    val fromQname: String = "",
    val toQname: String = "",
)

/** proto `TraverseResult`. */
@Serializable
data class TraverseResultDto(
    val nodes: List<GraphNodeDto> = emptyList(),
    val edges: List<GraphEdgeDto> = emptyList(),
    val start: GraphNodeDto? = null,
    val messages: List<ResponseMessageDto> = emptyList(),
)

/** proto `ConceptRef`. */
@Serializable
data class ConceptRefDto(
    val entityType: String = "",
    val entityId: String = "",
    val displayLabel: String = "",
    val metadataQname: String = "",
)

/** proto `PageSummary` — one page of `GET /pages`: a page without its content or provenance. */
@Serializable
data class PageSummaryDto(
    val id: Long = 0,
    val kind: String = "PAGE_KIND_UNSPECIFIED",
    val title: String = "",
    val conceptRef: ConceptRefDto? = null,
    val updatedAt: String = "",
)

/** proto `ListPagesResponse`; [nextPageToken] is "" on the last page. */
@Serializable
data class ListPagesResponseDto(
    val pages: List<PageSummaryDto> = emptyList(),
    val nextPageToken: String = "",
)

/** proto `Page` (`GET /pages/{id}`); [derivedFromParts] holds the unit ids it was compiled from (units replace parts). */
@Serializable
data class PageDto(
    val id: Long = 0,
    val kind: String = "PAGE_KIND_UNSPECIFIED",
    val title: String = "",
    val contentMd: String = "",
    val conceptRef: ConceptRefDto? = null,
    val derivedFromParts: List<Long> = emptyList(),
    val updatedAt: String = "",
)

/** `POST /load/withdraw`: the document whose every source leaves the warehouse. */
@Serializable
data class WithdrawRequestDto(
    val documentId: String = "",
)

/**
 * What the withdrawal removed. `pagesKept` are pages another document also feeds: they stay, minus their edges into
 * this document, until their subject is compiled again. `graphArm` is the arm the nodes left; `standbyGraphStale`
 * says the other arm (the postgres profile's standby) was not touched and is stale until the next `migrateGraph`.
 * The Store keeps no record: a second call removes nothing and answers zeros.
 */
@Serializable
data class WithdrawResponseDto(
    val documentId: String = "",
    val sourceIds: List<Long> = emptyList(),
    val units: Int = 0,
    val annotations: Int = 0,
    val chunkVectors: Int = 0,
    val pageVectors: Int = 0,
    val memberships: Int = 0,
    val pagesDropped: List<Long> = emptyList(),
    val pagesKept: List<Long> = emptyList(),
    val graphArm: String = "",
    val standbyGraphStale: Boolean = false,
)
