// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import org.tatrman.automation.bundle.VisiblePreviews
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.BundleFixture
import org.tatrman.automation.bundle.BundleSource
import org.tatrman.automation.bundle.MemoryBook
import org.tatrman.automation.bundle.PreviewBundleSource
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.StudioChangePreviewAuthority
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.identity.TokenKind
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Who refreshes a preview, over the route and with the real client of the lookup: the role that a preview asks and the
 * one that the served bundle asks; a person's refresh, and a service's for the person who made the change.
 */
class PreviewRefreshSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }

        fun previewToken(
            name: String,
            role: String = PREVIEW_ROLE,
        ) = realm.person(name, listOf(role))

        "a role for previews refreshes a preview and not the served bundle, by its branch's name neither" {
            ChangeLookup().use { lookup ->
                val it = PreviewRefreshes(lookup)
                testApplication {
                    serve(it, realm)
                    val maya = previewToken("maya")
                    refresh(maya, BRANCH).status shouldBe HttpStatusCode.OK
                    for (branch in listOf(null, "master")) {
                        val refused = refresh(maya, branch)
                        refused.status shouldBe HttpStatusCode.Forbidden
                        refused.code() shouldBe "refresh-forbidden"
                    }
                    it.bundles.served shouldBe null
                }
            }
        }

        "a role for the served bundle refreshes it and no preview; the lookup is not asked" {
            ChangeLookup().use { lookup ->
                val it = PreviewRefreshes(lookup)
                testApplication {
                    serve(it, realm)
                    val operator = previewToken("maya", SERVED_ROLE)
                    refresh(operator).status shouldBe HttpStatusCode.OK
                    refresh(operator, "master").status shouldBe HttpStatusCode.OK
                    val refused = refresh(operator, BRANCH)
                    refused.status shouldBe HttpStatusCode.Forbidden
                    refused.code() shouldBe "refresh-forbidden"
                    refused.bodyAsText() shouldContain "[$PREVIEW_ROLE]"
                    lookup.questions.shouldBeEmpty()
                    it.book.previews().shouldBeEmpty()
                }
            }
        }

        "a person's refresh asks the lookup with the person every time, and passes over what it does not know" {
            ChangeLookup().use { lookup ->
                // What a person's answer never has: a field nobody knows, and a creator that cannot be read.
                lookup.more = mapOf("since" to JsonPrimitive("2026-10-01"), "creator" to JsonPrimitive(5))
                val it = PreviewRefreshes(lookup)
                testApplication {
                    serve(it, realm)
                    refresh(previewToken("maya"), BRANCH).status shouldBe HttpStatusCode.OK
                    lookup.questions.map { q -> q["person"] } shouldBe listOf(MAYA_JSON, MAYA_JSON)
                    it.book
                        .previews()
                        .single()
                        .preview!!
                        .owner shouldBe MAYA
                }
            }
        }

        "a service's refresh asks whose the change is; the preview is its creator's, and the service sees none" {
            ChangeLookup().use { lookup ->
                lookup.more = mapOf("since" to JsonPrimitive("2026-10-01"))
                val it = PreviewRefreshes(lookup)
                testApplication {
                    serve(it, realm)
                    val studio = realm.service("studio", roles = listOf(PREVIEW_ROLE))
                    val answer = refresh(studio, BRANCH)
                    answer.status shouldBe HttpStatusCode.OK
                    val id = answer.json()["bundle"]!!.jsonPrimitive.content

                    lookup.questions.first() shouldBe
                        buildJsonObject {
                            put("repositoryId", "17")
                            put("fullRef", "refs/heads/$BRANCH")
                        }
                    // The proof is read again before the preview is published, for the person whose it will be.
                    lookup.questions.drop(1).map { q -> q["person"] } shouldBe listOf(MAYA_JSON)
                    it.book
                        .previews()
                        .single()
                        .preview!!
                        .owner shouldBe MAYA

                    val maya = previewToken("maya")
                    previews(maya) shouldBe listOf(id)
                    described(maya, id).status shouldBe HttpStatusCode.OK
                    for (other in listOf(studio, previewToken("olga"))) {
                        previews(other).shouldBeEmpty()
                        described(other, id).status shouldBe HttpStatusCode.NotFound
                    }

                    refresh(studio, BRANCH).json()["changed"] shouldBe JsonPrimitive(false)
                    refresh(maya, BRANCH).json()["changed"] shouldBe JsonPrimitive(false)
                }
            }
        }

        "who made the change needs no role to see and use the preview a service made, only to refresh it" {
            ChangeLookup().use { lookup ->
                val it = PreviewRefreshes(lookup)
                testApplication {
                    serve(it, realm)
                    val answer = refresh(realm.service("studio", roles = listOf(PREVIEW_ROLE)), BRANCH)
                    val id = answer.json()["bundle"]!!.jsonPrimitive.content
                    val maya = realm.person("maya", emptyList())

                    previews(maya) shouldBe listOf(id)
                    val described = described(maya, id)
                    described.status shouldBe HttpStatusCode.OK
                    val manifest =
                        described
                            .json()
                            .getValue("programs")
                            .jsonArray
                            .map { p -> p.jsonObject.getValue("manifest") }
                            .first { m -> m != JsonNull }
                            .jsonPrimitive.content
                    client
                        .get("$manifest?bundle=$id") { header(HttpHeaders.Authorization, "Bearer $maya") }
                        .status shouldBe HttpStatusCode.OK
                    // What a run on a preview goes through: it is given at the start and confirmed before the run is made.
                    val access = requireNotNull(it.bundles.previewAt(BRANCH, MAYA_CALLER))
                    access.bundle.id shouldBe id
                    access.confirm()

                    val asked = lookup.questions.size
                    val refused = refresh(maya, BRANCH)
                    refused.status shouldBe HttpStatusCode.Forbidden
                    refused.code() shouldBe "refresh-forbidden"
                    lookup.questions.size shouldBe asked
                    previews(maya) shouldBe listOf(id)
                }
            }
        }

        "nobody else learns of a preview: another person, a service, or its creator once the lookup refuses them" {
            ChangeLookup().use { lookup ->
                val it = PreviewRefreshes(lookup)
                testApplication {
                    serve(it, realm)
                    // This service's token has the issuer and the subject of the person who made the change.
                    val service = realm.service("maya", roles = listOf(PREVIEW_ROLE))
                    val id = refresh(service, BRANCH).json()["bundle"]!!.jsonPrimitive.content
                    val asked = lookup.questions.size
                    for (other in listOf(service, realm.person("olga", emptyList()), previewToken("olga"))) {
                        previews(other).shouldBeEmpty()
                        described(other, id).status shouldBe HttpStatusCode.NotFound
                    }
                    val others =
                        listOf(
                            MAYA_CALLER.copy(kind = TokenKind.SERVICE),
                            MAYA_CALLER.copy(sub = "sub-olga"),
                            MAYA_CALLER.copy(issuer = null),
                            MAYA_CALLER.copy(issuer = " "),
                        )
                    for (other in others) {
                        it.bundles.visiblePreviews(other) shouldBe VisiblePreviews(emptyList(), incomplete = false)
                        shouldThrow<AutomationException> { it.bundles.previewFor(id, other) }.code shouldBe
                            ErrorCode.BUNDLE_UNKNOWN
                    }
                    lookup.questions.size shouldBe asked

                    lookup.entitled = null
                    val maya = realm.person("maya", emptyList())
                    previews(maya).shouldBeEmpty()
                    described(maya, id).status shouldBe HttpStatusCode.NotFound
                    shouldThrow<AutomationException> { it.bundles.previewFor(id, MAYA_CALLER) }.code shouldBe
                        ErrorCode.BUNDLE_UNKNOWN
                    // It was the lookup that refused, not a role: it was asked each time.
                    lookup.questions.size shouldBe asked + 3
                }
            }
        }

        "a service's refresh without a creator in the answer is refused, and nothing is published" {
            val nobody =
                listOf(
                    null,
                    JsonNull,
                    buildJsonObject {
                        put("issuer", " ")
                        put("subject", "sub-maya")
                    },
                    buildJsonObject {
                        put("issuer", TestRealm.ISSUER)
                        put("subject", "")
                    },
                )
            for (creator in nobody) {
                ChangeLookup().use { lookup ->
                    lookup.creator = creator
                    val it = PreviewRefreshes(lookup)
                    testApplication {
                        serve(it, realm)
                        val refused = refresh(realm.service("studio", roles = listOf(PREVIEW_ROLE)), BRANCH)
                        refused.status shouldBe HttpStatusCode.Forbidden
                        refused.code() shouldBe "refresh-forbidden"
                        lookup.questions.size shouldBe 1
                        it.loads shouldBe 0
                        it.book.previews().shouldBeEmpty()
                    }
                }
            }
        }

        "a person's token without an issuer is nobody's, and is not taken for a service's" {
            ChangeLookup().use { lookup ->
                val it = PreviewRefreshes(lookup)
                for (issuer in listOf(null, "", " ")) {
                    val nobody = MAYA_CALLER.copy(roles = setOf(PREVIEW_ROLE), issuer = issuer)
                    shouldThrow<AutomationException> { it.bundles.refresh(BRANCH, nobody) }.code shouldBe
                        ErrorCode.REFRESH_FORBIDDEN
                }
                lookup.questions.shouldBeEmpty()
                it.book.previews().shouldBeEmpty()
            }
        }

        "a service needs the role too, and a change whose creator may no longer preview it is not published" {
            ChangeLookup().use { lookup ->
                val it = PreviewRefreshes(lookup)
                testApplication {
                    serve(it, realm)
                    refresh(realm.service("other", roles = listOf(SERVED_ROLE)), BRANCH).status shouldBe
                        HttpStatusCode.Forbidden
                    lookup.questions.shouldBeEmpty()

                    it.loading = { lookup.entitled = null }
                    val refused = refresh(realm.service("studio", roles = listOf(PREVIEW_ROLE)), BRANCH)
                    refused.status shouldBe HttpStatusCode.Forbidden
                    refused.code() shouldBe "refresh-forbidden"
                    it.loads shouldBe 1
                    it.book.previews().shouldBeEmpty()
                }
            }
        }
    })

