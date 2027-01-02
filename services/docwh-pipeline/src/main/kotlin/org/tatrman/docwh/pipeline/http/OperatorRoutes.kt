// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import org.tatrman.docwh.compat.LegacyWarningJson
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Message
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.grpc.Status
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.errorNumber
import org.tatrman.docwh.pipeline.operator.Caller
import org.tatrman.docwh.pipeline.operator.OperationException
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.unexpectedError
import org.tatrman.docwh.pipeline.v1.EvaluateJobRequest
import org.tatrman.docwh.pipeline.v1.GetCatalogueRequest
import org.tatrman.docwh.pipeline.v1.GetGraphRequest
import org.tatrman.docwh.pipeline.v1.GetLineageRequest
import org.tatrman.docwh.pipeline.v1.GetPlanRequest
import org.tatrman.docwh.pipeline.v1.GetRunRequest
import org.tatrman.docwh.pipeline.v1.JobRequest
import org.tatrman.docwh.pipeline.v1.ListAssetsRequest
import org.tatrman.docwh.pipeline.v1.ListJobsRequest
import org.tatrman.docwh.pipeline.v1.ListProcessorsRequest
import org.tatrman.docwh.pipeline.v1.ListProcessorsResponse
import org.tatrman.docwh.pipeline.v1.ListRunsRequest
import org.tatrman.docwh.pipeline.v1.ProcessorRole
import org.tatrman.docwh.pipeline.v1.PromoteJobRequest
import org.tatrman.docwh.pipeline.v1.PromoteRunRequest
import org.tatrman.docwh.pipeline.v1.ReprocessRequest
import org.tatrman.docwh.pipeline.v1.RetryPlanRequest
import org.tatrman.docwh.pipeline.v1.RetryStepRequest
import org.tatrman.docwh.store.v1.RunVisibility

private val log = LoggerFactory.getLogger("org.tatrman.docwh.pipeline.http.OperatorRoutes")

/**
 * The operator REST mirror — every answer is [Operations]', the gRPC service's
 * own, as proto JSON with int64 as numbers ([ProtoJson]). A bearer is required ([OperatorAuth]): the service identity
 * or a Keycloak token; reads are filtered by the caller's marts (a document is visible iff one of its `Context.marts`
 * is), writes need `docwh-operator`. Ids that hold a `/` (a run `<step>/<attempt>`, a subject plan
 * `subject:<id>/<generation>`) are sent URL-escaped. A refusal is `{error: <slug>, detail}` with the status's HTTP twin.
 *
 * | route | answers |
 * |---|---|
 * | `GET /v1/processors?host=&feed=&role=` | `ListProcessorsResponse` (docproc keeps `host == docproc`) |
 * | `GET /v1/processors/{family}?versionHash=` | one immutable `Processor` by hash (a queued step's, not only the loaded one) |
 * | `GET /v1/registry/{version}` | `{version, types: [{key, tier, schemaJson, unitLevel, feedsRecords}]}` |
 * | `GET /v1/graph/{feed}` · `GET /v1/plans/{id}` · `GET /v1/plans/{id}/graph` | `Graph` · `Plan` · the plan's pinned `Graph` |
 * | `GET /v1/bundles/{ref}` | split's staged bundle `{annotations: […]}` — the service identity only |
 * | `GET /v1/runs` · `GET /v1/runs/{id}` · `GET /v1/runs/{id}/artefact` | `ListRunsResponse` · `Run` · its `ProtocolDocument` |
 * | `POST /v1/reprocess` · `POST /v1/runs/{id}/promote` | `ReprocessingJob` · `Run` |
 * | `GET /v1/jobs` · `GET /v1/jobs/{id}` · `GET /v1/jobs/{id}/affected` | `ListJobsResponse` · `ReprocessingJob` · `AffectedSet` |
 * | `POST /v1/jobs/{id}/{approve,promote,abort}` · `POST /v1/jobs/{id}/evaluation` | `ReprocessingJob` |
 * | `POST /v1/plans/{id}/retry` · `POST /v1/steps/{id}/retry` | `Plan` |
 * | `POST /v1/subjects/retire-earlier` `{dryRun, subjectIds?}` | `{dryRun, retired: [{subjectId, family, round, runId, by}]}` — a person only |
 * | `POST /v1/documents/{id}/withdraw` `{reason, prepareRebuild?}` | `{documentId, versions, state, alreadyWithdrawn, removed, kept, reversible, rebuild}` — a person only |
 * | `GET /v1/catalogue?feed=&limit=` · `GET /v1/lineage/{assetId}` · `GET /v1/assets` | `GetCatalogueResponse` · `Lineage` · `ListAssetsResponse` |
 * | `GET /v1/assets/{assetId}/content` · `GET /v1/assets/content?assetRef=` | the asset's staged bytes, streamed (`AssetContentRoutes.kt`) |
 */
