// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.docwh.store.v1.GetRunStatesResponse
import org.tatrman.docwh.store.v1.GetRunStatesRequest
import org.tatrman.docwh.pipeline.http.ProtoJson

// docwh-store's DX REST shapes (its `http/DxDtos.kt`), as the pipeline sends and reads them: camelCase,
// defaults absent (DxJson), read tolerantly (DxReadJson).

@Serializable
data class StoreSpan(
    val unitId: Long = 0,
    val start: Int = 0,
    val end: Int = 0,
)

@Serializable
data class StoreAnnotation(
    val id: Long = 0,
    val unitId: Long = 0,
    val spans: List<StoreSpan> = emptyList(),
    val type: String = "",
    val payloadJson: String = "",
    val producer: String = "",
    val producerVersion: String = "",
    val runId: String = "",
    val derivedFrom: List<Long> = emptyList(),
    val confidence: Double? = null,
)

@Serializable
data class StoreStringList(
    val values: List<String> = emptyList(),
)

/** proto `MetadataValue`: a single string or a list. */
@Serializable
data class StoreMetadataValue(
    val single: String? = null,
    val list: StoreStringList? = null,
) {
    companion object {
        fun of(value: String) = StoreMetadataValue(single = value)

        fun of(values: List<String>) = StoreMetadataValue(list = StoreStringList(values))
    }
}

@Serializable
data class StoreUnit(
    val id: Long = 0,
    val sourceId: Long = 0,
    val idx: Int = 0,
    val kind: String = "",
    val contentText: String = "",
    val metadata: Map<String, StoreMetadataValue> = emptyMap(),
    val parentId: Long? = null,
    val contentHash: String = "",
)

@Serializable
data class StoreSource(
    val id: Long = 0,
    val assetRef: String = "",
    val mimeType: String = "",
    val title: String = "",
    val metadata: Map<String, StoreMetadataValue> = emptyMap(),
)

/**
 * What `POST /load/withdraw` removed, as the Store answers it: every source of the document and, from them, its
 * units, annotations, vectors and notebook memberships, its graph nodes in [graphArm], and the pages only it fed
 * ([pagesDropped]). [pagesKept] are pages another document also feeds: they stay, minus their edges to this one,
 * until their subject is compiled again. A second call answers zeros (the Store keeps no record).
 */