private const val PREVIEW_ROLE = "analysts"
private const val SERVED_ROLE = "operators"
private const val BRANCH = "model/maya/1"
private val MAYA = PreviewPerson(TestRealm.ISSUER, "sub-maya")
private val MAYA_JSON = Json.encodeToJsonElement(PreviewPerson.serializer(), MAYA)

/** The person who made the change, without any role. */
private val MAYA_CALLER = Caller(MAYA.subject, "maya", emptySet(), TokenKind.PERSON, "unused", issuer = MAYA.issuer)

/** The lookup as its owner describes it: a question with a person is answered for the creator only, one without for all. */
private class ChangeLookup : AutoCloseable {
    val questions = CopyOnWriteArrayList<JsonObject>()

    /** Who may preview the change; nobody when null. */
    @Volatile var entitled: JsonElement? = MAYA_JSON

    /** What the answer to a question without a person has as its creator. */
    @Volatile var creator: JsonElement? = MAYA_JSON

    /** Fields that the answer has besides. */
    @Volatile var more: Map<String, JsonElement> = emptyMap()

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PATH) { call ->
                call.use {
                    val question = Json.parseToJsonElement(call.requestBody.readBytes().decodeToString()).jsonObject
                    questions += question
                    val person = question["person"]
                    val answer =
                        if (entitled == null || (person != null && person != entitled)) {
                            null
                        } else {
                            buildJsonObject {
                                put("changeId", "00000000-0000-0000-0000-000000000001")
                                put("repositoryId", "17")
                                put("fullRef", question.getValue("fullRef"))
                                put("head", "a".repeat(40))
                                put("entitlementRevision", 1)
                                if (person == null) creator?.let { put("creator", it) }
                                more.forEach { (name, value) -> put(name, value) }
                            }
                        }
                    val bytes = (answer ?: JsonObject(emptyMap())).toString().encodeToByteArray()
                    call.sendResponseHeaders(if (answer == null) 403 else 200, bytes.size.toLong())
                    call.responseBody.write(bytes)
                }
            }
            start()
        }

    fun client() =
        StudioChangePreviewAuthority(URI("http://127.0.0.1:${server.address.port}$PATH"), "17", { "verifier" })

    override fun close() = server.stop(0)

    private companion object {
        const val PATH = "/internal/change-preview/authorize"
    }
}

