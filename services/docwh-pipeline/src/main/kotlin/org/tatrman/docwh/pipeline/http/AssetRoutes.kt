// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import org.tatrman.docwh.compat.LegacyWarningJson
import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.util.JsonFormat
import io.grpc.Status
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import io.ktor.http.HttpHeaders
import org.tatrman.docwh.pipeline.errorNumber
import org.tatrman.docwh.pipeline.operator.OperationException
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.unexpectedError
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest

private val log = LoggerFactory.getLogger("org.tatrman.docwh.pipeline.http.AssetRoutes")

/**
 * `POST /v1/assets` — the REST mirror of `RegisterAsset`, the same handler: a multipart body with a
 * `document` part — the `RegisterAssetRequest` as proto JSON without the bytes (`{document, contentRef?,
 * initialBundle?}`, the shape of a PX `registrations/<doc>.json`) — and a `content` part with the raw bytes (absent when
 * `contentRef` names a staged key). Answers the `Asset` as proto JSON (201); a refusal is `{error: <slug>, detail}`
 * with the gRPC status's HTTP twin. A write on the operator surface requires a bearer of `docwh-operator` (or the
 * service identity), else 401/403 ([OperatorAuth]).
 */
fun Route.assetRoutes(
    ops: Operations,
    auth: OperatorAuth,
) {
    post("/v1/assets") {
        val caller =
            auth.caller(call.request.headers[HttpHeaders.Authorization])
                ?: return@post call.refuse(HttpStatusCode.Unauthorized, "auth/bearer-required", "a bearer is required")
        var documentJson: String? = null
        var content: ByteArray? = null
        call.receiveMultipart(formFieldLimit = MAX_PART).forEachPart { part ->
            when (part.name) {
                "document" ->
                    documentJson =
                        when (part) {
                            is PartData.FormItem -> part.value
                            is PartData.FileItem ->
                                part
                                    .provider()
                                    .readRemaining()
                                    .readByteArray()
                                    .decodeToString()
                            else -> null
                        }
                "content" ->
                    content =
                        when (part) {
                            is PartData.FileItem -> part.provider().readRemaining().readByteArray()
                            is PartData.FormItem -> part.value.toByteArray()
                            else -> null
                        }
            }
            part.dispose()
        }
        val json =
            documentJson
                ?: return@post call.refuse(
                    HttpStatusCode.BadRequest,
                    "asset/document-required",
                    "a `document` part is required",
                )
        val builder = RegisterAssetRequest.newBuilder()
        try {
            JsonFormat.parser().merge(json, builder)
        } catch (e: InvalidProtocolBufferException) {
            return@post call.refuse(HttpStatusCode.BadRequest, "asset/document-json", e.message.orEmpty())
        }
        content?.let { builder.content = ByteString.copyFrom(it) }
        try {
            // blocking: the catalogue's and the pipeline DB's JDBC, the stage's S3 put — off the call thread
            val asset = withContext(Dispatchers.IO) { ops.registerAsset(caller, builder.build()) }
            call.respondText(
                ProtoJson.print(LegacyWarningJson.project(asset)),
                ContentType.Application.Json,
                HttpStatusCode.Created,
            )
        } catch (e: OperationException) {
            call.refuse(httpOf(e.code), e.slug, e.message.orEmpty())
        } catch (e: Exception) {
            val number = errorNumber()
            log.error("POST /v1/assets failed (number {})", number, e)
            call.refuse(HttpStatusCode.InternalServerError, "asset/internal", unexpectedError(number))
        }
    }
}

internal suspend fun ApplicationCall.refuse(
    status: HttpStatusCode,
    slug: String,
    detail: String,
) = respondText(
    buildJsonObject {
        put("error", slug)
        put("detail", detail)
    }.toString(),
    ContentType.Application.Json,
    status,
)

internal fun httpOf(code: Status.Code): HttpStatusCode =
    when (code) {
        Status.Code.INVALID_ARGUMENT -> HttpStatusCode.BadRequest
        Status.Code.NOT_FOUND -> HttpStatusCode.NotFound
        Status.Code.ALREADY_EXISTS -> HttpStatusCode.Conflict
        Status.Code.FAILED_PRECONDITION -> HttpStatusCode.Conflict
        Status.Code.PERMISSION_DENIED -> HttpStatusCode.Forbidden
        Status.Code.UNAUTHENTICATED -> HttpStatusCode.Unauthorized
        Status.Code.UNAVAILABLE -> HttpStatusCode.ServiceUnavailable
        else -> HttpStatusCode.InternalServerError
    }

private const val MAX_PART = 32L * 1024 * 1024
