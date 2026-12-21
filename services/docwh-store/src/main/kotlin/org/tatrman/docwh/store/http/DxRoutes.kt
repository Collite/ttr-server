// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import org.tatrman.docwh.compat.LegacyWarningJson
import org.tatrman.docwh.store.service.NodeVectorInput
import org.tatrman.docwh.store.service.VectorLoadService
import org.tatrman.docwh.store.service.WithdrawService
import org.tatrman.docwh.store.bench.GraphArm
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import org.tatrman.docwh.store.corpus.AnnotationTier
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.AnnotationQuery
import org.tatrman.docwh.store.service.CorpusReadService
import org.tatrman.docwh.store.service.IngestionService
import org.tatrman.docwh.store.service.LoadRefusedException
import org.tatrman.docwh.store.service.NotVisibleException
import org.tatrman.docwh.store.service.NotebookNotFoundException
import org.tatrman.docwh.store.service.ReadScope
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.docwh.store.v1.GetRunStatesRequest
import org.tatrman.docwh.store.v1.GetRunStatesResponse
import org.tatrman.docwh.store.v1.RunStateEntry

/**
 * The DX write surface of `LoadApi` — docwh-pipeline and its workers only, cluster-internal:
 * `POST /load/annotations`, `/load/supersede`, `/load/lemmas`, `/load/types`. Each is the service identity's
 *: any other caller gets a 401 before its body is read. Bodies are read with the tolerant `DxReadJson`,
 * answers printed with `DxJson` (the DX JSON rules); refusals are the flat `ErrorDto` with a slug.
 */
fun Route.dxLoadRoutes(
    annotationLoad: AnnotationLoadService,
    ingestion: IngestionService,
    identity: CallerIdentity,
    withdraw: WithdrawService? = null,
    graphArm: GraphArm = GraphArm.MEMORY,
) {
    route("/load") {
        // The pipeline's withdrawal of a registered document (its operator route calls this one)
        post("/withdraw") {
            if (!call.serviceOrRefuse(identity, "POST /load/withdraw")) return@post
            val service =
                withdraw ?: return@post call.respond(
                    HttpStatusCode.NotImplemented,
                    ErrorDto("withdraw_unavailable", "no withdrawal is wired in this profile"),
                )
            val req = call.dxBody(WithdrawRequestDto.serializer()) ?: return@post
            if (req.documentId.isBlank()) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorDto("document_id_required", "documentId is blank"),
                )
            }
            val r = service.withdraw(req.documentId)
            call.respondDx(
                HttpStatusCode.OK,
                WithdrawResponseDto.serializer(),
                WithdrawResponseDto(
                    documentId = r.documentId,
                    sourceIds = r.sourceIds,
                    units = r.units,
                    annotations = r.annotations,
                    chunkVectors = r.chunkVectors,
                    pageVectors = r.pageVectors,
                    memberships = r.memberships,
                    pagesDropped = r.pagesDropped,
                    pagesKept = r.pagesKept,
                    graphArm = graphArm.name.lowercase(),
                    standbyGraphStale = graphArm != GraphArm.MEMORY,
                ),
            )
        }
        post("/annotations") {
            if (!call.serviceOrRefuse(identity, "POST /load/annotations")) return@post
            val req = call.dxBody(LoadAnnotationsRequestDto.serializer()) ?: return@post
            call.refusing {
                val result =
                    annotationLoad.load(
                        req.runId,
                        req.visibility,
                        req.annotations.map { it.toInput() },
                        req.generation,
                    )
                call.respondDx(
                    HttpStatusCode.Created,
                    LoadAnnotationsResponseDto.serializer(),
                    LoadAnnotationsResponseDto(result.ids, result.mentionsLinked, result.notices.map { it.toDto() }),
                )
            }
        }
        post("/supersede") {
            if (!call.serviceOrRefuse(identity, "POST /load/supersede")) return@post
            val req = call.dxBody(SupersedeRequestDto.serializer()) ?: return@post
            call.refusing {
                val oldRunId = req.oldRunId?.takeIf { it.isNotBlank() }
                annotationLoad.supersede(oldRunId, req.newRunId)
                call.respondDx(
                    HttpStatusCode.OK,
                    SupersedeRunResponseDto.serializer(),
                    SupersedeRunResponseDto(req.newRunId, oldRunId),
                )
            }
        }
        post("/lemmas") {
            if (!call.serviceOrRefuse(identity, "POST /load/lemmas")) return@post
            val req = call.dxBody(LoadLemmasRequestDto.serializer()) ?: return@post
            call.refusing {
                val (updated, skipped) =
                    ingestion.loadLemmas(
                        req.runId,
                        req.lemmas.map { it.toInput() },
                    )
                call.respondDx(
                    HttpStatusCode.OK,
                    LoadLemmasResponseDto.serializer(),
                    LoadLemmasResponseDto(updated, skipped),
                )
            }
        }
        post("/types") {
            if (!call.serviceOrRefuse(identity, "POST /load/types")) return@post
            val req = call.dxBody(LoadTypesRequestDto.serializer()) ?: return@post
            call.refusing {
                val types =
                    req.types.map { t ->
                        val tier =
                            AnnotationTier.entries.firstOrNull { it.name == t.tier }
                                ?: throw LoadRefusedException(
                                    422,
                                    "annotation/registry",
                                    "${t.key}: tier '${t.tier}' is not STRUCTURAL | MODEL",
                                )
                        AnnotationTypeRecord(t.key, tier, t.schemaJson, t.unitLevel, t.feedsRecords, req.version)
                    }
                annotationLoad.upsertTypes(req.version, types)
                call.respondDx(
                    HttpStatusCode.OK,
                    LoadTypesResponseDto.serializer(),
                    LoadTypesResponseDto(req.version, types.size),
                )
            }
        }
    }
}

