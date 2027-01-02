// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.UnresolvedAddressException

/**
 * The thin (zero-logic) forward from a `library.*` MCP tool to a docwh-store HTTP
 * endpoint. Each tool maps its args to a [ForwardSpec]; the
 * forwarder issues the call carrying the caller OBO bearer. Only `getContext` may use
 * the configured retrieval upstream.
 */
data class ForwardSpec(
    val method: HttpMethod,
    /** The store path and query, already encoded ([storePath]). */
    val path: String,
    val body: JsonElement? = null,
    val useRetrievalUpstream: Boolean = false,
)

/** A tool argument the edge refuses before anything is forwarded (an MCP `isError` result, nothing sent). */
class InvalidArgException(
    message: String,
) : IllegalArgumentException(message)

/**
 * A store path built by Ktor from raw [segments] and [query] parameters, each one encoded. A segment
 * is one segment whatever it holds: a `/`, `?` or `#` in a caller's value is escaped, never read as structure — the
 * store trusts the URL's `notebookId` as the mart scope, so an id like `204?notebookId=B#` must not reach it as a
 * query.
 */
fun storePath(
    vararg segments: String,
    query: List<Pair<String, String>> = emptyList(),
): String =
    URLBuilder()
        .apply {
            appendPathSegments(segments.toList(), encodeSlash = true)
            query.forEach { (k, v) -> parameters.append(k, v) }
        }.build()
        .encodedPathAndQuery

data class ForwardResult(
    val status: Int,
    val body: String,
)

class LibraryForwarder(
    private val http: HttpClient,
    private val baseUrl: String,
    retrievalUpstream: String = "",
    private val retrievalDeadlineMs: Long = 1500,
) {
    private val upstream = retrievalUpstream.trim().trimEnd('/')
    private val log = LoggerFactory.getLogger(LibraryForwarder::class.java)

    init {
        require(retrievalDeadlineMs > 0) { "docwh.mcp.retrieval.deadline-ms must be positive" }
    }

    suspend fun forward(
        spec: ForwardSpec,
        bearer: String?,
    ): ForwardResult {
        if (!spec.useRetrievalUpstream || upstream.isEmpty()) return request(baseUrl, spec, bearer)

        val result =
            try {
                withTimeoutOrNull(retrievalDeadlineMs) { request(upstream, spec, bearer) }
            } catch (e: IOException) {
                log.debug("Retrieval upstream request failed ({})", e.javaClass.simpleName)
                null
            } catch (e: UnresolvedAddressException) {
                log.debug("Could not resolve the retrieval upstream hostname", e)
                null
            }
        if (result != null &&
            (
                result.status in 200..299 ||
                    result.status == HttpStatusCode.Unauthorized.value ||
                    result.status == HttpStatusCode.Forbidden.value
            )
        ) {
            return result
        }

        log.warn("Retrieval upstream unavailable (status {}); retrying docwh-store", result?.status)
        return request(baseUrl, spec, bearer).withPlaneOffNotice()
    }

    private suspend fun request(
        baseUrl: String,
        spec: ForwardSpec,
        bearer: String?,
    ): ForwardResult {
        val resp =
            http.request("$baseUrl${spec.path}") {
                method = spec.method
                bearer?.takeIf { it.isNotBlank() }?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                if (spec.body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(spec.body.toString())
                }
            }
        return ForwardResult(resp.status.value, resp.bodyAsText())
    }

    private fun ForwardResult.withPlaneOffNotice(): ForwardResult {
        if (status !in 200..299) return this
        val answer = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return this
        val messages = (answer["messages"] as? JsonArray).orEmpty()
        if (messages.any { (it as? JsonObject)?.get("code") == JsonPrimitive(CONCEPT_PLANE_OFF) }) return this

        val warning =
            buildJsonObject {
                put("severity", "WARNING")
                put("code", CONCEPT_PLANE_OFF)
                put("humanMessage", "The retrieval upstream was unavailable; docwh-store answered directly.")
                put("sourceFile", "")
            }
        return copy(body = JsonObject(answer + ("messages" to JsonArray(messages + warning))).toString())
    }

    private companion object {
        const val CONCEPT_PLANE_OFF = "retrieval/concept-plane-off"
    }
}

/**
 * The `library.*` tool → store-endpoint map. Pure arg
 * shaping; the store remains the only place with logic.
 */
object LibrarySpecs {
    private fun JsonObject.str(key: String): String =
        this[key]?.single(key) ?: throw InvalidArgException("missing '$key' arg")

    /** A single value as text, null for a JSON `null`; an object or a list is an [InvalidArgException]. */
    private fun JsonElement.single(key: String): String? =
        (this as? JsonPrimitive ?: throw InvalidArgException("invalid $key")).contentOrNull

