// SPDX-License-Identifier: Apache-2.0
package org.tatrman.identity.client

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.keycloak.auth.CachingTokenProvider
import org.tatrman.keycloak.auth.KeycloakTokenProvider
import org.tatrman.keycloak.auth.TokenProvider

/**
 * Component-tier spec: the KeycloakClient against a mocked Keycloak admin API (WireMock).
 * Asserts the realm-admin REST shapes parse into the generic domain types. True e2e against a
 * live Keycloak is deferred to the separate integration-test suite (planning-conventions §4).
 */
class KeycloakClientComponentSpec :
    StringSpec({

        val realm = "tatrman"
        val staticToken =
            object : TokenProvider {
                override suspend fun getToken(): String = "test-token"
            }

        fun startWiremock(): WireMockServer =
            WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort()).also { it.start() }

        fun client(wm: WireMockServer): KeycloakClient =
            KeycloakClient(baseUrl = "http://localhost:${wm.port()}", realm = realm, tokenProvider = staticToken)

        "fetchUsers parses the realm users into GenericUser" {
            val wm = startWiremock()
            try {
                wm.stubFor(
                    get(urlPathEqualTo("/admin/realms/$realm/users")).willReturn(
                        okJson(
                            """
                            [
                              { "id": "kc-1", "username": "ada", "email": "ada@x.cz",
                                "firstName": "Ada", "lastName": "L", "enabled": true },
                              { "id": "kc-2", "username": "bob", "email": "bob@x.cz", "enabled": false }
                            ]
                            """.trimIndent(),
                        ),
                    ),
                )
                val users = runBlocking { client(wm).fetchUsers() }
                users.map { it.id } shouldContainExactlyInAnyOrder listOf("kc-1", "kc-2")
                users.first { it.id == "kc-2" }.enabled shouldBe false
            } finally {
                wm.stop()
            }
        }

        "a token endpoint that is away is named by its status, and nothing is asked without a token" {
            val wm = startWiremock()
            try {
                val users = urlPathEqualTo("/admin/realms/$realm/users")
                wm.stubFor(get(users).willReturn(okJson("[]")))
                wm.stubFor(post("/token").willReturn(aResponse().withStatus(503).withBody("<html>away</html>")))
                val tokens =
                    CachingTokenProvider.create(
                        KeycloakTokenProvider.create("http://127.0.0.1:${wm.port()}/token", "identity", "synthetic"),
                    )
                val client = KeycloakClient("http://127.0.0.1:${wm.port()}", realm, tokens)
                runBlocking {
                    shouldThrow<KeycloakTokenProvider.TokenEndpointStatusException> { client.fetchUsers() }
                        .status shouldBe 503
                    wm.verify(0, getRequestedFor(users))

                    val token = """{ "access_token": "a-token", "expires_in": 300 }"""
                    wm.stubFor(post("/token").willReturn(okJson(token)))
                    client.fetchUsers() shouldBe emptyList()
                }
                wm.verify(1, getRequestedFor(users).withHeader("Authorization", equalTo("Bearer a-token")))
            } finally {
                wm.stop()
            }
        }

        "fetchRoles maps realm roles into GenericRole(KEYCLOAK)" {
            val wm = startWiremock()
            try {
                wm.stubFor(
                    get(urlPathEqualTo("/admin/realms/$realm/roles")).willReturn(
                        okJson(
                            """[ { "id": "r-1", "name": "admin", "description": "Admins" },
                                 { "id": "r-2", "name": "viewer" } ]""",
                        ),
                    ),
                )
                val roles = runBlocking { client(wm).fetchRoles() }
                roles.map { it.code } shouldContainExactlyInAnyOrder listOf("admin", "viewer")
                roles.forEach { it.source shouldBe org.tatrman.identity.domain.UserSource.KEYCLOAK }
            } finally {
                wm.stop()
            }
        }
    })
