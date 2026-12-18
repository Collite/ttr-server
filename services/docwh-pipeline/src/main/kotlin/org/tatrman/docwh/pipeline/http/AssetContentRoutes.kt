// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.catalog.AssetRefusedException
import org.tatrman.docwh.pipeline.operator.OperationException
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.operator.ReadableAsset
import org.tatrman.docwh.pipeline.stage.AssetContent
import org.tatrman.docwh.pipeline.stage.StageObject
import org.tatrman.docwh.pipeline.stage.UnavailableStage
import java.util.concurrent.atomic.AtomicReference

private val log = LoggerFactory.getLogger("org.tatrman.docwh.pipeline.http.AssetContentRoutes")

/** The copy's one buffer: the handler never holds more of an asset than this. */
internal const val ASSET_CONTENT_BUFFER = 64 * 1024

/**
 * The asset's bytes, for the Studio's document viewer:
 *
 * | route | answers |
 * |---|---|
 * | `GET /v1/assets/{assetId}/content` | the staged bytes, unchanged |
 * | `GET /v1/assets/content?assetRef=` (or `?assetId=`; exactly one, else 400) | the same answer, by the stage key a store `Source` carries |
 *
 * An [OperatorAuth] caller (401 without one) who sees one of the asset's document's marts ([Operations.readableAsset]);
 * an unknown asset and one out of every mart are the same 404. The body is streamed from the stage through one
 * [ASSET_CONTENT_BUFFER] off the call thread, with `Content-Type` = the document's `mime_type`, `Content-Length`,
 * `ETag` = the stage's strong tag (assets are immutable), `Content-Disposition: inline; filename*=UTF-8''…` (RFC 8187)
 * and `X-Content-Type-Options: nosniff`. `If-None-Match` naming the tag (or `*`) is a 304. A catalogued asset the stage
 * cannot serve — its object gone, the stage without a client, a stage error — is a 502 `asset/stage-unavailable`: the
 * catalogue knows the asset, so a 404 would be a lie. No rendition, conversion or range in v1.
 * `docwh_pipeline_asset_content_total{outcome}` counts `ok · not_modified · not_found · stage_unavailable`.
 */
fun Route.assetContentRoutes(
    ops: Operations,
    auth: OperatorAuth,
    content: AssetContent,
    meters: MeterRegistry,
) {
    get("/v1/assets/{assetId}/content") {
        call.serveAsset(ops, auth, content, meters, call.parameters["assetId"].orEmpty(), null)
    }
    get("/v1/assets/content") {
        val q = call.request.queryParameters
        // presence by name, then the named value nonempty: `?assetId=x&assetRef=` names both and is a 400
        val one = listOf("assetId", "assetRef").singleOrNull { it in q }
        val value = one?.let { q[it] }
        if (value.isNullOrEmpty()) {
            if (auth.caller(call.request.headers[HttpHeaders.Authorization]) == null) {
                return@get call.refuse(HttpStatusCode.Unauthorized, "auth/bearer-required", "a bearer is required")
            }
            return@get call.refuse(
                HttpStatusCode.BadRequest,
                "asset/address-required",
                "exactly one of assetRef and assetId is required",
            )
        }
        if (one == "assetId") {
            call.serveAsset(ops, auth, content, meters, value, null)
        } else {
            call.serveAsset(ops, auth, content, meters, null, value)
        }
    }
}