/**
 * `POST /runs/states` — the service identity's read of `runs_visibility`: each named run's state (SUPERSEDED
 * included — the store's own state, which no other read shows) and generation. docwh-pipeline asks it before it
 * re-sends a promotion (a retry must not supersede twice) and when it rebuilds its state from the catalogue.
 */
fun Route.runStateRoutes(
    annotationLoad: AnnotationLoadService,
    identity: CallerIdentity,
) {
    post("/runs/states") {
        if (!call.serviceOrRefuse(identity, "POST /runs/states")) return@post
        val req = call.protoBody(GetRunStatesRequest.newBuilder()) ?: return@post
        call.refusing {
            val states = annotationLoad.runStates(req.runIdsList)
            val response =
                GetRunStatesResponse
                    .newBuilder()
                    .addAllRuns(
                        req.runIdsList.distinct().mapNotNull { id ->
                            states[id]?.let {
                                RunStateEntry
                                    .newBuilder()
                                    .setRunId(id)
                                    .setState(it.state.name)
                                    .setGeneration(it.generation.orEmpty())
                                    .build()
                            }
                        },
                    ).build()
            call.respondRunStates(response)
        }
    }
}

internal suspend fun ApplicationCall.respondRunStates(response: GetRunStatesResponse) =
    respondProto(HttpStatusCode.OK, LegacyWarningJson.project(response))

/**
 * The read surface of the unit tree and the annotation plane: `GET /units/{id}`,
 * `GET /sources/{id}/units`, `GET /sources?documentId=&version=`, its mart form `GET /sources?notebookId=&pageToken=&limit=`,
 * `GET /annotations`, `GET /annotations/{id}`.
 * `notebookId` scopes every read; an OBO caller that omits it gets a 400, the service identity may ([CallerIdentity]).
 * Outside the mart is a 404, as a missing id is.
 */
