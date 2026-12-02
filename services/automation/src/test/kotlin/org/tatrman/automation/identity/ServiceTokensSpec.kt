// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.identity

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import ch.qos.logback.core.read.ListAppender
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.net.InetAddress
import org.tatrman.keycloak.auth.KeycloakTokenProvider
import org.tatrman.keycloak.auth.TokenProvider
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** §7: a named identity's credential → its client-credentials token, fetched once and cached until its expiry. */
class ServiceTokensSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }

        class MovableClock(
            var now: Instant,
        ) : Clock() {
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId?) = this

            override fun instant() = now
        }

        val start = Instant.parse("2026-10-18T10:00:00Z")

        "credentials parse as id:secret; the secret may hold colons; anything else is not a credential" {
            ClientCredential.parse("svc-a:s3:cr:et") shouldBe ClientCredential("svc-a", "s3:cr:et")
            ClientCredential.parse("postgresql://u:p@pg:5432/db") shouldBe null
            ClientCredential.parse("no-colon") shouldBe null
            ClientCredential.parse(":secret") shouldBe null
            ClientCredential.parse("id:") shouldBe null
            ClientCredential("svc-a", "s3cret").toString().contains("s3cret") shouldBe false
        }

        "a credential is found by its env name or its bare name" {
            val tokens = ServiceTokens(mapOf("AUTOMATION" to "svc-hartland-automation:s"), fetch = { "" })
            tokens.credential("TTR_CONN_AUTOMATION") shouldBe ClientCredential("svc-hartland-automation", "s")
            tokens.credential("AUTOMATION") shouldBe ClientCredential("svc-hartland-automation", "s")
            tokens.credential("TTR_CONN_MAILER") shouldBe null
        }

        "the token is fetched once and served from the cache until 30 s before its exp" {
            val clock = MovableClock(start)
            val fetched = AtomicInteger()
            val tokens =
                ServiceTokens(
                    mapOf("AUTOMATION" to "svc-hartland-automation:s"),
                    fetch = { c ->
                        fetched.incrementAndGet()
                        realm.service(c.clientId, expiresAt = clock.now.plusSeconds(300))
                    },
                    clock = clock,
                )
            val first = tokens.token("TTR_CONN_AUTOMATION")
            tokens.token("AUTOMATION") shouldBe first
            fetched.get() shouldBe 1
            clock.now = start.plusSeconds(269)
            tokens.token("AUTOMATION") shouldBe first
            fetched.get() shouldBe 1
            clock.now = start.plusSeconds(270)
            tokens.token("AUTOMATION")
            fetched.get() shouldBe 2
        }

        "keycloak: one provider (one HTTP client) per credential, reused by every fetch" {
            val built = mutableListOf<String>()
            val fetched = AtomicInteger()
            // No `exp`, so nothing is cached and every call fetches.
            val unexpiring = JWT.create().withSubject("svc").sign(Algorithm.HMAC256("k"))
            val tokens =
                ServiceTokens.keycloak(
                    mapOf("AUTOMATION" to "svc-a:s", "MAILER" to "svc-m:s"),
                    tokenUrl = "http://keycloak.invalid/token",
                    provider = { c ->
                        built += c.clientId
                        object : TokenProvider {
                            override suspend fun getToken(): String = unexpiring.also { fetched.incrementAndGet() }
                        }
                    },
                )
            repeat(3) { tokens.token("AUTOMATION") }
            tokens.token("MAILER")
            fetched.get() shouldBe 4
            built shouldBe listOf("svc-a", "svc-m")
        }

        "concurrent first calls fetch once" {
            val fetched = AtomicInteger()
            val tokens =
                ServiceTokens(
                    mapOf("AUTOMATION" to "svc-hartland-automation:s"),
                    fetch = { c ->
                        fetched.incrementAndGet()
                        delay(50)
                        realm.service(c.clientId)
                    },
                )
            coroutineScope { (1..8).map { async { tokens.token("AUTOMATION") } }.awaitAll() }.toSet().size shouldBe 1
            fetched.get() shouldBe 1
        }

        "both Automation token modes log safe failure diagnostics" {
            val marker = "synthetic-token-body-marker"
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                val body = """{"access_token":"$marker","expires_in":invalid}""".encodeToByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                val status = if (exchange.requestURI.path == "/unavailable") 503 else 200
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val logger = LoggerFactory.getLogger(KeycloakTokenProvider::class.java) as Logger
            val captured = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(captured)
            server.start()
            try {
                val origin = "http://127.0.0.1:${server.address.port}"
                val connections = mapOf("IDENTITY" to "fixture-client:synthetic")
                val decodeFailures =
                    listOf(false, true).map { strict ->
                        val tokens = ServiceTokens.keycloak(connections, "$origin/malformed", strictEndpoint = strict)
                        shouldThrow<Exception> { tokens.token("IDENTITY") }.javaClass.simpleName
                    }
                val unavailable = ServiceTokens.keycloak(connections, "$origin/unavailable", strictEndpoint = true)
                shouldThrow<IllegalStateException> { unavailable.token("IDENTITY") }

                val errors = captured.list.filter { it.level == Level.ERROR }
                errors.map { it.formattedMessage } shouldBe
                    (decodeFailures + "HTTP 503").map { "Error fetching token from Keycloak: $it" }
                errors.any { it.throwableProxy != null } shouldBe false
            } finally {
                server.stop(0)
                logger.detachAppender(captured)
                captured.stop()
            }
        }

        "both Automation token modes keep server status text out of logs" {
            val marker = "synthetic-token-status-marker"
            val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val events = ConcurrentLinkedQueue<ILoggingEvent>()
            val appender =
                object : AppenderBase<ILoggingEvent>() {
                    override fun append(event: ILoggingEvent) {
                        events.add(event)
                    }
                }.apply { start() }
            root.addAppender(appender)
            try {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                    server.soTimeout = 5_000
                    coroutineScope {
                        val responses = async(Dispatchers.IO) { repeat(2) { server.serveUnavailableToken(marker) } }
                        val endpoint = "http://127.0.0.1:${server.localPort}/token"
                        val connections = mapOf("IDENTITY" to "fixture-client:synthetic")
                        val named = ServiceTokens.keycloak(connections, endpoint)
                        val verifier = ServiceTokens.keycloak(connections, endpoint, strictEndpoint = true)
                        shouldThrow<Exception> { named.token("IDENTITY") }
                        shouldThrow<IllegalStateException> { verifier.token("IDENTITY") }
                        responses.await()
                    }
                }

                events.any { marker in it.formattedMessage } shouldBe false
                val tokenErrors =
                    events
                        .filter { it.loggerName == KeycloakTokenProvider::class.java.name && it.level == Level.ERROR }
                        .map { it.formattedMessage }
                tokenErrors shouldBe
                    listOf(
                        "Error fetching token from Keycloak: JsonConvertException",
                        "Error fetching token from Keycloak: HTTP 503",
                    )
            } finally {
                root.detachAppender(appender)
                appender.stop()
            }
        }
    })

/** The JDK HTTP server does not expose a custom reason phrase. */
private fun ServerSocket.serveUnavailableToken(reason: String) {
    accept().use { socket ->
        socket.soTimeout = 5_000
        val request = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val headers = generateSequence(request::readLine).takeWhile { it.isNotEmpty() }.toList()
        val contentLength = headers.first { it.startsWith("Content-Length:", ignoreCase = true) }
        val length = contentLength.substringAfter(':').trim().toInt()
        repeat(length) { check(request.read() >= 0) }
        val body = """{"expires_in":invalid}"""
        val response =
            "HTTP/1.1 503 $reason\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
    }
}
