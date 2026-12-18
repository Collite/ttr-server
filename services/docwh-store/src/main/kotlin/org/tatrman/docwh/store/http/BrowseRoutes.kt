// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.relational.MartListing
import org.tatrman.docwh.store.adapters.relational.PageSummary
import org.tatrman.docwh.store.bench.GraphArm
import org.tatrman.docwh.store.concepts.ConceptMirror
import org.tatrman.docwh.store.concepts.ConceptSourceException
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.service.BrowseService
import org.tatrman.docwh.store.service.GraphMigrationService
import org.tatrman.docwh.store.service.LoadNotice
import org.tatrman.docwh.store.service.PageView
import org.tatrman.docwh.store.service.ReachInput
import org.tatrman.docwh.store.service.ReachView
import org.tatrman.docwh.store.service.ReadScope
import org.tatrman.docwh.store.service.TitledNode
import org.tatrman.docwh.store.service.TraverseInput
import org.tatrman.docwh.store.service.TraverseView
import org.tatrman.dx.protocol.DxReadJson

/**
 * The browse surface: `GET /pages?notebookId=&kind=&pageToken=&limit=` (the
 * mart's pages), `GET /pages/{id}?notebookId=`, `POST /traverse`
 * (`TraverseRequest`, its mart in `notebookId`; each node with its `distance`), `POST /graph/reach`
 * (`ReachRequest`: several concepts' reach in one read, each bounded as a traverse), `GET /concepts/{qname}`. Mart
 * scope as for the unit reads: an OBO caller names its mart (else 400), the service identity may read across marts,
 * and outside the mart is a 404. A concept is vocabulary, not mart data: `GET /concepts/{qname}` takes no
 * mart.
 */
fun Route.browseRoutes(
    browse: BrowseService,
    identity: CallerIdentity,
) {
    // SC K-3: the mart's pages, kind · title · id, paged — always one mart's, the service identity's too
    get("/pages") {
        val p = call.request.queryParameters
        val notebookId = call.martOfListOrRefuse() ?: return@get
        val kind =
            p["kind"]?.takeIf { it.isNotBlank() }?.let { k ->
                k.takeIf { it in PAGE_KINDS } ?: run {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorDto("invalid kind", "ENTITY | CONCEPT | SUMMARY | OVERVIEW"),
                    )
                    return@get
                }
            }
        val limit = call.listLimitOrRefuse() ?: return@get
        val after =
            try {
                PageTokens.pageKey(p["pageToken"])
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ErrorDto("page_token invalid", e.message))
                return@get
            }
        call.reading {
            val listing = browse.pages(notebookId, kind, after, limit)
            call.respondDx(
                HttpStatusCode.OK,
                ListPagesResponseDto.serializer(),
                ListPagesResponseDto(listing.pages.map { it.toDto() }, PageTokens.ofPage(listing.next)),
            )
        }
    }
    get("/pages/{id}") {
        val id = call.longParam("id") ?: return@get
        val scope = call.scopeOrRefuse(identity) ?: return@get
        call.reading { call.respondDx(HttpStatusCode.OK, PageDto.serializer(), browse.page(id, scope).toDto()) }
    }
    post("/traverse") {
        val req = call.dxBody(TraverseRequestDto.serializer()) ?: return@post
        val input = call.traverseInputOrRefuse(req) ?: return@post
        val scope = call.scopeOfBodyOrRefuse(identity, req.notebookId) ?: return@post
        // a walk too wide is a 400 `traverse/too-wide`
        call.reading {
            call.refusing {
                call.respondDx(HttpStatusCode.OK, TraverseResultDto.serializer(), browse.traverse(input, scope).toDto())
            }
        }
    }
    // Several concepts' reach in one read — a traverse's bounds per concept
    post("/graph/reach") {
        val req = call.dxBody(ReachRequestDto.serializer()) ?: return@post
        val hops = call.hopsOrRefuse(req.hops) ?: return@post
        val edges = call.edgesOrRefuse(req.edges) ?: return@post
        val scope = call.scopeOfBodyOrRefuse(identity, req.notebookId) ?: return@post
        call.reading {
            call.refusing {
                val view = browse.reach(ReachInput(req.concepts, edges, hops, req.includePages ?: true), scope)
                call.respondDx(HttpStatusCode.OK, ReachResultDto.serializer(), view.toDto())
            }
        }
    }
    get("/concepts/{qname}") {
        val qname = call.parameters["qname"].orEmpty()
        call.reading { call.respondDx(HttpStatusCode.OK, ConceptDto.serializer(), browse.concept(qname).toDto()) }
    }
}

