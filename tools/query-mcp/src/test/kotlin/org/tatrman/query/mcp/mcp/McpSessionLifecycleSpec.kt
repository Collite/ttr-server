// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.mcp

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.tatrman.mcp.identity.UserIdentity
import org.tatrman.query.mcp.QueryMcpConfig
import shared.ktor.mcp.installMcpRequestHeaders
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO

/**
 * ttr-server#201 — query-mcp bounds its MCP sessions: [installQueryMcp] mounts the transport with
 * idle expiry at `query-mcp.mcp.session-idle-timeout-seconds`, and a `DELETE` ends a session at once.
 * The mechanism itself is specified in `ktor-configurator`'s `McpSessionExpirySpec`; this pins the
 * wiring and the config key.
 */
class McpSessionLifecycleSpec :
    StringSpec({
        "the idle timeout is query-mcp.mcp.session-idle-timeout-seconds, 600 s by default, and must be positive" {
            QueryMcpConfig.load(ConfigFactory.load()).sessionIdleTimeoutSeconds shouldBe 600L
            QueryMcpConfig
                .load(
                    ConfigFactory
                        .parseString("query-mcp.mcp.session-idle-timeout-seconds = 90")
                        .withFallback(ConfigFactory.load()),
                ).sessionIdleTimeoutSeconds shouldBe 90L
            shouldThrow<IllegalArgumentException> {
                QueryMcpConfig.load(
                    ConfigFactory
                        .parseString("query-mcp.mcp.session-idle-timeout-seconds = 0")
                        .withFallback(ConfigFactory.load()),
                )
            }
        }

        "sessions a client abandons are closed after the configured idle timeout" {
            QueryMcpDoor(idleTimeoutSeconds = 1).use { door ->
                val id = door.openAndAbandon()
                delay(3.seconds)
                door.postWithSession(id) shouldBe 404
                door.openAndAbandon().isNotEmpty() shouldBe true
            }
        }

        "the exported gauge follows two sessions through DELETE and idle expiry" {
            QueryMcpDoor(idleTimeoutSeconds = 2).use { door ->
                door.openSessions() shouldBe 0.0
                val first = door.openAndAbandon()
                val second = door.openAndAbandon()
                door.openSessions() shouldBe 2.0

                door.delete(first) shouldBe 200
                door.openSessions() shouldBe 1.0
                door.postWithSession(second) shouldBe 200

                delay(5.seconds)
                door.openSessions() shouldBe 0.0
                door.postWithSession(second) shouldBe 404
            }
        }

        "overlapping tool calls on the same session keep their own identity and refuse an absent identity" {
            val arrived = Channel<String>(2)
            val release = CompletableDeferred<Unit>()
            QueryMcpDoor(idleTimeoutSeconds = 60, requireIdentity = true) { identity ->
                val user = requireNotNull(identity).id
                arrived.send(user)
                release.await()
                user
            }.use { door ->
                val session = door.openAndAbandon()
                withTimeout(5_000) {
                    val alice = async { door.callWithIdentity(session, requestId = 2, user = "alice") }
                    val bob = async { door.callWithIdentity(session, requestId = 3, user = "bob") }
                    setOf(arrived.receive(), arrived.receive()) shouldBe setOf("alice", "bob")
                    release.complete(Unit)
                    alice.await() shouldContain "alice"
                    bob.await() shouldContain "bob"
                    door.callWithIdentity(session, requestId = 4, user = null) shouldContain "missing_user_identity"
                }
            }
        }

        "a DELETE ends a session at once" {
            QueryMcpDoor(idleTimeoutSeconds = 60).use { door ->
                val http = HttpClient(ClientCIO) { install(SSE) }
                val transport = StreamableHttpClientTransport(client = http, url = door.url)
                val client = Client(Implementation(name = "deleter", version = "0"))
                try {
                    client.connect(transport)
                    client.callTool(name = "query", arguments = emptyMap())
                    val id = transport.sessionId!!

                    transport.terminateSession()

                    door.postWithSession(id) shouldBe 404
                } finally {
                    client.close()
                    http.close()
                }
            }
        }
    })

/** query-mcp's transport, as [installQueryMcp] mounts it, on a real CIO server with a stub `query` tool. */
private class QueryMcpDoor(
    idleTimeoutSeconds: Long,
    requireIdentity: Boolean = false,
    private val answer: suspend (UserIdentity?) -> String = { "ok" },
) : AutoCloseable {
    private val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    private val cfg =
        QueryMcpConfig(
            serverPort = 0,
            mcpTransport = "streamable-http",
            mcpPath = "/mcp",
            upstream =
                QueryMcpConfig.Upstream(
                    queryRunner = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                    translator = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                    validator = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                    metadata = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                ),
            limits = QueryMcpConfig.Limits(500, 5000, 120, 32 * 1024 * 1024),
            security = QueryMcpConfig.Security(requireIdentity = requireIdentity),
            toolTimeoutsMs = mapOf("query" to 120_000L),
            sessionIdleTimeoutSeconds = idleTimeoutSeconds,
        )

    private val stubQuery =
        object : McpTool {
            override val name = "query"
            override val description = "stub"
            override val inputSchema = ToolSchema(properties = buildJsonObject { }, required = emptyList())

            override suspend fun execute(
                request: CallToolRequest,
                identity: UserIdentity?,
            ): CallToolResult = CallToolResult(content = listOf(TextContent(text = answer(identity))))
        }

    private val engine =
        embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            installMcpRequestHeaders()
            installQueryMcp(cfg, ToolRegistry(listOf(stubQuery)), metrics = metrics)
        }.start(wait = false)

    val url: String = runBlocking { "http://127.0.0.1:${engine.engine.resolvedConnectors().first().port}/mcp" }

    suspend fun openAndAbandon(): String {
        val http = HttpClient(ClientCIO) { install(SSE) }
        val transport = StreamableHttpClientTransport(client = http, url = url)
        val client = Client(Implementation(name = "per-call", version = "0"))
        try {
            client.connect(transport)
            client.callTool(name = "query", arguments = emptyMap())
            return transport.sessionId!!
        } finally {
            client.close()
            http.close()
        }
    }

    suspend fun postWithSession(sessionId: String): Int {
        val http = HttpClient(ClientCIO)
        try {
            return http
                .post(url) {
                    header("mcp-session-id", sessionId)
                    header("Accept", "application/json, text/event-stream")
                    contentType(ContentType.Application.Json)
                    setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                }.status.value
        } finally {
            http.close()
        }
    }

    suspend fun callWithIdentity(
        sessionId: String,
        requestId: Int,
        user: String?,
    ): String =
        HttpClient(ClientCIO).use { http ->
            http
                .post(url) {
                    header("Mcp-Session-Id", sessionId)
                    header("Accept", "application/json, text/event-stream")
                    user?.let { header("X-User-Id", it) }
                    contentType(ContentType.Application.Json)
                    setBody(
                        """
                        {"jsonrpc":"2.0","id":$requestId,"method":"tools/call",
                         "params":{"name":"query","arguments":{}}}
                        """.trimIndent(),
                    )
                }.bodyAsText()
        }

    fun openSessions(): Double {
        val sample = metrics.scrape().lineSequence().single { it.startsWith("query_mcp_open_sessions ") }
        return sample.substringAfter(' ').toDouble()
    }

    suspend fun delete(sessionId: String): Int =
        HttpClient(ClientCIO).use { http ->
            http.delete(url) { header("Mcp-Session-Id", sessionId) }.status.value
        }

    override fun close() {
        engine.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
        metrics.close()
    }
}