@Serializable
data class StoreWithdrawn(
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

@Serializable
private data class WithdrawBody(
    val documentId: String,
)

@Serializable
private data class SourceTreeBody(
    val notebookId: String,
    val source: StoreSource,
    val units: List<StoreUnit>,
)

@Serializable
data class SourceTreeLoaded(
    val sourceId: Long = 0,
    val unitIds: Map<String, Long> = emptyMap(),
)

@Serializable
data class StoreTreeUnit(
    val id: Long = 0,
    val kind: String = "",
    val parentId: Long? = null,
    val idx: Int = 0,
    val contentHash: String = "",
    val contentText: String = "",
)

/** `GET /concepts/{qname}` (proto `Concept`): the mirror's entry; [status] `CONCEPT_PROMOTED` | `CONCEPT_CANDIDATE`. */
@Serializable
data class StoreConcept(
    val qname: String = "",
    val kind: String = "",
    val labels: Map<String, String> = emptyMap(),
    val status: String = "",
)

/** `GET /notebooks/{id}`: a mart's ACL — its owner and the roles that see it (docwh-mcp's RLS predicate). */
@Serializable
data class StoreNotebook(
    val id: String = "",
    val ownerUserId: String = "",
    val visibilityRoles: List<String> = emptyList(),
)

@Serializable
private data class TraverseBody(
    val fromQname: String,
    val edges: List<String>,
    val hops: Int,
    val notebookId: String,
)

/** A node of `POST /traverse` (proto `GraphNode`): a page by its id, a concept as id 0 with its qname. */
@Serializable
data class StoreGraphNode(
    val id: Long = 0,
    val kind: String = "",
    val title: String = "",
    val qname: String = "",
)

@Serializable
data class StoreTraversal(
    val nodes: List<StoreGraphNode> = emptyList(),
)

@Serializable
data class StoreSourceTree(
    val sourceId: Long = 0,
    val units: List<StoreTreeUnit> = emptyList(),
)

@Serializable
private data class SourcesBody(
    val sources: List<StoreSource> = emptyList(),
)

@Serializable
private data class LoadAnnotationsBody(
    val runId: String,
    val annotations: List<StoreAnnotation>,
    val visibility: RunVisibility,
    val generation: String? = null,
)

@Serializable
data class LoadAnnotationsResult(
    val ids: List<Long> = emptyList(),
)

/** `GET /units/{id}` (`GetUnitResponse`): the unit, with its NFC text, and its children's ids. */
@Serializable
data class StoreUnitView(
    val unit: StoreUnit = StoreUnit(),
    val childIds: List<Long> = emptyList(),
)

/** `GET /pages/{id}` (proto `Page`): [derivedFromParts] are the unit ids it was compiled from. */
@Serializable
data class StorePage(
    val id: Long = 0,
    val kind: String = "",
    val title: String = "",
    val contentMd: String = "",
    val derivedFromParts: List<Long> = emptyList(),
)

/** proto `NodeVector` (`POST /load/vectors`): a `chunk` (node id = its `Chunk` annotation) or a `page`. */
@Serializable
data class StoreNodeVector(
    val nodeKind: String,
    val nodeId: Long,
    val vector: List<Float>,
    val modelId: String,
    val modelVersion: String,
    val runId: String,
)

@Serializable
private data class LoadVectorsBody(
    val vectors: List<StoreNodeVector>,
)

@Serializable
private data class LoadVectorsAnswer(
    val upserted: Int = 0,
)

@Serializable
private data class SupersedeBody(
    val oldRunId: String? = null,
    val newRunId: String,
)

@Serializable
private data class SupersedeAnswer(
    val newRunId: String = "",
)

/** One `runs_visibility` row (`POST /runs/states`, proto `RunStateEntry`): [state] is the store's, SUPERSEDED included. */
data class StoreRunState(
    val runId: String = "",
    val state: String = "",
    val generation: String = "",
)

@Serializable
private data class AnnotationPage(
    val annotations: List<StoreAnnotation> = emptyList(),
    val nextPageToken: String = "",
)

/**
 * A refusal or a failure of docwh-store. [transient] means "try again later" — the caller leaves its message for
 * redelivery, bounded by `max_deliveries` ([org.tatrman.docwh.pipeline.dispatch.isTransient]): unreachable (0), a
 * 5xx, a 401 (a token rotation the store has not reloaded yet) or a 429 — docproc's set (`failures.py`) —
 * and a 408, which docproc does not list and which is harmless to retry. Anything else is the warehouse's answer
 * about this input.
 */
class StoreException(
    val status: Int,
    val slug: String,
    message: String,
) : RuntimeException(message) {
    val transient: Boolean get() = status == 0 || status >= 500 || status in TRANSIENT_4XX

    private companion object {
        val TRANSIENT_4XX = setOf(401, 408, 429)
    }
}

/**
 * The warehouse calls of the processing loop: `split`'s unit-tree load and its idempotency
 * read, its `Section` annotations, and the planner's `when:` reads. Blocking: the callers run on the IO pool, inside
 * a state transaction (the predicate reads) or a hosted worker.
 */
interface StoreClient {
    fun loadSource(
        notebookId: String,
        source: StoreSource,
        units: List<StoreUnit>,
    ): SourceTreeLoaded

    /** `GET /sources?documentId=&version=` — the sources `split` loaded for this document version. */
    fun sourcesOf(
        documentId: String,
        version: String,
    ): List<StoreSource>

    /** `GET /sources/{id}/units` — the tree in document order; [text] = with each unit's text. */
    fun unitsOf(
        sourceId: Long,
        text: Boolean = false,
    ): StoreSourceTree

    /** `GET /concepts/{qname}` — the mirrored concept, or null when the mirror does not hold it (a 404). */
    fun concept(qname: String): StoreConcept?

    /** `GET /notebooks/{id}` — the mart's ACL, or null when there is no such mart. */
    fun notebook(id: String): StoreNotebook?

    /** `POST /traverse` from a concept over [edges], [hops] deep, within [notebookId]'s mart. */
    fun traverse(
        fromQname: String,
        edges: List<String>,
        hops: Int,
        notebookId: String,
    ): StoreTraversal

    fun loadAnnotations(
        runId: String,
        visibility: RunVisibility,
        annotations: List<StoreAnnotation>,
        generation: String? = null,
    ): LoadAnnotationsResult

    /**
     * Every annotation of [types] on [unitId] or across [sourceId] (one of them), active only, all pages. With a
     * [generation], its runs too — and the live output of [generationProducers] (the families it re-runs) left out.
     */
    fun listAnnotations(
        unitId: Long? = null,
        sourceId: Long? = null,
        types: List<String>,
        generation: String? = null,
        generationProducers: List<String> = emptyList(),
        producers: List<String> = emptyList(),
    ): List<StoreAnnotation>

    /** `GET /units/{id}` — the unit and its text (the service identity reads across marts). */
    fun unit(id: Long): StoreUnitView

    /** `GET /pages/{id}`. */
    fun page(id: Long): StorePage

    /** `POST /load/vectors` (the `embed` family's one sink): the vectors upserted. */
    fun loadVectors(vectors: List<StoreNodeVector>): Int

    /** `POST /load/supersede` (promotion): [newRunId] ACTIVE, [oldRunId] (when named) SUPERSEDED. */
    fun supersede(
        oldRunId: String?,
        newRunId: String,
    )

    /** `POST /runs/states`: each recorded run's state and generation; an unknown run is absent. */
    fun runStates(runIds: List<String>): Map<String, StoreRunState>

    /** `POST /load/withdraw`: every source of [documentId] leaves the warehouse (the operator's withdrawal). */
    fun withdraw(documentId: String): StoreWithdrawn
}

/** [StoreClient] over docwh-store's REST surface with the pipeline's service bearer. */
class HttpStoreClient(
    private val http: HttpClient,
    private val base: String,
    private val token: String,
) : StoreClient {
    private val log = LoggerFactory.getLogger(HttpStoreClient::class.java)

    override fun loadSource(
        notebookId: String,
        source: StoreSource,
        units: List<StoreUnit>,
    ): SourceTreeLoaded =
        call("POST /load/source", SourceTreeLoaded.serializer()) {
            http.post("$base/load/source") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(DxJson.encodeToString(SourceTreeBody.serializer(), SourceTreeBody(notebookId, source, units)))
            }
        }

    override fun sourcesOf(
        documentId: String,
        version: String,
    ): List<StoreSource> =
        call("GET /sources", SourcesBody.serializer()) {
            http.get("$base/sources") {
                bearerAuth(token)
                parameter("documentId", documentId)
                parameter("version", version)
            }
        }.sources

    override fun unitsOf(
        sourceId: Long,
        text: Boolean,
    ): StoreSourceTree =
        call("GET /sources/$sourceId/units", StoreSourceTree.serializer()) {
            http.get("$base/sources/$sourceId/units") {
                bearerAuth(token)
                if (text) parameter("text", "true")
            }
        }

    override fun concept(qname: String): StoreConcept? =
        try {
            call("GET /concepts/$qname", StoreConcept.serializer()) {
                http.get("$base/concepts/${qname.encodeURLPathPart()}") { bearerAuth(token) }
            }
        } catch (e: StoreException) {
            if (e.status == 404) null else throw e
        }

    override fun notebook(id: String): StoreNotebook? =
        try {
            call("GET /notebooks/$id", StoreNotebook.serializer()) {
                http.get("$base/notebooks/${id.encodeURLPathPart()}") { bearerAuth(token) }
            }
        } catch (e: StoreException) {
            if (e.status == 404) null else throw e
        }

    override fun traverse(
        fromQname: String,
        edges: List<String>,
        hops: Int,
        notebookId: String,
    ): StoreTraversal =
        call("POST /traverse", StoreTraversal.serializer()) {
            http.post("$base/traverse") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(
                    DxJson.encodeToString(TraverseBody.serializer(), TraverseBody(fromQname, edges, hops, notebookId)),
                )
            }
        }

    override fun loadAnnotations(
        runId: String,
        visibility: RunVisibility,
        annotations: List<StoreAnnotation>,
        generation: String?,
    ): LoadAnnotationsResult =
        call("POST /load/annotations", LoadAnnotationsResult.serializer()) {
            http.post("$base/load/annotations") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(
                    DxJson.encodeToString(
                        LoadAnnotationsBody.serializer(),
                        LoadAnnotationsBody(runId, annotations, visibility, generation),
                    ),
                )
            }
        }

    override fun listAnnotations(
        unitId: Long?,
        sourceId: Long?,
        types: List<String>,
        generation: String?,
        generationProducers: List<String>,
        producers: List<String>,
    ): List<StoreAnnotation> {
        require((unitId == null) != (sourceId == null)) { "name a unit or a source" }
        val out = mutableListOf<StoreAnnotation>()
        var token = ""
        do {
            val page =
                call("GET /annotations", AnnotationPage.serializer()) {
                    http.get("$base/annotations") {
                        bearerAuth(this@HttpStoreClient.token)
                        unitId?.let { parameter("unitId", it) }
                        sourceId?.let { parameter("sourceId", it) }
                        if (types.isNotEmpty()) parameter("types", types.joinToString(","))
                        if (producers.isNotEmpty()) parameter("producers", producers.joinToString(","))
                        generation?.let { parameter("generation", it) }
                        if (generation != null && generationProducers.isNotEmpty()) {
                            parameter("generationProducers", generationProducers.joinToString(","))
                        }
                        if (token.isNotEmpty()) parameter("pageToken", token)
                    }
                }
            out += page.annotations
            token = page.nextPageToken
        } while (token.isNotEmpty())
        return out
    }

    override fun unit(id: Long): StoreUnitView =
        call("GET /units/$id", StoreUnitView.serializer()) { http.get("$base/units/$id") { bearerAuth(token) } }

    override fun page(id: Long): StorePage =
        call("GET /pages/$id", StorePage.serializer()) { http.get("$base/pages/$id") { bearerAuth(token) } }

    override fun loadVectors(vectors: List<StoreNodeVector>): Int =
        vectors.chunked(VECTORS_BATCH).sumOf { batch ->
            call("POST /load/vectors", LoadVectorsAnswer.serializer()) {
                http.post("$base/load/vectors") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(DxJson.encodeToString(LoadVectorsBody.serializer(), LoadVectorsBody(batch)))
                }
            }.upserted
        }

    override fun supersede(
        oldRunId: String?,
        newRunId: String,
    ) {
        call("POST /load/supersede", SupersedeAnswer.serializer()) {
            http.post("$base/load/supersede") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(DxJson.encodeToString(SupersedeBody.serializer(), SupersedeBody(oldRunId, newRunId)))
            }
        }
    }

    // store.proto's GetRunStatesRequest/Response, not a hand-rolled shape beside them
    override fun withdraw(documentId: String): StoreWithdrawn =
        call("POST /load/withdraw", StoreWithdrawn.serializer()) {
            http.post("$base/load/withdraw") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(DxJson.encodeToString(WithdrawBody.serializer(), WithdrawBody(documentId)))
            }
        }

    override fun runStates(runIds: List<String>): Map<String, StoreRunState> =
        runIds
            .distinct()
            .chunked(RUN_STATES_BATCH)
            .flatMap { batch ->
                val body = ProtoJson.print(GetRunStatesRequest.newBuilder().addAllRunIds(batch).build())
                val text =
                    text("POST /runs/states") {
                        http.post("$base/runs/states") {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    }
                GetRunStatesResponse
                    .newBuilder()
                    .also { ProtoJson.parser.merge(text, it) }
                    .runsList
                    .map { StoreRunState(it.runId, it.state, it.generation) }
            }.associateBy { it.runId }

    private fun <T> call(
        what: String,
        serializer: KSerializer<T>,
        request: suspend () -> HttpResponse,
    ): T = DxReadJson.decodeFromString(serializer, text(what, request))

    /** The body of a successful answer; a refusal or an unreachable store as a [StoreException]. */
    private fun text(
        what: String,
        request: suspend () -> HttpResponse,
    ): String =
        runBlocking {
            val response =
                try {
                    request()
                } catch (e: Exception) {
                    throw StoreException(0, "store/unreachable", "$what: ${e.message?.lineSequence()?.first()}")
                }
            val text = response.bodyAsText()
            if (!response.status.isSuccess()) throw refusal(what, response.status, text)
            text
        }

    /**
     * docwh-store's flat `ErrorDto` (`{error, detail}`), its slug kept. An answer without a slug need not be docwh-store's:
     * the exception has the request and the status, and the start of the text goes to the log.
     */
    private fun refusal(
        what: String,
        status: HttpStatusCode,
        text: String,
    ): StoreException {
        val body = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        val slug = (body["error"] as? JsonPrimitive)?.contentOrNull
        if (slug == null) {
            log.warn("{} → {} without a code: {}", what, status.value, text.take(300))
            return StoreException(status.value, "store/http-${status.value}", "$what → ${status.value}")
        }
        val detail = (body["detail"] as? JsonPrimitive)?.contentOrNull ?: text.take(300)
        return StoreException(status.value, slug, "$what → ${status.value} $slug: $detail")
    }
}

/** docwh-store's bound on one `POST /runs/states` (its `MAX_RUN_STATES`). */
private const val RUN_STATES_BATCH = 1000

/** Vectors per `POST /load/vectors` (each is a 1536-float array: a few hundred kB a batch). */
private const val VECTORS_BATCH = 256