fun Route.operatorRoutes(
    ops: Operations,
    auth: OperatorAuth,
) {
    get("/v1/processors") {
        call.answer(auth) {
            val q = call.request.queryParameters
            val all = ops.listProcessors(ListProcessorsRequest.newBuilder().setFeed(q["feed"].orEmpty()).build())
            val role =
                q["role"]?.let { r ->
                    ProcessorRole.entries.firstOrNull {
                        it.name.equals("ROLE_$r", ignoreCase = true) ||
                            it.name == r
                    }
                }
            ListProcessorsResponse
                .newBuilder()
                .addAllProcessors(
                    all.processorsList.filter { p ->
                        q["host"].let { it == null || p.host == it } &&
                            (role == null || p.role == role)
                    },
                ).addAllMessages(all.messagesList)
                .build()
        }
    }
    get("/v1/processors/{family}") {
        call.answer(auth) {
            ops.processor(call.parameters["family"].orEmpty(), call.request.queryParameters["versionHash"].orEmpty())
        }
    }
    get("/v1/registry/{version}") { call.raw(auth) { ops.registry(call.parameters["version"].orEmpty()) } }
    get("/v1/graph/{feed}") {
        call.answer(
            auth,
        ) { ops.getGraph(GetGraphRequest.newBuilder().setFeed(call.parameters["feed"].orEmpty()).build()) }
    }
    get("/v1/plans/{id}") {
        call.answer(
            auth,
        ) { c -> ops.getPlan(c, GetPlanRequest.newBuilder().setPlanId(call.parameters["id"].orEmpty()).build()) }
    }
    get("/v1/plans/{id}/graph") { call.answer(auth) { c -> ops.planGraph(c, call.parameters["id"].orEmpty()) } }
    post("/v1/plans/{id}/retry") {
        call.answer(
            auth,
        ) { c -> ops.retryPlan(c, RetryPlanRequest.newBuilder().setPlanId(call.parameters["id"].orEmpty()).build()) }
    }
    post("/v1/steps/{id}/retry") {
        call.answer(
            auth,
        ) { c -> ops.retryStep(c, RetryStepRequest.newBuilder().setStepId(call.parameters["id"].orEmpty()).build()) }
    }
    get("/v1/bundles/{ref}") { call.raw(auth) { c -> ops.bundle(c, call.parameters["ref"].orEmpty()) } }
    get("/v1/runs") {
        call.answer(auth) { c ->
            val q = call.request.queryParameters
            ops.listRuns(
                c,
                ListRunsRequest
                    .newBuilder()
                    .setDocumentId(q["documentId"].orEmpty())
                    .setFamily(q["family"].orEmpty())
                    .setVisibility(
                        q["visibility"]?.let { v -> RunVisibility.entries.firstOrNull { it.name == v } }
                            ?: RunVisibility.RUN_VISIBILITY_UNSPECIFIED,
                    ).setPageSize(q["pageSize"]?.toIntOrNull() ?: 0)
                    .setPageToken(q["pageToken"].orEmpty())
                    .build(),
            )
        }
    }
    get("/v1/runs/{id}") {
        call.answer(
            auth,
        ) { c -> ops.getRun(c, GetRunRequest.newBuilder().setRunId(call.parameters["id"].orEmpty()).build()) }
    }
    get("/v1/runs/{id}/artefact") { call.raw(auth) { c -> ops.artefact(c, call.parameters["id"].orEmpty()) } }
    post("/v1/runs/{id}/promote") {
        call.answer(
            auth,
        ) { c -> ops.promoteRun(c, PromoteRunRequest.newBuilder().setRunId(call.parameters["id"].orEmpty()).build()) }
    }
    post("/v1/subjects/retire-earlier") {
        val body = call.receiveText()
        call.raw(auth) { c -> ops.retireEarlierRounds(c, body) }
    }
    post("/v1/documents/{id}/withdraw") {
        val body = call.receiveText()
        call.raw(auth) { c ->
            val o = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            val reason = runCatching { o?.get("reason")?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()
            // absent = true; present, only a JSON boolean — never read as "no" from a string or a number
            val prepare =
                when (val v = o?.get("prepareRebuild")) {
                    null -> true
                    else -> (v as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                } ?: throw OperationException(
                    Status.Code.INVALID_ARGUMENT,
                    "withdraw/request",
                    "prepareRebuild, when given, is a JSON boolean",
                )
            ops.withdrawDocument(c, call.parameters["id"].orEmpty(), reason, prepare)
        }
    }
    post("/v1/reprocess") {
        val body = call.receiveText()
        call.answer(
            auth,
            HttpStatusCode.Created,
        ) { c -> ops.reprocess(c, parse(body, ReprocessRequest.newBuilder()).build()) }
    }
    get("/v1/jobs") {
        call.answer(auth) { c ->
            ops.listJobs(
                c,
                ListJobsRequest
                    .newBuilder()
                    .setLimit(
                        call.request.queryParameters["limit"]?.toIntOrNull() ?: 0,
                    ).build(),
            )
        }
    }
    get("/v1/jobs/{id}") { call.answer(auth) { c -> ops.getJob(c, job(call)) } }
    get("/v1/jobs/{id}/affected") { call.answer(auth) { c -> ops.getAffectedSet(c, job(call)) } }
    post("/v1/jobs/{id}/approve") { call.answer(auth) { c -> ops.approveJob(c, job(call)) } }
    post("/v1/jobs/{id}/abort") { call.answer(auth) { c -> ops.abortJob(c, job(call)) } }
    post("/v1/jobs/{id}/promote") {
        call.answer(
            auth,
        ) { c -> ops.promoteJob(c, PromoteJobRequest.newBuilder().setJobId(call.parameters["id"].orEmpty()).build()) }
    }
    post("/v1/jobs/{id}/evaluation") {
        val body = call.receiveText()
        call.answer(auth) { c ->
            ops.evaluateJob(
                c,
                parse(body, EvaluateJobRequest.newBuilder()).setJobId(call.parameters["id"].orEmpty()).build(),
            )
        }
    }
    get("/v1/catalogue") {
        call.answer(auth) { c ->
            val q = call.request.queryParameters
            ops.getCatalogue(
                c,
                GetCatalogueRequest
                    .newBuilder()
                    .setFeed(q["feed"].orEmpty())
                    .setLimit(
                        q["limit"]?.toIntOrNull() ?: 0,
                    ).build(),
            )
        }
    }
    get("/v1/lineage/{assetId}") {
        call.answer(
            auth,
        ) { c ->
            ops.getLineage(
                c,
                GetLineageRequest.newBuilder().setAssetId(call.parameters["assetId"].orEmpty()).build(),
            )
        }
    }
    get("/v1/assets") {
        call.answer(auth) { c ->
            val q = call.request.queryParameters
            ops.listAssets(
                c,
                ListAssetsRequest
                    .newBuilder()
                    .setSourceFeed(q["feed"].orEmpty())
                    .setLimit(
                        q["limit"]?.toIntOrNull() ?: 0,
                    ).build(),
            )
        }
    }
}

private fun job(call: ApplicationCall) = JobRequest.newBuilder().setJobId(call.parameters["id"].orEmpty()).build()

private fun <B : Message.Builder> parse(
    body: String,
    builder: B,
): B {
    try {
        if (body.isNotBlank()) ProtoJson.parser.merge(body, builder)
    } catch (e: InvalidProtocolBufferException) {
        throw OperationException(io.grpc.Status.Code.INVALID_ARGUMENT, "request/json", e.message.orEmpty())
    }
    return builder
}

/** Resolve the caller (401 without one), run [block] off the call thread, answer its message as proto JSON. */
private suspend fun ApplicationCall.answer(
    auth: OperatorAuth,
    status: HttpStatusCode = HttpStatusCode.OK,
    block: (Caller) -> Message,
) = respond(auth, status) { ProtoJson.print(LegacyWarningJson.project(block(it))) }

/** As [answer], for an answer that is JSON already (the registry, a bundle, an artefact). */
private suspend fun ApplicationCall.raw(
    auth: OperatorAuth,
    block: (Caller) -> String,
) = respond(auth, HttpStatusCode.OK, block)

private suspend fun ApplicationCall.respond(
    auth: OperatorAuth,
    status: HttpStatusCode,
    block: (Caller) -> String,
) {
    val caller =
        auth.caller(request.headers[HttpHeaders.Authorization])
            ?: return refuse(HttpStatusCode.Unauthorized, "auth/bearer-required", "a bearer is required")
    try {
        respondText(withContext(Dispatchers.IO) { block(caller) }, ContentType.Application.Json, status)
    } catch (e: OperationException) {
        refuse(e.http?.let(HttpStatusCode::fromValue) ?: httpOf(e.code), e.slug, e.message.orEmpty())
    } catch (e: Exception) {
        val number = errorNumber()
        log.error("{} {} failed (number {})", request.local.method.value, request.local.uri, number, e)
        refuse(HttpStatusCode.InternalServerError, "operator/internal", unexpectedError(number))
    }
}
