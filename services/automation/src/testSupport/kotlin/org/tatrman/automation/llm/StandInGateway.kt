// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * An LLM gateway for specs. It gives the answers that were set, in their order, then what [answering] makes of a prompt, and
 * keeps what it was asked.
 */
class StandInGateway : AutoCloseable {
    class Asked(
        val path: String,
        val headers: Map<String, String?>,
        val body: String,
    ) {
        private val request: JsonObject get() = Json.parseToJsonElement(body).jsonObject

        val prompt: String
            get() =
                (request.getValue("messages") as JsonArray)
                    .single()
                    .jsonObject
                    .getValue("content")
                    .jsonPrimitive.content

        /** SHA-256 of the schema's bytes as they arrived. */
        val form: String
            get() {
                // A quote in the prompt is written with a backslash before it.
                val schema = body.substringAfter("\"strict\":true,\"schema\":", "").removeSuffix("}}}")
                check(Json.parseToJsonElement(schema) == schema()) { "the schema is not where it was looked for" }
                val sum = MessageDigest.getInstance("SHA-256").digest(schema.toByteArray())
                return "sha256:${HexFormat.of().formatHex(sum)}"
            }

        fun schema(): JsonObject =
            listOf(
                "response_format",
                "json_schema",
                "schema",
            ).fold(request) { at, name -> at.getValue(name).jsonObject }
    }

    private class Reply(
        val status: Int,
        val body: String,
        val headers: List<Pair<String, String>> = emptyList(),
        val after: Duration = Duration.ZERO,
        /** Whether the headers come at once and only the body after so long. */
        val begun: Boolean = false,
    )

    private val replies = ConcurrentLinkedQueue<Reply>()

    /** The content of the answer to a prompt, when none is set. */
    @Volatile
    var answering: ((String) -> String)? = null

    val asked = CopyOnWriteArrayList<Asked>()
    private val under = AtomicInteger()

    /** The most requests that were under way together. */
    val together = AtomicInteger()
    private val threads = Executors.newCachedThreadPool()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also { server ->
            server.executor = threads
            server.createContext("/") { exchange ->
                exchange.use {
                    together.accumulateAndGet(under.incrementAndGet(), ::maxOf)
                    try {
                        val headers = SEEN.associateWith { exchange.requestHeaders.getFirst(it) }
                        val question =
                            Asked(exchange.requestURI.path, headers, exchange.requestBody.readBytes().decodeToString())
                        asked += question
                        val reply =
                            replies.poll() ?: Reply(200, content(checkNotNull(answering).invoke(question.prompt)))
                        if (!reply.begun) Thread.sleep(reply.after)
                        reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
                        val bytes = reply.body.toByteArray()
                        exchange.sendResponseHeaders(reply.status, bytes.size.toLong().takeIf { it > 0 } ?: -1)
                        if (reply.begun) Thread.sleep(reply.after)
                        exchange.responseBody.write(bytes)
                    } finally {
                        under.decrementAndGet()
                    }
                }
            }
            server.start()
        }

    val url = "http://127.0.0.1:${server.address.port}"
    val client = LlmGateway(LlmConfig.of(url, "ttrk-key", "orders-1")!!)

    fun says(
        content: String,
        vararg headers: Pair<String, String>,
    ) = answers(200, content(content), *headers)

    fun answers(
        status: Int,
        body: String,
        vararg headers: Pair<String, String>,
    ) {
        replies += Reply(status, body, headers.toList())
    }

    /** An answer that comes only [after] so long; when it has [begun], its headers come at once. */
    fun stays(
        after: Duration,
        content: String = "{}",
        begun: Boolean = false,
    ) {
        replies += Reply(200, content(content), after = after, begun = begun)
    }

    private fun content(text: String): String =
        buildJsonObject {
            put(
                "choices",
                buildJsonArray { add(buildJsonObject { put("message", buildJsonObject { put("content", text) }) }) },
            )
        }.toString()

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }

    private companion object {
        val SEEN =
            listOf(
                "authorization",
                "x-cost-center",
                "x-turn-ref",
                "x-call-purpose",
                "x-gateway-cache",
                "x-end-user-subject",
            )
    }
}
