// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.ktor.server.routing.put
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.RetrievalRefusedException
import org.tatrman.docwh.store.service.ContextQuery
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.model.parseMetadataJson
import org.tatrman.docwh.store.service.ConceptRefInput
import org.tatrman.docwh.store.service.ContextService
import org.tatrman.docwh.store.service.DocumentQueryService
import org.tatrman.docwh.store.service.IngestionService
import org.tatrman.docwh.store.service.LinkLoad
import org.tatrman.docwh.store.service.NotebookService
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.docwh.store.service.PageLoadService
import org.tatrman.docwh.store.service.QuerySpec
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.docwh.store.v1.LoadPagesRequest

/**
 * The corpus REST surface. Search + ingest + notebooks + retrieval are wired; browse (`/pages`,
 * `/traverse`) is `browseRoutes`. The DX unit/annotation routes and `/load/vectors` are `DxRoutes.kt`'s.
 *
 * Mart scope is mandatory: `/query` requires `notebookId`.
 */
private const val FIXTURE_OWNER = "fixture-user" // until a real OBO principal is resolved here

/**
 * The v1 load bodies (`POST /documents`, the `parts` body of `POST /load/source`) are retired.
 * Nothing embeds the chunks they land, so docwh-store takes the v2 body only. A v1
 * docwh-pipeline `require`s a 2xx from its load, so it fails there rather than reporting a document it never embeds.
 */
const val V1_RETIRED_DETAIL =
    "docwh-store 0.11.11 takes v2 loads only (docwh-pipeline ≥ 0.11.8); v1's chunks have no vector writer"

private suspend fun ApplicationCall.v1Retired() =
    respond(HttpStatusCode.Gone, ErrorDto("load/v1-retired", V1_RETIRED_DETAIL))

/** A retrieval: a bad profile is a 400, a refused one (an unregistered reranker) its status + slug. */
private suspend fun ApplicationCall.retrieving(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: RetrievalRefusedException) {
        respond(HttpStatusCode.fromValue(e.status), ErrorDto(e.slug, e.message))
    } catch (e: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid profile", e.message))
    }
}

fun Route.searchRoutes(
    queries: DocumentQueryService,
    context: ContextService,
) {
    // The v1 parse-and-ingest: retired with the v1 `/load/source` body
    post("/documents") { call.v1Retired() }

    post("/query") {
        val req = call.receive<QueryRequest>()
        if (req.notebookId.isBlank()) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorDto("notebook_id required", "no un-scoped search at v1"),
            )
            return@post
        }
        val hits =
            queries.query(
                QuerySpec(
                    notebookId = req.notebookId,
                    text = req.text,
                    keywords = req.keywords,
                    metadataFilter = req.metadataJson?.let { parseMetadataJson(it) } ?: emptyMap(),
                    limit = req.limit,
                ),
            )
        call.respond(hits.map { it.toDto() })
    }

    get("/sources/{id}") {
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null) {
            call.respond(HttpStatusCode.BadRequest, ErrorDto("invalid id"))
            return@get
        }
        // Mart scoping (defence-in-depth behind the RLS edge): when the caller
        // names a mart, the source must belong to it. A cross-mart id reads as 404.
        val notebookId = call.request.queryParameters["notebookId"]
        if (notebookId != null && !queries.sourceInNotebook(notebookId, id)) {
            call.respond(HttpStatusCode.NotFound, ErrorDto("source_not_found", id.toString()))
            return@get
        }
        val source = queries.getSource(id)
        if (source == null) {
            call.respond(HttpStatusCode.NotFound, ErrorDto("source_not_found", id.toString()))
            return@get
        }
        // the v1 `parts` (the sections, one release) and the v2 `units` (the whole tree)
        call.respond(source.toDto(queries.getSourceParts(id), queries.getSourceUnits(id)))
    }

    // Graph-primary, citation-bearing RAG (mart scope mandatory).
    post("/getContext") {
        val req = call.receive<ContextRequestDto>()
        if (req.notebookId.isBlank()) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorDto("notebook_id required", "mart scope is mandatory"),
            )
            return@post
        }
        // v1's top-level k/graphHops are the call's profile where its `profile` does not set them
        val profile =
            (req.profile ?: ProfileOverrides.EMPTY).let {
                it.copy(k = it.k ?: req.k, graphHops = it.graphHops ?: req.graphHops)
            }
        call.retrieving {
            val result =
                context.getContext(
                    ContextQuery(
                        notebookId = req.notebookId,
                        query = req.query,
                        conceptIds = req.conceptIds.filter { it.isNotBlank() },
                        includePages = req.includePages,
                        profile = profile,
                        vectorBoost = req.vectorBoost,
                        conceptSignal = req.conceptSignal?.toSignal(),
                    ),
                )
            call.respond(result.toDto())
        }
    }

    post("/findSimilar") {
        val req = call.receive<FindSimilarRequestDto>()
        if (req.notebookId.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, ErrorDto("notebook_id required"))
            return@post
        }
        call.retrieving {
            call.respond(context.findSimilar(req.notebookId, req.query, req.k, req.nodeKinds.toSet()).toDto())
        }
    }
}