private suspend fun ApplicationCall.serveAsset(
    ops: Operations,
    auth: OperatorAuth,
    content: AssetContent,
    meters: MeterRegistry,
    assetId: String?,
    assetRef: String?,
) {
    val caller =
        auth.caller(request.headers[HttpHeaders.Authorization])
            ?: return refuse(HttpStatusCode.Unauthorized, "auth/bearer-required", "a bearer is required")

    fun count(outcome: String) = meters.counter(METER, "outcome", outcome).increment()

    val asset: ReadableAsset =
        try {
            withContext(Dispatchers.IO) { ops.readableAsset(caller, assetId, assetRef) } // the catalogue's JDBC
        } catch (e: OperationException) {
            count("not_found")
            return refuse(httpOf(e.code), e.slug, e.message.orEmpty())
        }
    val obj: StageObject? =
        try {
            openOwned(content, asset.record.assetRef)
        } catch (e: CancellationException) {
            throw e // the caller went away: not a stage outage, and openOwned has released what it opened
        } catch (e: AssetRefusedException) {
            log.warn("asset {}: the stage refused the read ({})", asset.record.id, e.message)
            null
        } catch (e: Exception) {
            log.error("asset {}: the stage read failed", asset.record.id, e)
            null
        }
    if (obj == null) {
        log.warn("asset {} is catalogued but the stage cannot serve {}", asset.record.id, asset.record.assetRef)
        count("stage_unavailable")
        return refuse(HttpStatusCode.BadGateway, UnavailableStage.SLUG, "the stage cannot serve this asset")
    }

    // the handler owns obj until StagedBody.writeTo takes it; on every other way out — a 304, a cancellation before the
    // body is written, a failed respond — it is aborted here
    val body = StagedBody(obj, contentTypeOf(asset.mimeType))
    try {
        response.header(HttpHeaders.ETag, obj.etag)
        if (matches(request.headers[HttpHeaders.IfNoneMatch], obj.etag)) {
            obj.abort()
            count("not_modified")
            return respond(HttpStatusCode.NotModified)
        }
        response.header(HttpHeaders.ContentDisposition, inlineDisposition(asset.originalName))
        response.header("X-Content-Type-Options", "nosniff")
        respond(body)
        count("ok")
    } finally {
        if (!body.taken) obj.abort()
    }
}

/**
 * [AssetContent.open] on the IO pool, without losing what it opens: a cancellation that lands while the blocking open
 * runs makes `withContext` drop the block's result, so the object is kept aside and aborted before the cancellation
 * propagates.
 */
private suspend fun openOwned(
    content: AssetContent,
    assetRef: String,
): StageObject? {
    val opened = AtomicReference<StageObject?>()
    try {
        return withContext(Dispatchers.IO) { content.open(assetRef).also { opened.set(it) } }
    } catch (e: CancellationException) {
        opened.get()?.abort()
        throw e
    }
}

/** The staged object as the response body: copied through one buffer on the IO pool, aborted if the copy breaks off. */
private class StagedBody(
    private val obj: StageObject,
    override val contentType: ContentType,
) : OutgoingContent.WriteChannelContent() {
    override val contentLength: Long get() = obj.length

    /** Set when the engine starts writing the body: from then on [writeTo] closes or aborts [obj], not the handler. */
    @Volatile
    var taken = false
        private set

    override suspend fun writeTo(channel: ByteWriteChannel) {
        taken = true
        var whole = false
        try {
            withContext(Dispatchers.IO) {
                val buf = ByteArray(ASSET_CONTENT_BUFFER)
                while (true) {
                    val n = obj.stream.read(buf, 0, buf.size)
                    if (n < 0) break
                    channel.writeFully(buf, 0, n)
                }
            }
            whole = true
        } finally {
            if (whole) obj.close() else obj.abort()
        }
    }
}

/** RFC 9110 §13.1.2: `*`, or any listed tag — compared weakly, as If-None-Match is. */
internal fun matches(
    ifNoneMatch: String?,
    etag: String,
): Boolean {
    if (ifNoneMatch.isNullOrBlank()) return false
    val ours = etag.removePrefix("W/")
    return ifNoneMatch.split(',').map { it.trim() }.any { it == "*" || it.removePrefix("W/") == ours }
}

/** `inline; filename*=UTF-8''…` (RFC 6266 + RFC 8187): the name percent-encoded beyond the attr-chars, so it is ASCII. */
internal fun inlineDisposition(originalName: String): String {
    if (originalName.isBlank()) return "inline"
    val out = StringBuilder("inline; filename*=UTF-8''")
    for (b in originalName.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xff
        if (c < 128 && (c.toChar().isLetterOrDigit() || c.toChar() in ATTR_MARKS)) {
            out.append(c.toChar())
        } else {
            out.append('%').append(HEX[c shr 4]).append(HEX[c and 0xf])
        }
    }
    return out.toString()
}

private fun contentTypeOf(mimeType: String): ContentType =
    try {
        mimeType.takeIf { it.isNotBlank() }?.let(ContentType::parse) ?: ContentType.Application.OctetStream
    } catch (e: Exception) {
        log.warn("an asset's mime type '{}' does not parse: served as octet-stream", mimeType)
        ContentType.Application.OctetStream
    }

private const val METER = "docwh_pipeline_asset_content_total"
private const val ATTR_MARKS = "!#$&+-.^_`|~"
private const val HEX = "0123456789ABCDEF"