/**
 * The graph's admin writes: `POST /admin/refreshConcepts` (`RefreshConceptsRequest`, an empty body =
 * the source's current snapshot) and `POST /admin/migrateGraph?to=age|adjacency` (`to` required: the standby arm). Unlike the v1 admin routes, which take no bearer (`/admin/embedSource`, which docwh-pipeline v1 called and
 * which is 410 since 0.11.11, and the ops-called `/admin/backfillEmbeddings`), these are new and have no such caller:
 * they take the service identity (a 401 otherwise).
 * [mirror] is null where no concept source is configured, [migration] where the store has one graph arm (the memory
 * profile) — each a 409.
 */
fun Route.graphAdminRoutes(
    mirror: ConceptMirror?,
    migration: GraphMigrationService?,
    identity: CallerIdentity,
) {
    post("/admin/refreshConcepts") {
        if (!call.serviceOrRefuse(identity, "POST /admin/refreshConcepts")) return@post
        val text = call.receiveText()
        val snapshotId =
            if (text.isBlank()) {
                null
            } else {
                try {
                    DxReadJson
                        .decodeFromString(
                            RefreshConceptsRequestDto.serializer(),
                            text,
                        ).snapshotId
                        .ifBlank { null }
                } catch (e: IllegalArgumentException) {
                    // kotlinx's SerializationException is one
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorDto("invalid body", e.message?.lineSequence()?.first()),
                    )
                    return@post
                }
            }
        if (mirror == null) {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorDto("concepts/no-source", "docwh.store.concepts.source is not configured"),
            )
            return@post
        }
        try {
            val r = mirror.refresh(snapshotId)
            call.respondDx(
                HttpStatusCode.OK,
                RefreshConceptsResponseDto.serializer(),
                RefreshConceptsResponseDto(
                    r.snapshotId,
                    r.unchanged,
                    r.upserted,
                    r.kept,
                    r.skippedEdges,
                    r.removedEdges,
                    r.linked,
                ),
            )
        } catch (e: ConceptSourceException) {
            call.respond(HttpStatusCode.ServiceUnavailable, ErrorDto("concepts/source-unavailable", e.message))
        }
    }
    post("/admin/migrateGraph") {
        if (!call.serviceOrRefuse(identity, "POST /admin/migrateGraph")) return@post
        val to =
            when (call.request.queryParameters["to"]) {
                "age" -> GraphArm.AGE
                "adjacency" -> GraphArm.ADJACENCY
                else -> {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorDto("invalid to", "age | adjacency — required: the standby arm to copy into"),
                    )
                    return@post
                }
            }
        if (migration == null) {
            call.respond(
                HttpStatusCode.Conflict,
                ErrorDto("graph/migrate-unavailable", "the memory profile has one graph arm"),
            )
            return@post
        }
        call.refusing {
            val r = migration.migrate(to)
            call.respondDx(
                HttpStatusCode.OK,
                MigrateGraphResponseDto.serializer(),
                MigrateGraphResponseDto(
                    to.name.lowercase(),
                    r.nodes,
                    r.edges,
                    r.skippedOutsideEndpointSchema,
                    r.removed,
                ),
            )
        }
    }
}

/** The request as the service takes it, or null after a 400: one start, 1..3 hops (0 = 2), known edge kinds. */
private suspend fun ApplicationCall.traverseInputOrRefuse(req: TraverseRequestDto): TraverseInput? {
    val fromNode = req.fromNodeId.takeIf { it != 0L }
    val fromQname = req.fromQname.ifBlank { null }
    if ((fromNode == null) == (fromQname == null)) {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid start", "name one of fromNodeId or fromQname"))
        return null
    }
    val hops = hopsOrRefuse(req.hops) ?: return null
    val edges = edgesOrRefuse(req.edges) ?: return null
    return TraverseInput(fromNode, fromQname, edges, hops)
}

/**
 * A walk body's mart scope (`/traverse`, `/graph/reach`): its `notebookId`, else the query's; an OBO caller without one
 * is a 400 and null.
 */
private suspend fun ApplicationCall.scopeOfBodyOrRefuse(
    identity: CallerIdentity,
    notebookId: String,
): ReadScope? =
    identity.scope(this, notebookId.ifBlank { request.queryParameters["notebookId"] }) ?: run {
        respond(
            HttpStatusCode.BadRequest,
            ErrorDto("notebook_id required", "mart scope is mandatory for an OBO caller"),
        )
        null
    }

