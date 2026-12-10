// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.grpc.Metadata
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.serverConfig
import io.ktor.client.engine.cio.CIO as ClientCIO
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.query.mcp.mcp.ToolRegistry
import org.tatrman.query.mcp.mcp.installQueryMcp
import org.tatrman.query.mcp.tools.QueryTool
import org.tatrman.query.mcp.upstream.GrpcQueryRunnerClient
import org.tatrman.query.mcp.upstream.MetadataServiceClient
import shared.formatter.core.ColumnDecoration
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import org.slf4j.LoggerFactory
import shared.ktor.mcp.installMcpRequestHeaders
import java.net.InetSocketAddress
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.io.IOException
import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor

private const val SCOPED_WORLD = "archive"
private const val ISSUER = "urn:fixture:issuer"
private const val AUDIENCE = "fixture-query"
private const val SUBJECT = "user-70bbad88"
private const val DISPLAY = "reader-display"

class ScopedQueryOboSpec :
    StringSpec({
        "the scoped profile defaults off and requires a verifying issuer and fixed audience" {
            val security = QueryMcpConfig.load().security
            security.scopedQueryWorld shouldBe ""
            val verifying = security.copy(verifySignature = true, issuer = ISSUER, audience = AUDIENCE)
            for (invalid in listOf(
                verifying.copy(verifySignature = false),
                verifying.copy(issuer = ""),
                verifying.copy(audience = ""),
            )) {
                shouldThrow<IllegalArgumentException> { invalid.copy(scopedQueryWorld = SCOPED_WORLD) }
            }
            shouldThrow<IllegalArgumentException> { verifying.copy(scopedQueryWorld = " ") }
        }

        "scoped startup rejects wildcard and hostname bind values" {
            val base = QueryMcpConfig.load()
            base.serverBindAddress shouldBe "0.0.0.0"
            val security =
                base.security.copy(
                    scopedQueryWorld = SCOPED_WORLD,
                    verifySignature = true,
                    issuer = ISSUER,
                    audience = AUDIENCE,
                )
            for (bind in listOf("0.0.0.0", "localhost", "::", "::1")) {
                shouldThrow<IllegalArgumentException> { base.copy(serverBindAddress = bind, security = security) }
            }
        }

        "a scoped native connector accepts loopback and refuses the host interface" {
            withDoor { door ->
                door.bindAddress shouldBe "127.0.0.1"
                val address =
                    NetworkInterface
                        .getNetworkInterfaces()
                        .toList()
                        .filter { it.isUp && !it.isLoopback }
                        .flatMap { it.inetAddresses.toList() }
                        .firstOrNull { it is Inet4Address }
                if (address != null) {
                    shouldThrow<IOException> {
                        Socket().use { it.connect(InetSocketAddress(address, URI(door.url).port), 1_000) }
                    }
                }
                door.call(2, door.token("loopback")) shouldContain "\"isError\":false"
                withTimeout(5_000) { door.arrived.receive() }.bearerLabel shouldBe "loopback"
            }
        }

        "scoped HTTP refuses a known bearer from expiry through outage and recovers after refresh" {
            val now = AtomicLong()
            withDoor(nowNanos = now::get) { door ->
                val token = door.token("warm")
                door.call(2, token) shouldContain "\"isError\":false"
                door.arrived.receive().bearerLabel shouldBe "warm"
                door.jwksStatus.set(503)

                now.set(Duration.ofMinutes(1).toNanos() - 1)
                door.call(3, token) shouldContain "\"isError\":false"
                door.arrived.receive().bearerLabel shouldBe "warm"
                now.incrementAndGet()
                door.call(4, token) shouldContain "invalid_token"
                door.arrived.tryReceive().isFailure shouldBe true

                door.jwksStatus.set(200)
                now.addAndGet(Duration.ofSeconds(30).toNanos())
                door.call(5, token) shouldContain "\"isError\":false"
                door.arrived.receive().bearerLabel shouldBe "warm"
            }
        }

        "the signed HTTP caller reaches only the individual Run as opaque subject and original bearer" {
            withDoor { door ->
                val token = door.token("first")
                door.call(2, token, assertedId = SUBJECT) shouldContain "\"isError\":false"
                withTimeout(5_000) { door.arrived.receive() } shouldBe
                    RunObservation(SCOPED_WORLD, SUBJECT, "first", listOf("reports-reader"))
            }
        }

        "the shipped logging path keeps the forwarded bearer out of log events" {
            withDoor { door ->
                val token = door.token("log-probe")
                val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
                check(root.getAppender("STDOUT") != null && root.getAppender("OTEL") != null)
                val leaked = AtomicBoolean(false)
                val probe =
                    object : AppenderBase<ILoggingEvent>() {
                        override fun append(event: ILoggingEvent) {
                            if (token in event.formattedMessage) leaked.set(true)
                        }
                    }
                probe.context = root.loggerContext
                probe.start()
                root.addAppender(probe)
                try {
                    door.call(2, token) shouldContain "\"isError\":false"
                    withTimeout(5_000) { door.arrived.receive() }.bearerLabel shouldBe "log-probe"
                    leaked.get() shouldBe false
                } finally {
                    root.detachAppender(probe)
                    probe.stop()
                }
            }
        }

        "missing, unverified, wrong-audience or subjectless bearers never reach Query" {
            withDoor { door ->
                door.call(2, null, assertedId = SUBJECT) shouldContain "missing_user_identity"
                door.call(3, door.token("bad-signature", signer = newKeyPair())) shouldContain "invalid_token"
                door.call(4, door.token("bad-audience", audience = "fixture-other")) shouldContain "invalid_token"
                door.call(5, door.token("bad-issuer", issuer = "urn:fixture:other")) shouldContain "invalid_token"
                door.call(6, door.token("missing-subject", subject = null)) shouldContain "missing_user_identity"
                door.arrived.tryReceive().isFailure shouldBe true
            }
        }

        "missing or wrong world and conflicting asserted identity fail before any Run" {
            withDoor { door ->
                val token = door.token("first")
                door.call(2, token, world = null) shouldContain "scoped_world_required"
                door.call(3, token, world = "other-world") shouldContain "scoped_world_required"
                door.call(4, token, assertedId = DISPLAY) shouldContain "identity_conflict"
                door.call(5, token, assertedHeader = DISPLAY) shouldContain "identity_conflict"
                door.arrived.tryReceive().isFailure shouldBe true
            }
        }

        "interleaved requests sharing an MCP session keep separate bearers and reject a tokenless call" {
            withDoor(hold = true) { door ->
                val first = door.token("first")
                val second = door.token("second", subject = "user-e2cbcc81")
                withTimeout(10_000) {
                    coroutineScope {
                        val left = async { door.call(2, first) }
                        val right = async { door.call(3, second) }
                        try {
                            setOf(door.arrived.receive(), door.arrived.receive()) shouldBe
                                setOf(
                                    RunObservation(SCOPED_WORLD, SUBJECT, "first", listOf("reports-reader")),
                                    RunObservation(SCOPED_WORLD, "user-e2cbcc81", "second", listOf("reports-reader")),
                                )
                        } finally {
                            door.release.complete(Unit)
                        }
                        left.await() shouldContain "\"isError\":false"
                        right.await() shouldContain "\"isError\":false"
                    }
                }
                door.call(4, null) shouldContain "missing_user_identity"
                door.arrived.tryReceive().isFailure shouldBe true
            }
        }

        "legacy calls keep explicit and default worlds and do not forward bearer metadata" {
            withDoor(scoped = false) { door ->
                door.bindAddress shouldBe "0.0.0.0"
                val token = door.token("legacy")
                door.call(2, token, world = "other-world") shouldContain "\"isError\":false"
                door.call(3, token, world = null) shouldContain "\"isError\":false"
                door.arrived.receive() shouldBe RunObservation("other-world", DISPLAY, null, listOf("reports-reader"))
                door.arrived.receive() shouldBe RunObservation("", DISPLAY, null, listOf("reports-reader"))
            }
        }
    })