/**
 * The marts. Their writes take the service identity, a 401 otherwise: `POST` (MartSync, and
 * docwh-mcp's `library.createNotebook`, which forwards with the service token once its own admin check passed — the
 * store validates no OBO token yet) and the profile `PUT` (MartSync writes the pack's `marts.yaml`). A create
 * never replaces an existing mart: 409 `notebook/exists`.
 */
fun Route.notebookRoutes(
    notebooks: NotebookService,
    identity: CallerIdentity,
) {
    route("/notebooks") {
        get {
            val scope = identity.notebookListScope(call)
            if (scope == null) {
                call.respond(HttpStatusCode.Unauthorized, ErrorDto("notebook_identity_required"))
                return@get
            }
            call.respond(notebooks.readings(scope).map { it.toDto() })
        }
        // The mart ACL (owner + visibility_roles) — the docwh-mcp RLS edge
        // fetches this to evaluate the visibility predicate before forwarding.
        // `?reading=walk` adds the walk fields; without it the record alone — the ACL the docwh-mcp
        // edge reads before every mart call, at its pre-G2 cost
        get("/{id}") {
            val walk =
                when (call.request.queryParameters["reading"]?.takeIf { it.isNotBlank() }) {
                    null -> false
                    "walk" -> true
                    else -> {
                        call.respond(HttpStatusCode.BadRequest, ErrorDto("invalid reading", "walk, or absent"))
                        return@get
                    }
                }
            val nb = call.parameters["id"]?.let { notebooks.reading(it, walk) }
            if (nb == null) {
                call.respond(HttpStatusCode.NotFound, ErrorDto("notebook_not_found"))
                return@get
            }
            call.respond(nb.toDto())
        }
        post {
            if (!call.serviceOrRefuse(identity, "POST /notebooks")) return@post
            val req = call.receive<NotebookCreateRequest>()
            call.retrieving {
                val created =
                    notebooks.create(
                        displayName = req.displayName,
                        ownerUserId = req.ownerUserId ?: FIXTURE_OWNER,
                        visibilityRoles = req.visibilityRoles,
                        id =
                            req.id ?: java.util.UUID
                                .randomUUID()
                                .toString(),
                        retrievalProfile = req.retrievalProfile ?: ProfileOverrides.EMPTY,
                    )
                call.respond(HttpStatusCode.Created, created.toDto())
            }
        }
        // The mart's retrieval profile: what the store holds, and its replacement (the pipeline writes it
        // from the pack's marts.yaml). A partial object; absent keys fall back to docwh.store.retrieval.*. Both answer
        // proto `RetrievalProfileResponse {profile, messages}`, `mmr` as its string.
        get("/{id}/retrievalProfile") {
            val nb = call.parameters["id"]?.let { notebooks.get(it) }
            if (nb == null) {
                call.respond(HttpStatusCode.NotFound, ErrorDto("notebook_not_found"))
                return@get
            }
            call.respondDx(
                HttpStatusCode.OK,
                RetrievalProfileResponseDto.serializer(),
                RetrievalProfileResponseDto(ProfileOverrides.parse(nb.retrievalProfile).normalized()),
            )
        }
        put("/{id}/retrievalProfile") {
            if (!call.serviceOrRefuse(identity, "PUT /notebooks/{id}/retrievalProfile")) return@put
            val id = call.parameters["id"].orEmpty()
            val profile = call.dxBody(ProfileOverrides.serializer()) ?: return@put
            call.retrieving {
                val stored = notebooks.setRetrievalProfile(id, profile)
                if (stored == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorDto("notebook_not_found", id))
                } else {
                    call.respondDx(
                        HttpStatusCode.OK,
                        RetrievalProfileResponseDto.serializer(),
                        RetrievalProfileResponseDto(stored),
                    )
                }
            }
        }
    }
}