fun Route.unitRoutes(
    reads: CorpusReadService,
    identity: CallerIdentity,
) {
    get("/units/{id}") {
        val id = call.longParam("id") ?: return@get
        val scope = call.scopeOrRefuse(identity) ?: return@get
        call.reading {
            val view = reads.unit(id, scope)
            call.respondDx(HttpStatusCode.OK, UnitViewDto.serializer(), UnitViewDto(view.unit.toDxDto(), view.childIds))
        }
    }
    get("/sources/{id}/units") {
        val id = call.longParam("id") ?: return@get
        val scope = call.scopeOrRefuse(identity) ?: return@get
        val withText = call.request.queryParameters["text"] == "true"
        call.reading {
            val tree = reads.sourceTree(id, scope)
            call.respondDx(
                HttpStatusCode.OK,
                SourceTreeDto.serializer(),
                SourceTreeDto(
                    id,
                    tree.units.map { it.toTreeDto(withText) },
                    tree.source.toDxDto(),
                ),
            )
        }
    }
    get("/sources") {
        val documentId = call.request.queryParameters["documentId"]
        if (documentId.isNullOrBlank()) {
            // no document = the mart form, the mart's sources title · id, paged
            if (call.request.queryParameters["notebookId"].isNullOrBlank()) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorDto("documentId required", "or notebookId: the mart's sources"),
                )
                return@get
            }
            val notebookId = call.martOfListOrRefuse() ?: return@get
            val limit = call.listLimitOrRefuse() ?: return@get
            val after =
                try {
                    PageTokens.sourceKey(call.request.queryParameters["pageToken"])
                } catch (e: IllegalArgumentException) {
                    call.respond(HttpStatusCode.BadRequest, ErrorDto("page_token invalid", e.message))
                    return@get
                }
            call.reading {
                val listing = reads.sourcesOfMart(notebookId, after, limit)
                call.respondDx(
                    HttpStatusCode.OK,
                    SourcesDto.serializer(),
                    SourcesDto(listing.sources.map { it.toDxDto() }, PageTokens.ofSource(listing.next)),
                )
            }
            return@get
        }
        val scope = call.scopeOrRefuse(identity) ?: return@get
        call.reading {
            val sources = reads.sourcesOfDocument(documentId, call.request.queryParameters["version"], scope)
            call.respondDx(
                HttpStatusCode.OK,
                SourcesDto.serializer(),
                SourcesDto(sources.map { it.toDxDto() }),
            )
        }
    }
    get("/annotations") {
        val p = call.request.queryParameters
        val scope = call.scopeOrRefuse(identity) ?: return@get
        val afterId =
            try {
                PageTokens.afterId(p["pageToken"])
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ErrorDto("page_token invalid", e.message))
                return@get
            }
        val query =
            AnnotationQuery(
                sourceId = p["sourceId"]?.toLongOrNull(),
                unitId = p["unitId"]?.toLongOrNull(),
                types =
                    p
                        .getAll("types")
                        .orEmpty()
                        .flatMap { it.split(",") }
                        .filter { it.isNotBlank() },
                producers =
                    p
                        .getAll("producers")
                        .orEmpty()
                        .flatMap { it.split(",") }
                        .filter { it.isNotBlank() },
                runId = p["runId"]?.takeIf { it.isNotBlank() },
                activeOnly = p["activeOnly"] != "false", // absent = true
                generation = p["generation"]?.takeIf { it.isNotBlank() },
                generationProducers =
                    p
                        .getAll("generationProducers")
                        .orEmpty()
                        .flatMap { it.split(",") }
                        .filter { it.isNotBlank() },
                pageSize = p["pageSize"]?.toIntOrNull() ?: 0,
                afterId = afterId,
            )
        if ((p["sourceId"] != null && query.sourceId == null) || (p["unitId"] != null && query.unitId == null)) {
            call.respond(HttpStatusCode.BadRequest, ErrorDto("invalid id"))
            return@get
        }
        call.reading {
            val page = reads.listAnnotations(query, scope)
            call.respondDx(
                HttpStatusCode.OK,
                ListAnnotationsResponseDto.serializer(),
                ListAnnotationsResponseDto(page.annotations.map { it.toDxDto() }, PageTokens.of(page.nextAfterId)),
            )
        }
    }
    get("/annotations/{id}") {
        val id = call.longParam("id") ?: return@get
        val scope = call.scopeOrRefuse(identity) ?: return@get
        call.reading {
            call.respondDx(
                HttpStatusCode.OK,
                AnnotationDto.serializer(),
                reads.annotation(id, scope).toDxDto(),
            )
        }
    }
}

// ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────────

internal suspend fun <T> ApplicationCall.respondDx(
    status: HttpStatusCode,
    serializer: KSerializer<T>,
    value: T,
) = respondText(DxJson.encodeToString(serializer, value), ContentType.Application.Json, status)