private data class RunObservation(
    val world: String,
    val subject: String,
    val bearerLabel: String?,
    val roles: List<String>,
)

private fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

private class DoorProbe(
    val keyPair: KeyPair,
    val client: HttpClient,
    val jwksStatus: AtomicInteger,
) {
    val arrived = Channel<RunObservation>(Channel.UNLIMITED)
    val release = CompletableDeferred<Unit>()
    private val tokens = java.util.concurrent.ConcurrentHashMap<String, String>()
    lateinit var session: String
    lateinit var url: String
    lateinit var bindAddress: String

    fun token(
        label: String,
        signer: KeyPair = keyPair,
        audience: String = AUDIENCE,
        issuer: String = ISSUER,
        subject: String? = SUBJECT,
    ): String =
        JWT
            .create()
            .withKeyId("fixture-key")
            .withIssuer(issuer)
            .withAudience(audience)
            .apply { subject?.let { withSubject(it) } }
            .withClaim("preferred_username", DISPLAY)
            .withClaim("realm_access", mapOf("roles" to listOf("reports-reader")))
            .withJWTId(label)
            .withExpiresAt(Date.from(Instant.now().plusSeconds(120)))
            .sign(Algorithm.RSA256(signer.public as RSAPublicKey, signer.private as RSAPrivateKey))
            .also { tokens["Bearer $it"] = label }

    fun observe(
        request: RunRequest,
        bearer: String?,
    ) {
        val label = bearer?.let { tokens[it] ?: "unexpected bearer" }
        check(
            arrived
                .trySend(
                    RunObservation(request.world, request.context.userId, label, request.context.authRolesList),
                ).isSuccess,
        )
    }

    suspend fun call(
        id: Int,
        bearer: String?,
        world: String? = SCOPED_WORLD,
        assertedId: String? = null,
        assertedHeader: String? = null,
    ): String {
        val args =
            buildJsonObject {
                put("source", "SELECT id FROM fixture_report")
                put("source_language", "sql")
                world?.let { put("world", it) }
                assertedId?.let { put("user_id", it) }
            }
        return client
            .post(url) {
                headers {
                    append("Accept", "application/json, text/event-stream")
                    append("Mcp-Session-Id", session)
                    bearer?.let { append("Authorization", "Bearer $it") }
                    assertedHeader?.let { append("X-User-Id", it) }
                }
                contentType(ContentType.Application.Json)
                setBody(
                    """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"query","arguments":$args}}""",
                )
            }.bodyAsText()
    }
}

