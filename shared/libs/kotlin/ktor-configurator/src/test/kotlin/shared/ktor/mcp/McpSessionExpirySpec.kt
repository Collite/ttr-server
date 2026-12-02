// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.statuspages.StatusPages
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO

/** ttr-server#201: expiration, limits and stream cleanup through the real CIO HTTP endpoint. */
class McpSessionExpirySpec :
    StringSpec({
        "an abandoned session expires without another request and a fresh initialize succeeds" {
            Door(idleTimeout = 400.milliseconds).use { door ->
                val abandoned = door.open()
                delay(1.seconds)
                door.list(abandoned) shouldBe HttpStatusCode.NotFound
                door.list(door.open()) shouldBe HttpStatusCode.OK
            }
        }

        "a DELETE ends the session at once" {
            Door(idleTimeout = 30.seconds).use { door ->
                val id = door.open()
                door.list(id) shouldBe HttpStatusCode.OK
                door.delete(id) shouldBe HttpStatusCode.OK
                door.list(id) shouldBe HttpStatusCode.NotFound
            }
        }

        "the idle clock starts when an in-flight call finishes" {
            Door(idleTimeout = 600.milliseconds).use { door ->
                val transport = StreamableHttpClientTransport(client = door.http, url = door.url)
                val client = Client(Implementation(name = "slow", version = "0"))
                try {
                    client.connect(transport)
                    val id = requireNotNull(transport.sessionId)
                    coroutineScope {
                        val call = async { client.callTool(name = "slow", arguments = emptyMap()) }
                        withTimeout(5.seconds) { door.entered.await() }
                        delay(1500.milliseconds)
                        door.release.complete(Unit)
                        (call.await().content.single() as TextContent).text shouldBe "ok"
                    }
                    door.list(id) shouldBe HttpStatusCode.OK
                    delay(1500.milliseconds)
                    door.list(id) shouldBe HttpStatusCode.NotFound
                } finally {
                    client.close()
                }
            }
        }

        "regular activity renews the session" {
            Door(idleTimeout = 600.milliseconds).use { door ->
                val id = door.open()
                repeat(8) {
                    delay(125.milliseconds)
                    door.list(id) shouldBe HttpStatusCode.OK
                }
            }
        }

        "the session cap refuses new sessions until a slot is freed" {
            Door(idleTimeout = 30.seconds, maxSessions = 2).use { door ->
                val first = door.open()
                val second = door.open()
                door.initialize().status shouldBe HttpStatusCode.ServiceUnavailable
                door.delete(first) shouldBe HttpStatusCode.OK
                door.list(second) shouldBe HttpStatusCode.OK
                door.list(door.open()) shouldBe HttpStatusCode.OK
            }
        }

        for (explicitDelete in listOf(false, true)) {
            val end = if (explicitDelete) "DELETE" else "idle expiry"
            "$end closes an open GET stream without reaching application exception handling" {
                val escaped = CopyOnWriteArrayList<Throwable>()
                Door(idleTimeout = if (explicitDelete) 30.seconds else 1.seconds, configure = {
                    install(StatusPages) { onUnhandledMcpCall { _, cause -> escaped += cause } }
                }).use { door ->
                    val id = door.open()
                    coroutineScope {
                        val stream = async { door.readStream(id) }
                        eventually(5.seconds) { door.openStreams.get() shouldBe 1 }
                        if (explicitDelete) door.delete(id) shouldBe HttpStatusCode.OK
                        withTimeout(5.seconds) { stream.await() }
                    }
                    // The client can observe EOF while the server is still unwinding the GET call.
                    eventually(5.seconds) { door.openStreams.get() shouldBe 0 }
                    door.list(id) shouldBe HttpStatusCode.NotFound
                    escaped.map { it.stackTraceToString() }.shouldBeEmpty()
                }
            }
        }
    })

private class Door(
    idleTimeout: Duration,
    maxSessions: Int = DEFAULT_MCP_MAX_SESSIONS,
    configure: Application.() -> Unit = {},
) : AutoCloseable {
    val http = HttpClient(ClientCIO) { install(SSE) }
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val openStreams = AtomicInteger()

    private val engine =
        embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            configure()
            intercept(ApplicationCallPipeline.Plugins) {
                if (context.request.local.method == HttpMethod.Get) {
                    openStreams.incrementAndGet()
                    context.coroutineContext.job.invokeOnCompletion { openStreams.decrementAndGet() }
                }
            }
            val server =
                Server(
                    serverInfo = Implementation(name = "door", version = "0"),
                    options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools())),
                ).apply {
                    addTool(name = "slow", description = "waits for the test") {
                        entered.complete(Unit)
                        release.await()
                        CallToolResult(content = listOf(TextContent(text = "ok")))
                    }
                }
            mcpStreamableHttpWithSessionExpiry(idleTimeout = idleTimeout, maxSessions = maxSessions) { server }
        }.start(wait = false)

    val url: String = runBlocking { "http://127.0.0.1:${engine.engine.resolvedConnectors().first().port}/mcp" }

    suspend fun initialize() =
        http.post(url) {
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody(
                """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                  "protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"0"}
                }}
                """.trimIndent(),
            )
        }

    suspend fun open(): String =
        initialize().let { response ->
            response.status shouldBe HttpStatusCode.OK
            requireNotNull(response.headers["Mcp-Session-Id"])
        }

    suspend fun list(id: String): HttpStatusCode =
        http
            .post(url) {
                header("Mcp-Session-Id", id)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
            }.status

    suspend fun delete(id: String): HttpStatusCode = http.delete(url) { header("Mcp-Session-Id", id) }.status

    suspend fun readStream(id: String) {
        http
            .prepareGet(url) {
                header("Mcp-Session-Id", id)
                header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
            }.execute { response ->
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText()
            }
    }

    override fun close() {
        http.close()
        engine.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
    }
}