/** A walk's hops: 1..3, 0 = 2 (not a reading's `graphHops` 0, which means do not walk); else null after a 400. */
private suspend fun ApplicationCall.hopsOrRefuse(requested: Int): Int? {
    val hops = if (requested == 0) DEFAULT_HOPS else requested
    if (hops !in 1..BrowseService.MAX_HOPS) {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid hops", "1..${BrowseService.MAX_HOPS}"))
        return null
    }
    return hops
}

/** A walk's edge kinds by name (empty = every kind); else null after a 400 naming the unknown one. */
private suspend fun ApplicationCall.edgesOrRefuse(names: List<String>): Set<GraphEdgeKind>? =
    names
        .map { name ->
            GraphEdgeKind.entries.firstOrNull { it.name == name } ?: run {
                respond(HttpStatusCode.BadRequest, ErrorDto("invalid edge kind", name))
                return null
            }
        }.toSet()

private const val DEFAULT_HOPS = 2

private val PAGE_KINDS = MartListing.PAGE_KINDS.toSet()

/**
 * A mart listing's mart (SC K-3): `notebookId`, mandatory for every caller — a list is one mart's, never the corpus —
 * or null after a 400.
 */
internal suspend fun ApplicationCall.martOfListOrRefuse(): String? =
    request.queryParameters["notebookId"]?.takeIf { it.isNotBlank() } ?: run {
        respond(HttpStatusCode.BadRequest, ErrorDto("notebook_id required", "a listing is one mart's"))
        null
    }

/** A mart listing's `limit`: absent = 0 (the default), a non-negative integer, else null after a 400. */
internal suspend fun ApplicationCall.listLimitOrRefuse(): Int? {
    val raw = request.queryParameters["limit"]?.takeIf { it.isNotBlank() } ?: return 0
    return raw.toIntOrNull()?.takeIf { it >= 0 } ?: run {
        respond(HttpStatusCode.BadRequest, ErrorDto("invalid limit", "a non-negative integer; 0 = 100, at most 200"))
        null
    }
}

private fun pageKindOf(stored: String) = stored.takeIf { it in PAGE_KINDS } ?: "PAGE_KIND_UNSPECIFIED"

private fun conceptRefOf(json: String?): ConceptRefDto? =
    json?.let {
        val o = Json.parseToJsonElement(it).jsonObject

        fun field(name: String) = o[name]?.jsonPrimitive?.content.orEmpty()
        ConceptRefDto(field("entityType"), field("entityId"), field("displayLabel"), field("metadataQname"))
    }

internal fun PageSummary.toDto() = PageSummaryDto(id, pageKindOf(kind), title, conceptRefOf(conceptRef), updatedAt)

internal fun LoadNotice.toDto() = ResponseMessageDto(severity = "WARNING", code = code, humanMessage = message)

internal fun ConceptRecord.toDto() = ConceptDto(qname, kind, labels, "CONCEPT_${status.name}", snapshotId)

internal fun PageView.toDto() =
    PageDto(
        id = page.id,
        kind = pageKindOf(page.kind),
        title = page.title,
        contentMd = page.contentMd,
        conceptRef = conceptRefOf(page.conceptRef),
        derivedFromParts = derivedFromUnits,
        updatedAt = page.updatedAt,
    )

internal fun TraverseView.toDto() =
    TraverseResultDto(
        nodes = nodes.map { it.toDto() },
        edges = edges.map { it.toDto() },
        start = start.toDto(),
        messages = notices.map { it.toDto() },
    )

private fun TitledNode.toDto() = GraphNodeDto(node.id, node.kind, title, node.qname.orEmpty(), distance)

internal fun ReachView.toDto() =
    ReachResultDto(
        concepts =
            concepts.map { c ->
                ConceptReachDto(
                    c.concept,
                    c.nodes.map { (n, d) -> GraphNodeDto(n.id, n.kind, "", n.qname.orEmpty(), d) },
                    c.directCount,
                )
            },
        nodeCount = nodeCount,
        messages = notices.map { it.toDto() },
    )

private fun GraphEdgeRef.toDto() =
    GraphEdgeDto(from.id, to.id, kind.name, weight, from.qname.orEmpty(), to.qname.orEmpty())