private suspend fun withDoor(
    scoped: Boolean = true,
    hold: Boolean = false,
    nowNanos: () -> Long = System::nanoTime,
    test: suspend (DoorProbe) -> Unit,
) {
    val pair = newKeyPair()
    val key = pair.public as RSAPublicKey
    val jwks = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val modulus =
        encoder.encodeToString(
            key.modulus
                .toByteArray()
                .dropWhile { it == 0.toByte() }
                .toByteArray(),
        )
    val exponent = encoder.encodeToString(key.publicExponent.toByteArray())
    val jwksStatus = AtomicInteger(200)
    jwks.createContext("/jwks") { exchange ->
        val json = """{"keys":[{"kty":"RSA","kid":"fixture-key","n":"$modulus","e":"$exponent"}]}""".toByteArray()
        exchange.sendResponseHeaders(jwksStatus.get(), json.size.toLong())
        exchange.responseBody.use { it.write(json) }
    }
    jwks.start()
    val client = HttpClient(ClientCIO)
    val probe = DoorProbe(pair, client, jwksStatus)
    val metadataKey = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
    val authContext = Context.key<String>("fixture-run-bearer")
    val inbound =
        object : ServerInterceptor {
            override fun <ReqT, RespT> interceptCall(
                call: ServerCall<ReqT, RespT>,
                headers: Metadata,
                next: ServerCallHandler<ReqT, RespT>,
            ): ServerCall.Listener<ReqT> {
                val value = headers.get(metadataKey) ?: return next.startCall(call, headers)
                return Contexts.interceptCall(Context.current().withValue(authContext, value), call, headers, next)
            }
        }
    val grpc =
        NettyServerBuilder
            .forAddress(InetSocketAddress("127.0.0.1", 0))
            .intercept(inbound)
            .addService(
                object : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
                    override fun run(request: RunRequest) =
                        flow {
                            probe.observe(request, authContext.get())
                            if (hold) probe.release.await()
                            emit(
                                ResultBatch
                                    .newBuilder()
                                    .setIsFirst(true)
                                    .setIsLast(true)
                                    .build(),
                            )
                        }
                },
            ).build()
            .start()
    val settings =
        ConfigFactory
            .parseString(
                """
                server {
                    port = 0
                    bind-address = "${if (scoped) "127.0.0.1" else "0.0.0.0"}"
                }
                query-mcp.security {
                    verify-signature = true
                    issuer = "$ISSUER"
                    jwks-uri = "http://127.0.0.1:${jwks.address.port}/jwks"
                    audience = "$AUDIENCE"
                    scoped-query-world = "${if (scoped) SCOPED_WORLD else ""}"
                }
                """.trimIndent(),
            ).withFallback(ConfigFactory.load())
    val cfg = QueryMcpConfig.load(settings)
    val address = QueryMcpConfig.GrpcEndpoint("127.0.0.1", grpc.port, 10)
    try {
        GrpcQueryRunnerClient(address, cfg.limits.maxMessageBytes).use { runner ->
            val appConfig =
                serverConfig {
                    module {
                        val verifier = checkNotNull(bearerVerifierOf(cfg.security, nowNanos))
                        installMcpRequestHeaders()
                        installBearerVerification(verifier)
                        val metadata =
                            object : MetadataServiceClient {
                                override suspend fun attributeDecorationsByLocalName(): Map<String, ColumnDecoration> =
                                    emptyMap()
                            }
                        installQueryMcp(cfg, ToolRegistry(listOf(QueryTool(cfg, runner, metadata))), verifier)
                    }
                }
            val server = queryMcpServer(cfg, appConfig).start(wait = false)
            try {
                val connector = server.engine.resolvedConnectors().single()
                probe.bindAddress = connector.host
                probe.url = "http://127.0.0.1:${connector.port}/mcp"
                val response =
                    client.post(probe.url) {
                        headers { append("Accept", "application/json, text/event-stream") }
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"fixture","version":"0"}}}""",
                        )
                    }
                response.status.value shouldBe 200
                probe.session = checkNotNull(response.headers["Mcp-Session-Id"])
                test(probe)
            } finally {
                server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
            }
        }
    } finally {
        client.close()
        grpc.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        jwks.stop(0)
    }
}
