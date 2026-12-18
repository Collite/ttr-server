// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.store.mcp.rls.MartRlsGuard
import java.util.Base64

/**
 * Store's mart writes use its service identity.
 * The adapter forwards `library.createNotebook` with the service token once its own admin check allowed
 * the caller. An unchecked caller (no guard) or no token configured forwards the caller's bearer, which the store
 * refuses — the service identity is never handed to a caller nothing checked.
 */
class McpMartWritesSpec :
    StringSpec({
        /** The store; a `GET /notebooks/M` (the guard's ACL read) answers [acl]. */
        class Store(
            acl: String = "{}",
        ) {
            val seen = mutableListOf<HttpRequestData>()
            val forwarder =
                LibraryForwarder(
                    HttpClient(
                        MockEngine { request ->
                            seen += request
                            val body = if (request.url.encodedPath == "/notebooks/M") acl else "{}"
                            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                        },
                    ),
                    "http://docwh-store:7261",
                )
        }

        fun jwt(vararg roles: String): String {
            val payload =
                Base64
                    .getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(
                        """{"sub":"ops","realm_access":{"roles":[${roles.joinToString(",") { "\"$it\"" }}]}}"""
                            .toByteArray(),
                    )
            return "h.$payload.s"
        }

        fun call(
            tools: McpTools,
            tool: String,
            argsJson: String,
        ) = runBlocking {
            tools.dispatch(
                tool,
                CallToolRequest(CallToolRequestParams(tool, Json.parseToJsonElement(argsJson) as JsonObject)),
            )
        }

        fun create(
            tools: McpTools,
            bearer: String,
        ) = call(tools, "library.createNotebook", """{"id":"M","displayName":"M","bearer":"$bearer"}""")

        "an admin's createNotebook reaches the store with the service token, not the caller's bearer" {
            val store = Store()
            val tools = McpTools(store.forwarder, MartRlsGuard(store.forwarder), storeServiceToken = "svc")
            create(tools, jwt("kantheon-admin")).isError shouldBe false
            val post = store.seen.single()
            post.url.encodedPath shouldBe "/notebooks"
            post.headers["Authorization"] shouldBe "Bearer svc"
            // the body is the mart, never the bearer
            Json.parseToJsonElement((post.body as TextContent).text).jsonObject.let {
                it["id"]!!.jsonPrimitive.content shouldBe "M"
                it.containsKey("bearer") shouldBe false
            }
        }

        "a non-admin is denied before the store; with no guard or no token the service token is never sent" {
            val store = Store()
            create(McpTools(store.forwarder, MartRlsGuard(store.forwarder), storeServiceToken = "svc"), jwt("reader"))
                .let {
                    it.isError shouldBe true
                    it.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "PERMISSION_DENIED"
                }
            store.seen.shouldBeEmpty()
            val caller = jwt("kantheon-admin")
            // no guard: nothing checked the caller, so its own bearer goes (the store refuses it)
            create(McpTools(store.forwarder, storeServiceToken = "svc"), caller)
            store.seen.single().headers["Authorization"] shouldBe "Bearer $caller"
            // no token configured: the caller's bearer too
            store.seen.clear()
            create(McpTools(store.forwarder, MartRlsGuard(store.forwarder)), caller)
            store.seen.single().headers["Authorization"] shouldBe "Bearer $caller"
        }

        "with a guard and the token, the read tools still forward the caller's own bearer" {
            val store = Store(acl = """{"id":"M","ownerUserId":"someone","visibilityRoles":["reader"]}""")
            val tools = McpTools(store.forwarder, MartRlsGuard(store.forwarder), storeServiceToken = "svc")
            val caller = jwt("reader")
            // a mart read (MART_READ): the guard reads the mart's ACL, then the tool's own request goes
            call(tools, "library.search", """{"notebookId":"M","text":"x","bearer":"$caller"}""").isError shouldBe false
            store.seen.single { it.url.encodedPath == "/query" }.headers["Authorization"] shouldBe "Bearer $caller"
            // a vocabulary read (AUTHENTICATED)
            call(tools, "library.getConcept", """{"qname":"cn.X","bearer":"$caller"}""").isError shouldBe false
            store.seen.single { it.url.encodedPath.startsWith("/concepts/") }.headers["Authorization"] shouldBe
                "Bearer $caller"
        }
    })
