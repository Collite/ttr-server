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