    /** The mart that a call names must be one value, also where the args go on as the body: the RLS check reads it. */
    internal fun checkMart(args: JsonObject) {
        args["notebookId"]?.single("notebookId")
    }

    private val DIGITS = Regex("[0-9]+")

    /**
     * A node id: a JSON number, or a string of digits only (some MCP clients send `"204"`) — anything else is an
     * [InvalidArgException]. The tools' `"type": "integer"` is not enforced by the SDK, so this is the check.
     */
    private fun JsonObject.id(key: String = "id"): Long {
        val p = this[key] as? JsonPrimitive ?: throw InvalidArgException("invalid $key")
        val id = if (p.isString) p.content.takeIf { DIGITS.matches(it) }?.toLongOrNull() else p.longOrNull
        return id?.takeIf { it >= 0 } ?: throw InvalidArgException("invalid $key")
    }

    private fun JsonObject.inMart(vararg segments: String) =
        ForwardSpec(HttpMethod.Get, storePath(*segments, query = listOf("notebookId" to str("notebookId"))))

    /**
     * The `bearer` arg is an MCP-edge transport detail (it carries the OBO token
     * for RLS); it is NOT part of any store DTO. The store deserializes strictly,
     * so it must be stripped from the forwarded body or every authenticated call
     * 400s on an unknown key.
     */
    private fun JsonObject.body(): JsonObject = JsonObject(this.filterKeys { it != "bearer" })

    fun getContext(args: JsonObject) =
        ForwardSpec(HttpMethod.Post, "/getContext", args.body(), useRetrievalUpstream = true)

    fun search(args: JsonObject) = ForwardSpec(HttpMethod.Post, "/query", args.body())

    fun findSimilar(args: JsonObject) = ForwardSpec(HttpMethod.Post, "/findSimilar", args.body())

    fun getPage(args: JsonObject) = args.inMart("pages", args.id().toString())

    fun traverse(args: JsonObject) = ForwardSpec(HttpMethod.Post, "/traverse", args.body())

    fun getSource(args: JsonObject) = args.inMart("sources", args.id().toString())

    fun listNotebooks() = ForwardSpec(HttpMethod.Get, "/notebooks")

    fun createNotebook(args: JsonObject) = ForwardSpec(HttpMethod.Post, "/notebooks", args.body())

    /**
     * `GET /annotations` — the list filters ride as query parameters (the store's `ListAnnotationsRequest`);
     * a list arg is comma-joined, as the store splits it.
     */
    fun listAnnotations(args: JsonObject) =
        ForwardSpec(
            HttpMethod.Get,
            storePath(
                "annotations",
                query =
                    args.queryOf(
                        "notebookId",
                        "sourceId",
                        "unitId",
                        "types",
                        "producers",
                        "runId",
                        "activeOnly",
                        "pageSize",
                        "pageToken",
                    ),
            ),
        )

    /** `GET /pages`: the mart's pages, kind · title · id, paged. */
    fun listPages(args: JsonObject) =
        ForwardSpec(
            HttpMethod.Get,
            storePath("pages", query = args.queryOf("notebookId", "kind", "pageToken", "limit")),
        )

    /**
     * `GET /sources`' mart form: the mart's sources, title · id, paged. `documentId` is not one of
     * the tool's args, so the tool never reaches the document form.
     */
    fun listSources(args: JsonObject) =
        ForwardSpec(HttpMethod.Get, storePath("sources", query = args.queryOf("notebookId", "pageToken", "limit")))

    /** The named args as query parameters (absent and null left out); a list arg is comma-joined, as the store splits it. */
    private fun JsonObject.queryOf(vararg keys: String): List<Pair<String, String>> =
        keys.mapNotNull { key ->
            when (val v = this[key]) {
                null, is JsonNull -> null
                is JsonArray ->
                    // a null is refused, not left out: without it the filter would be a wider one
                    v
                        .joinToString(",") { it.single(key) ?: throw InvalidArgException("invalid $key") }
                        .takeIf { it.isNotEmpty() }
                        ?.let { key to it }
                else -> v.single(key)?.let { key to it }
            }
        }

    fun getAnnotation(args: JsonObject) = args.inMart("annotations", args.id().toString())

    fun getUnit(args: JsonObject) = args.inMart("units", args.id().toString())

    /** `GET /concepts/{qname}` — model-wide, no mart; the qname is one segment. */
    fun getConcept(args: JsonObject) = ForwardSpec(HttpMethod.Get, storePath("concepts", args.str("qname")))

    fun addToNotebook(args: JsonObject) =
        ForwardSpec(HttpMethod.Post, storePath("notebooks", args.str("notebookId"), "members"), args.body())
}
