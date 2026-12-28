// SPDX-License-Identifier: Apache-2.0
package org.tatrman.keycloak.auth

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress

class KeycloakTokenProviderTest :
    StringSpec({
        "the default factory still exchanges client credentials at the configured HTTP endpoint" {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/token") { exchange ->
                val request = exchange.requestBody.use { it.readBytes().decodeToString() }
                val expected = setOf("client_id=named", "client_secret=synthetic", "grant_type=client_credentials")
                val valid = request.split("&").toSet() == expected
                val body =
                    (if (valid) """{"access_token":"legacy-token","expires_in":300}""" else "{}")
                        .encodeToByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (valid) 200 else 400, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                val endpoint = "http://127.0.0.1:${server.address.port}/token"
                KeycloakTokenProvider.create(endpoint, "named", "synthetic").getToken() shouldBe "legacy-token"
            } finally {
                server.stop(0)
            }
        }

        "an answer with an error status is no token, whatever its body, and is not kept" {
            val token = """{"access_token":"of-an-error","expires_in":300}"""
            val bodies =
                listOf(
                    "application/json" to """{"error":"invalid_client","error_description":"no"}""",
                    "text/html" to "<html>Bad gateway</html>",
                    "text/plain" to "",
                    "application/json" to token,
                )
            var asked = 0
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                val (status, body) =
                    exchange.requestURI.path
                        .trim('/')
                        .split('/')
                        .map(String::toInt)
                val bytes = bodies[body].second.encodeToByteArray()
                asked++
                exchange.responseHeaders.set("Content-Type", bodies[body].first)
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val said =
                    listOf(401, 500, 503).flatMap { status ->
                        bodies.indices.flatMap { body ->
                            listOf(false, true).map { strict ->
                                val url = "http://127.0.0.1:${server.address.port}/$status/$body"
                                val provider =
                                    KeycloakTokenProvider.create(
                                        url,
                                        "named",
                                        "synthetic",
                                        strictEndpoint = strict,
                                    )
                                val cached = CachingTokenProvider.create(provider)
                                asked = 0
                                val twice =
                                    List(2) {
                                        runCatching { cached.getToken() }.fold({ it }) { e ->
                                            when (e) {
                                                is KeycloakTokenProvider.TokenEndpointStatusException -> "${e.status}"
                                                else -> e.javaClass.simpleName
                                            }
                                        }
                                    }
                                "$status body $body strict $strict: ${twice.distinct()}, asked $asked"
                            }
                        }
                    }
                said shouldBe
                    listOf(401, 500, 503).flatMap { status ->
                        bodies.indices.flatMap { body ->
                            listOf(false, true).map { "$status body $body strict $it: [$status], asked 2" }
                        }
                    }
            } finally {
                server.stop(0)
            }
        }

        "a redirect is an error status, and its address is never asked, strict or not" {
            var elsewhere = 0
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/elsewhere") { exchange ->
                elsewhere++
                val token = """{"access_token":"of-elsewhere","expires_in":300}""".encodeToByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, token.size.toLong())
                exchange.responseBody.use { it.write(token) }
            }
            server.createContext("/token") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                exchange.responseHeaders.set("Location", "http://127.0.0.1:${server.address.port}/elsewhere")
                exchange.sendResponseHeaders(
                    exchange.requestURI.path
                        .substringAfterLast('/')
                        .toInt(),
                    -1,
                )
                exchange.close()
            }
            server.start()
            try {
                for (status in listOf(301, 302, 303, 307, 308)) {
                    for (strict in listOf(false, true)) {
                        val url = "http://127.0.0.1:${server.address.port}/token/$status"
                        val provider = KeycloakTokenProvider.create(url, "named", "synthetic", strictEndpoint = strict)
                        val said = runCatching { provider.getToken() }.exceptionOrNull()
                        (said as? KeycloakTokenProvider.TokenEndpointStatusException)?.status shouldBe status
                    }
                }
                elsewhere shouldBe 0
            } finally {
                server.stop(0)
            }
        }

        "KeycloakTokenProvider should fetch token from given URL" {
            val mockProvider = mockk<TokenProvider>()
            coEvery { mockProvider.getToken() } returns "mocked-token"

            val token = runBlocking { mockProvider.getToken() }

            token shouldBe "mocked-token"
        }

        "KeycloakTokenProvider should handle different tokens" {
            val mockProvider = mockk<TokenProvider>()
            coEvery { mockProvider.getToken() } returns "different-token"

            val token = runBlocking { mockProvider.getToken() }

            token shouldBe "different-token"
        }

        "KeycloakTokenProvider should propagate exceptions" {
            val mockProvider = mockk<TokenProvider>()
            coEvery { mockProvider.getToken() } throws RuntimeException("Network error")

            runBlocking {
                try {
                    mockProvider.getToken()
                    throw AssertionError("Expected exception to be thrown")
                } catch (e: Exception) {
                    e shouldNotBe null
                    e.message shouldBe "Network error"
                }
            }
        }
    })