/**
 * The body parsed as its proto message (no hand-rolled shape beside a proto one), unknown fields
 * ignored; null after answering 400 for a body that is not the message.
 */
internal suspend fun <B : com.google.protobuf.Message.Builder> ApplicationCall.protoBody(builder: B): B? =
    try {
        com.google.protobuf.util.JsonFormat
            .parser()
            .ignoringUnknownFields()
            .merge(receiveText(), builder)
        builder
    } catch (e: com.google.protobuf.InvalidProtocolBufferException) {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid body", e.message?.lineSequence()?.first()))
        null
    }

/** [message] as its proto JSON. */
internal suspend fun ApplicationCall.respondProto(
    status: HttpStatusCode,
    message: com.google.protobuf.MessageOrBuilder,
) = respondText(
    com.google.protobuf.util.JsonFormat
        .printer()
        .omittingInsignificantWhitespace()
        .print(message),
    ContentType.Application.Json,
    status,
)

/** The body decoded with `DxReadJson`, or null after answering 400 for a body that is not the shape. */
internal suspend fun <T> ApplicationCall.dxBody(serializer: KSerializer<T>): T? =
    try {
        DxReadJson.decodeFromString(serializer, receiveText())
    } catch (e: SerializationException) {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid body", e.message?.lineSequence()?.first()))
        null
    } catch (e: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid body", e.message?.lineSequence()?.first()))
        null
    }

internal suspend fun ApplicationCall.longParam(name: String): Long? =
    parameters[name]?.toLongOrNull() ?: run {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid id"))
        null
    }

internal suspend fun ApplicationCall.scopeOrRefuse(identity: CallerIdentity): ReadScope? =
    identity.scope(this, request.queryParameters["notebookId"]) ?: run {
        respond(
            HttpStatusCode.BadRequest,
            ErrorDto("notebook_id required", "mart scope is mandatory for an OBO caller"),
        )
        null
    }

/**
 * `POST /load/vectors`: the `embed` family's one sink — a DX write, so the service
 * identity's (refused before its body is read). [VectorLoadService] checks every vector, then
 * writes them in one transaction.
 */
fun Route.vectorRoutes(
    vectorLoad: VectorLoadService,
    identity: CallerIdentity,
) {
    post("/load/vectors") {
        if (!call.serviceOrRefuse(identity, "POST /load/vectors")) return@post
        val req = call.dxBody(LoadVectorsRequestDto.serializer()) ?: return@post
        call.refusing {
            val upserted =
                vectorLoad.load(
                    req.vectors.map {
                        NodeVectorInput(
                            it.nodeKind,
                            it.nodeId,
                            it.vector.toFloatArray(),
                            it.modelId,
                            it.modelVersion,
                            it.runId,
                        )
                    },
                )
            call.respondDx(HttpStatusCode.OK, LoadVectorsResponseDto.serializer(), LoadVectorsResponseDto(upserted))
        }
    }
}

/**
 * a DX write is the pipeline's. Anything but the service identity's bearer — none, another one, or any bearer
 * when no token is configured — is a 401 `service_identity_required`; false after answering.
 */
internal suspend fun ApplicationCall.serviceOrRefuse(
    identity: CallerIdentity,
    route: String,
): Boolean {
    if (identity.isService(this)) return true
    respond(HttpStatusCode.Unauthorized, ErrorDto("service_identity_required", "$route is the pipeline's"))
    return false
}

/** A write: a [LoadRefusedException] is its status + slug, a missing mart a 404. */
internal suspend fun ApplicationCall.refusing(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: LoadRefusedException) {
        respond(HttpStatusCode.fromValue(e.status), ErrorDto(e.slug, e.detail))
    } catch (e: NotebookNotFoundException) {
        respond(HttpStatusCode.NotFound, ErrorDto("notebook_not_found", e.notebookId))
    }
}

/** A read: invisible = 404 with its slug; a mart that does not exist = 404 `notebook_not_found`. */
internal suspend fun ApplicationCall.reading(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: NotVisibleException) {
        respond(HttpStatusCode.NotFound, ErrorDto(e.slug, e.id))
    } catch (e: NotebookNotFoundException) {
        respond(HttpStatusCode.NotFound, ErrorDto("notebook_not_found", e.notebookId))
    }
}