private class PreviewRefreshes(
    lookup: ChangeLookup,
) {
    val book = MemoryBook()
    var loads = 0
    var loading: () -> Unit = {}
    val bundles =
        BundleFixture.bundles(
            BundleSource { BundleFixture.checkout(branch = it) },
            allowed = listOf("model/*"),
            book = book,
            authority = lookup.client(),
            previewSource =
                PreviewBundleSource { branch, sha, load ->
                    loads++
                    loading()
                    load(BundleFixture.checkout(branch = branch, commit = sha))
                },
            previewRoles = setOf(PREVIEW_ROLE),
        )
    val sources =
        BundleFixture.sources(bundles, refreshRoles = setOf(SERVED_ROLE), previewRefreshRoles = setOf(PREVIEW_ROLE))
}

private fun ApplicationTestBuilder.serve(
    refreshes: PreviewRefreshes,
    realm: TestRealm,
) = application {
    install(ContentNegotiation) { json() }
    install(StatusPages) { installAutomationErrors() }
    install(Authentication) {
        AutomationBearerProvider.register(
            this,
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), TestRealm.ISSUER, TestRealm.AUDIENCE)),
        )
    }
    routing { authenticate(AUTOMATION_AUTH) { descriptorRoutes(refreshes.sources) } }
}

private suspend fun ApplicationTestBuilder.refresh(
    token: String,
    branch: String? = null,
): HttpResponse =
    client.post("/automation/refresh" + branch?.let { "?branch=$it" }.orEmpty()) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

private suspend fun ApplicationTestBuilder.described(
    token: String,
    bundle: String? = null,
): HttpResponse =
    client.get("/automation/" + bundle?.let { "?bundle=$it" }.orEmpty()) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

private suspend fun ApplicationTestBuilder.previews(token: String): List<String> =
    described(token).json().getValue("previews").jsonArray.map {
        it.jsonObject
            .getValue("bundle")
            .jsonPrimitive.content
    }

private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

private suspend fun HttpResponse.code(): String? =
    json()["error"]
        ?.jsonObject
        ?.get("code")
        ?.jsonPrimitive
        ?.content