fun Route.loadRoutes(
    ingestion: IngestionService,
    pageLoad: PageLoadService,
    identity: CallerIdentity,
) {
    // Internal write surface — docwh-pipeline-only (cluster-internal). `/load/source`
    // (mechanical landing) + `/load/pages` (the pipeline's compile step) are live; `/load/vectors`, the
    // pipeline's embed sink, is `vectorRoutes` (DxRoutes.kt).
    route("/load") {
        // The v2 body `{notebookId, source{…}, units: [{id: <negative local id>, parentId?, …}]}` →
        // `{sourceId, unitIds}`, the service identity's. The v1 `parts` body (docwh-pipeline v1, which sends
        // no bearer) is 410 `load/v1-retired` before any identity check, so a v1 caller reads why.
        post("/source") {
            val body =
                try {
                    Json.parseToJsonElement(call.receiveText()).jsonObject
                } catch (e: IllegalArgumentException) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorDto("invalid body", e.message?.lineSequence()?.first()),
                    )
                    return@post
                }
            if ("units" !in body && "source" !in body) {
                call.v1Retired()
                return@post
            }
            if (!call.serviceOrRefuse(identity, "POST /load/source (v2)")) return@post
            call.loadSourceV2(ingestion, body)
        }
        // the body is store.proto's LoadPagesRequest; its load key makes the write idempotent
        post("/pages") {
            val req = call.protoBody(LoadPagesRequest.newBuilder()) ?: return@post
            val pageIds =
                pageLoad.loadPages(
                    notebookId = req.notebookId,
                    pages =
                        req.pagesList.map { p ->
                            PageLoad(
                                localId = p.localId,
                                kind = p.kind,
                                title = p.title,
                                contentMd = p.contentMd,
                                derivedFromParts = p.derivedFromPartsList,
                                conceptRef =
                                    p.takeIf { it.hasConceptRef() }?.conceptRef?.let {
                                        ConceptRefInput(it.entityType, it.entityId, it.displayLabel, it.metadataQname)
                                    },
                            )
                        },
                    links =
                        req.linksList.map {
                            LinkLoad(
                                it.fromLocalId,
                                it.toLocalId,
                                it.edgeKind,
                                it.takeIf { l -> l.hasToPageId() }?.toPageId,
                            )
                        },
                    loadKey = req.loadKey,
                )
            call.respond(HttpStatusCode.Created, LoadPagesResponse(pageIds))
        }
    }
}

private suspend fun ApplicationCall.loadSourceV2(
    ingestion: IngestionService,
    body: kotlinx.serialization.json.JsonObject,
) {
    val req =
        try {
            DxReadJson.decodeFromJsonElement(LoadSourceV2Dto.serializer(), body)
        } catch (e: SerializationException) {
            respond(HttpStatusCode.BadRequest, ErrorDto("invalid body", e.message?.lineSequence()?.first()))
            return
        }
    if (req.notebookId.isBlank()) {
        respond(HttpStatusCode.BadRequest, ErrorDto("notebook_id required"))
        return
    }
    val units =
        req.units.map { u ->
            val kind = UnitKind.entries.firstOrNull { it.name == u.kind }
            if (kind == null) {
                respond(
                    HttpStatusCode.UnprocessableEntity,
                    ErrorDto("unit/tree", "unit ${u.id}: kind '${u.kind}' is not DOCUMENT | SECTION"),
                )
                return
            }
            NewUnit(u.id, u.parentId, u.idx, kind, u.contentText, u.metadata.toMetadata())
        }
    val source =
        NewSource(
            assetRef = req.source.assetRef,
            mimeType = req.source.mimeType.ifEmpty { "text/plain" },
            title = req.source.title,
            metadata = req.source.metadata.toMetadata(),
        )
    refusing {
        val result = ingestion.loadTree(req.notebookId, source, units)
        respondDx(
            HttpStatusCode.Created,
            LoadSourceV2ResponseDto.serializer(),
            LoadSourceV2ResponseDto(result.source.id, result.unitIds.mapKeys { it.key.toString() }),
        )
    }
}
