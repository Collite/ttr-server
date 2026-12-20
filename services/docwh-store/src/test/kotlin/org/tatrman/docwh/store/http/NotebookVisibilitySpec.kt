// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.tatrman.docwh.store.TEST_PROFILE
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.service.NotebookService
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Date

class NotebookVisibilitySpec :
    FunSpec({
        val issuer = "https://realm.example.invalid/realms/fixture"
        val audience = "fixture-audience"
        val serviceToken = "fixture-store-service"
        val realmKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        fun configuredIdentity(
            configuredIssuer: String? = issuer,
            configuredAudience: String? = audience,
        ): CallerIdentity {
            val config =
                ConfigFactory.parseMap(
                    buildMap {
                        put("docwh.store.service-token", serviceToken)
                        configuredIssuer?.let { put("docwh.store.auth.keycloak-issuer", it) }
                        configuredAudience?.let { put("docwh.store.auth.audience", it) }
                    },
                )
            return CallerIdentity.fromConfig(config) { { realmKey.public as RSAPublicKey } }
        }

        fun bearer(
            subject: String?,
            realmRoles: List<String> = emptyList(),
            flatRoles: List<String> = emptyList(),
            key: KeyPair = realmKey,
            tokenAudience: String? = audience,
            tokenIssuer: String = issuer,
            claims: Map<String, Any> = emptyMap(),
        ) = JWT
            .create()
            .withKeyId("fixture-key")
            .withIssuer(tokenIssuer)
            .withExpiresAt(Date.from(Instant.now().plusSeconds(120)))
            .withClaim("preferred_username", "anna")
            .withClaim("realm_access", mapOf("roles" to realmRoles))
            .withClaim("roles", flatRoles)
            .apply {
                subject?.let { withSubject(it) }
                tokenAudience?.let { withAudience(it) }
                withPayload(claims)
            }.sign(Algorithm.RSA256(key.public as RSAPublicKey, key.private as RSAPrivateKey))

        val enriched = mutableListOf<String>()

        fun app(
            identity: CallerIdentity = configuredIdentity(),
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            val c = TestCorpus()
            val ports =
                object : NotebookPort by c.notebooks {
                    override fun memberSourceIds(notebookId: String): Set<Long> {
                        enriched += notebookId
                        return c.notebooks.memberSourceIds(notebookId)
                    }
                }
            val notebooks =
                NotebookService(
                    ports,
                    c.tx,
                    relational = c.relational,
                    retrievalDefaults = TEST_PROFILE,
                    conceptFloor = 0.42,
                )
            notebooks.create("Anna's mart", "anna", id = "a")
            notebooks.create("Boris's mart", "boris", id = "b", visibilityRoles = listOf("read-b"))
            application {
                install(ContentNegotiation) { json() }
                routing { notebookRoutes(notebooks, identity) }
            }
            enriched.clear()
            block()
        }

        suspend fun HttpClient.list(token: String? = null) =
            get("/notebooks") {
                token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                // Caller-provided identity and role headers never affect the result.
                header("X-User-Id", "anna")
                header("X-Roles", "read-b")
            }

        suspend fun HttpResponse.notebooks(): List<NotebookDto> {
            status shouldBe HttpStatusCode.OK
            return Json.decodeFromString(bodyAsText())
        }

        test("two signed subjects see disjoint lists and only visible marts are enriched") {
            app {
                client.list(bearer("anna")).notebooks().single().let {
                    it.id shouldBe "a"
                    it.nodeCount shouldBe 0L
                    it.graphHops shouldBe TEST_PROFILE.graphHops
                    it.includePages shouldBe TEST_PROFILE.includePages
                    it.conceptFloor shouldBe 0.42
                }
                enriched shouldBe listOf("a")
                client.list(bearer("boris")).notebooks().map { it.id } shouldBe listOf("b")
                enriched shouldBe listOf("a", "b")
            }
        }

        test("one Store serves service and user bearers with independent role grants") {
            app {
                client.list(bearer("charlie")).notebooks() shouldBe emptyList()
                enriched shouldBe emptyList()
                val realm = bearer("charlie", realmRoles = listOf("read-b"))
                val flat = bearer("charlie", flatRoles = listOf("read-b"))
                client.list(realm).notebooks().map { it.id } shouldBe listOf("b")
                val serviceMarts = client.list(serviceToken).notebooks()
                serviceMarts.map { it.id }.toSet() shouldBe setOf("a", "b")
                client.list(flat).notebooks().map { it.id } shouldBe listOf("b")
                client.list(bearer("charlie")).notebooks() shouldBe emptyList()
                client.list(bearer("anna")).notebooks().map { it.id } shouldBe listOf("a")
            }
        }

        test("missing credentials, missing or blank subjects, other audiences and untrusted signatures are refused") {
            val otherKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            app {
                val credentials =
                    listOf(
                        null,
                        "another-service",
                        bearer(null, realmRoles = listOf("read-b")),
                        bearer(" ", flatRoles = listOf("read-b")),
                        bearer("boris", tokenAudience = "other-application"),
                        bearer("boris", tokenAudience = null),
                        bearer("anna", key = otherKey),
                    )
                credentials.forEach { client.list(it).status shouldBe HttpStatusCode.Unauthorized }
                enriched shouldBe emptyList()
            }
        }

        test("the configured audience and trusted key still require the configured issuer") {
            val wrongIssuer = bearer("anna", tokenIssuer = "https://other.example.invalid/realm")
            app {
                val response = client.list(wrongIssuer)
                response.status shouldBe HttpStatusCode.Unauthorized
                Json.decodeFromString<ErrorDto>(response.bodyAsText()).error shouldBe "notebook_identity_required"
                enriched shouldBe emptyList()
                client.list(bearer("anna")).notebooks().map { it.id } shouldBe listOf("a")
            }
        }

        test("malformed signed subject and role claims return an identity refusal") {
            val malformedClaims =
                listOf(
                    mapOf("sub" to 123),
                    mapOf("realm_access" to "read-b"),
                    mapOf("realm_access" to mapOf("roles" to "read-b")),
                    mapOf("roles" to "read-b"),
                    mapOf("roles" to listOf("read-b", 123)),
                    mapOf("realm_access" to mapOf("roles" to listOf("read-b", 123))),
                )
            app {
                for (claims in malformedClaims) {
                    val response = client.list(bearer("anna", claims = claims))
                    response.status shouldBe HttpStatusCode.Unauthorized
                    Json.decodeFromString<ErrorDto>(response.bodyAsText()).error shouldBe "notebook_identity_required"
                }
                enriched shouldBe emptyList()
            }
        }

        test("issuer-only and blank audience configuration disable user listing and keep exact service access") {
            for (configuredAudience in listOf(null, "", "   ")) {
                app(configuredIdentity(configuredAudience = configuredAudience)) {
                    client.list(bearer("anna")).status shouldBe HttpStatusCode.Unauthorized
                    client.list("another-service").status shouldBe HttpStatusCode.Unauthorized
                    val notebooks = client.list(serviceToken).notebooks()
                    notebooks.map { it.id }.toSet() shouldBe setOf("a", "b")
                }
            }
        }

        test("an audience with a missing or blank issuer leaves user listing disabled") {
            for (configuredIssuer in listOf(null, "", "   ")) {
                app(configuredIdentity(configuredIssuer = configuredIssuer)) {
                    client.list(bearer("anna")).status shouldBe HttpStatusCode.Unauthorized
                }
            }
        }

        test("service listing and named reads and writes work without OBO configuration") {
            app(configuredIdentity(configuredIssuer = null, configuredAudience = null)) {
                val notebooks = client.list(serviceToken).notebooks()
                notebooks.map { it.id }.toSet() shouldBe setOf("a", "b")
                client.list(bearer("anna")).status shouldBe HttpStatusCode.Unauthorized
                client.get("/notebooks/a").status shouldBe HttpStatusCode.OK

                suspend fun create(token: String) =
                    client.post("/notebooks") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody("""{"id":"c","displayName":"C"}""")
                    }
                create(bearer("anna")).status shouldBe HttpStatusCode.Unauthorized
                create(serviceToken).status shouldBe HttpStatusCode.Created
            }
        }
    })
