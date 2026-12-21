// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.store.mcp.rls.MartRls
import org.tatrman.docwh.store.mcp.rls.MartRlsGuard
import org.tatrman.docwh.store.mcp.rls.MartScope
import org.tatrman.docwh.store.mcp.rls.RlsDecision
import java.util.Base64

/**
 * `library.listPages` and `library.listSources` over a fake docwh-store: each forwards to
 * its store route with only its own args as query values and the caller's bearer, and passes the store's answer
 * through; both are MART_READ, so a caller without the mart is denied at the edge before the store is asked for the
 * list (only the ACL read reaches it) and the RLS-denied counter moves; an unmapped tool is still refused.
 */
class McpLibraryListsSpec :
    FunSpec({
        /** A store holding mart A with a fixture owner and role; it records each URL and bearer it was asked for. */
        class Store(
            val status: HttpStatusCode = HttpStatusCode.OK,
        ) {
            val seen = mutableListOf<Url>()
            val bearers = mutableListOf<String?>()
            val forwarder =
                LibraryForwarder(
                    HttpClient(
                        MockEngine { request ->
                            seen += request.url
                            bearers += request.headers[HttpHeaders.Authorization]
                            val json = headersOf("Content-Type", "application/json")
                            when (request.url.encodedPath) {
                                "/notebooks/A" ->
                                    respond(
                                        """{"id":"A","ownerUserId":"ann","visibilityRoles":["platform-area-a"]}""",
                                        HttpStatusCode.OK,
                                        json,
                                    )
                                "/pages" ->
                                    respond(
                                        """{"pages":[{"id":9001,"kind":"CONCEPT","title":"Item"}],"nextPageToken":"t2"}""",
                                        status,
                                        json,
                                    )
                                "/sources" ->
                                    respond(
                                        """{"sources":[{"id":7,"title":"Doc","notebookId":"A"}]}""",
                                        status,
                                        json,
                                    )
                                else -> respond("""{"error":"not_found"}""", HttpStatusCode.NotFound, json)
                            }
                        },
                    ),
                    "http://docwh-store:7261",
                )
        }

        fun jwt(
            sub: String,
            roles: List<String>,
        ): String {
            val payload =
                Base64
                    .getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(
                        """{"sub":"$sub","realm_access":{"roles":[${roles.joinToString(
                            ",",
                        ) { "\"$it\"" }}]}}""".toByteArray(),
                    )
            return "h.$payload.s"
        }

        fun call(
            tools: McpTools,
            tool: String,
            args: String,
        ) = runBlocking {
            tools.dispatch(
                tool,
                CallToolRequest(CallToolRequestParams(tool, Json.parseToJsonElement(args) as JsonObject)),
            )
        }

        test("library.listPages forwards GET /pages with its own args as query values and the caller's bearer") {
            val store = Store()
            val r =
                call(
                    McpTools(store.forwarder),
                    "library.listPages",
                    """{"notebookId":"A&notebookId=B","kind":"CONCEPT","pageToken":"t1","limit":50,"bearer":"tok","sourceId":3}""",
                )
            r.isError shouldBe false
            val url = store.seen.single()
            url.encodedPath shouldBe "/pages"
            url.parameters.names() shouldBe setOf("notebookId", "kind", "pageToken", "limit")
            url.parameters.getAll("notebookId") shouldBe listOf("A&notebookId=B") // one value, however spelled
            url.parameters["kind"] shouldBe "CONCEPT"
            url.parameters["pageToken"] shouldBe "t1"
            url.parameters["limit"] shouldBe "50"
            store.bearers.single() shouldBe "Bearer tok"
            // the store's answer, verbatim, as the structured content
            r.structuredContent!!["nextPageToken"]!!.jsonPrimitive.content shouldBe "t2"
            r.structuredContent!!["pages"]!!
                .jsonArray
                .single()
                .jsonObject["title"]!!
                .jsonPrimitive.content shouldBe
                "Item"
        }

        test("library.listPages with only a mart sends only the mart") {
            val store = Store()
            call(McpTools(store.forwarder), "library.listPages", """{"notebookId":"A"}""").isError shouldBe false
            store.seen.single().let {
                it.encodedPath shouldBe "/pages"
                it.parameters.names() shouldBe setOf("notebookId")
            }
        }

        test("library.listSources forwards the mart form of GET /sources: never a documentId") {
            val store = Store()
            val r =
                call(
                    McpTools(store.forwarder),
                    "library.listSources",
                    """{"notebookId":"A","pageToken":"t1","limit":2,"documentId":"d-1","version":"1"}""",
                )
            r.isError shouldBe false
            store.seen.single().let {
                it.encodedPath shouldBe "/sources"
                it.parameters.names() shouldBe setOf("notebookId", "pageToken", "limit")
                it.parameters["documentId"].shouldBeNull()
            }
            r.structuredContent!!["sources"]!!
                .jsonArray
                .single()
                .jsonObject["id"]!!
                .jsonPrimitive.content shouldBe "7"
        }

        test("a store refusal is the tool's error, the store's body passed through") {
            val store = Store(HttpStatusCode.BadRequest)
            call(
                McpTools(store.forwarder),
                "library.listPages",
                """{"notebookId":"A","kind":"PERSON"}""",
            ).isError shouldBe
                true
        }

        for (tool in listOf("library.listPages", "library.listSources")) {
            test(
                "$tool: a caller without the mart is denied at the edge — the store sees only the ACL read; the counter moves",
            ) {
                val store = Store()
                val meters = SimpleMeterRegistry()
                val tools = McpTools(store.forwarder, MartRlsGuard(store.forwarder, meters))
                val r = call(tools, tool, """{"notebookId":"A","bearer":"${jwt("eve", listOf("platform-area-b"))}"}""")
                r.isError shouldBe true
                r.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "PERMISSION_DENIED"
                r.structuredContent!!["errorCode"]!!.jsonPrimitive.content shouldBe "PERMISSION_DENIED"
                store.seen.map { it.encodedPath } shouldContainExactly listOf("/notebooks/A")
                meters.counter("docwh_mcp_mart_rls_denied_total").count() shouldBe 1.0

                // no mart named: denied before anything is read
                val none = Store()
                val r2 =
                    call(McpTools(none.forwarder, MartRlsGuard(none.forwarder, meters)), tool, """{"bearer":"x"}""")
                r2.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "PERMISSION_DENIED"
                none.seen shouldBe emptyList()
                meters.counter("docwh_mcp_mart_rls_denied_total").count() shouldBe 2.0
            }

            test("$tool: a caller with the mart (owner or role) is allowed and forwarded") {
                for (bearer in listOf(jwt("ann", emptyList()), jwt("bob", listOf("platform-area-a")))) {
                    val store = Store()
                    val meters = SimpleMeterRegistry()
                    val r =
                        call(
                            McpTools(store.forwarder, MartRlsGuard(store.forwarder, meters)),
                            tool,
                            """{"notebookId":"A","bearer":"$bearer"}""",
                        )
                    r.isError shouldBe false
                    store.seen.map { it.encodedPath } shouldContainExactly
                        listOf("/notebooks/A", if (tool == "library.listPages") "/pages" else "/sources")
                    store.bearers.last() shouldBe "Bearer $bearer"
                    meters.counter("docwh_mcp_mart_rls_denied_total").count() shouldBe 0.0
                }
            }
        }

        test("both tools are MART_READ in the scope map; every tool has a scope; an unmapped tool is still refused") {
            MartRls.scopeOf("library.listPages") shouldBe MartScope.MART_READ
            MartRls.scopeOf("library.listSources") shouldBe MartScope.MART_READ
            val tools = McpTools(Store().forwarder)
            tools.all.map { it.name } shouldContainAll listOf("library.listPages", "library.listSources")
            tools.all.forEach { (MartRls.scopeOf(it.name) != null) shouldBe true }
            val store = Store()
            runBlocking {
                MartRlsGuard(store.forwarder).check(
                    "library.listEverything",
                    Json.parseToJsonElement("""{"notebookId":"A"}""") as JsonObject,
                    jwt("ann", emptyList()),
                )
            }.shouldBeInstanceOf<RlsDecision.Deny>()
            store.seen shouldBe emptyList()
        }

        test("the two manifests: library.listPages:v1 and library.listSources:v1, category library, idempotent") {
            val caps = ManifestLoader().loadAll().associateBy { it.tool.capabilityId }
            for (id in listOf("library.listPages:v1", "library.listSources:v1")) {
                val t = caps.getValue(id).tool
                t.category shouldBe "library"
                t.costHints.isIdempotent shouldBe true
            }
            // one manifest per tool
            caps.keys.map { it.substringBefore(":") }.toSet() shouldContainAll
                McpTools(Store().forwarder).all.map { it.name }
        }
    })
