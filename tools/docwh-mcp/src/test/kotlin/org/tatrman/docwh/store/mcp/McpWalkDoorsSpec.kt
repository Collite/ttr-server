// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tatrman.docwh.store.mcp.rls.MartRlsGuard
import java.util.Base64

/**
 * The adapter forwards each node's `distance` from `library.traverse` and each mart's `nodeCount` and `graphHops`
 * from `library.listNotebooks` — the store's answer passed through as the
 * structured content. The mart reading the RLS edge reads its ACL from now carries them too; the check reads only the
 * ACL, so a caller with the mart's role still passes and one without is still denied before the walk.
 */
class McpWalkDoorsSpec :
    FunSpec({
        val reading =
            """{"id":"A","ownerUserId":"ann","visibilityRoles":["platform-area-a"],""" +
                """"memberCount":3,"nodeCount":5,"graphHops":2,"includePages":true,"conceptFloor":0.65}"""
        val seen = mutableListOf<String>()
        val listBearers = mutableListOf<String?>()
        val forwarder =
            LibraryForwarder(
                HttpClient(
                    MockEngine { request ->
                        seen += request.url.encodedPath
                        val json = headersOf("Content-Type", "application/json")
                        when (request.url.encodedPath) {
                            "/notebooks/A" -> respond(reading, HttpStatusCode.OK, json)
                            "/notebooks" -> {
                                val authorization = request.headers[HttpHeaders.Authorization]
                                listBearers += authorization
                                when (authorization) {
                                    "Bearer first-caller" -> respond("[$reading]", HttpStatusCode.OK, json)
                                    "Bearer second-caller" ->
                                        respond("""[{"id":"B","ownerUserId":"bob"}]""", HttpStatusCode.OK, json)
                                    "Bearer store-offline" ->
                                        respond(
                                            """{"error":"store_unavailable"}""",
                                            HttpStatusCode.ServiceUnavailable,
                                            json,
                                        )
                                    "Bearer gateway-rejection" ->
                                        respond(
                                            """{"error":"gateway_unauthorized"}""",
                                            HttpStatusCode.Unauthorized,
                                            json,
                                        )
                                    else ->
                                        respond(
                                            """{"error":"notebook_identity_required"}""",
                                            HttpStatusCode.Unauthorized,
                                            json,
                                        )
                                }
                            }
                            "/query" ->
                                respond("""{"error":"notebook_identity_required"}""", HttpStatusCode.Unauthorized, json)
                            "/traverse" ->
                                respond(
                                    """{"nodes":[{"id":7,"kind":"unit","title":"U","distance":1},""" +
                                        """{"id":9,"kind":"page","title":"P","distance":2}],""" +
                                        """"start":{"kind":"concept","title":"Item","qname":"cn.Item"}}""",
                                    HttpStatusCode.OK,
                                    json,
                                )
                            else -> respond("""{"error":"not_found"}""", HttpStatusCode.NotFound, json)
                        }
                    },
                ),
                "http://docwh-store:7261",
            )

        fun jwt(roles: List<String>): String {
            val payload =
                Base64.getUrlEncoder().withoutPadding().encodeToString(
                    """{"sub":"bob","realm_access":{"roles":[${roles.joinToString(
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

        test("library.traverse carries each node's distance; the ACL read ignores the reading's new fields") {
            val tools = McpTools(forwarder, MartRlsGuard(forwarder))
            seen.clear()
            val r =
                call(
                    tools,
                    "library.traverse",
                    """{"fromQname":"cn.Item","notebookId":"A","bearer":"${jwt(listOf("platform-area-a"))}"}""",
                )
            r.isError shouldBe false
            seen shouldBe listOf("/notebooks/A", "/traverse")
            r.structuredContent!!["nodes"]!!.jsonArray.map { it.jsonObject["distance"]!!.jsonPrimitive.int } shouldBe
                listOf(1, 2)
            // without the mart's role: denied at the edge, the walk never asked
            seen.clear()
            call(
                tools,
                "library.traverse",
                """{"fromQname":"cn.Item","notebookId":"A","bearer":"${jwt(listOf("platform-area-b"))}"}""",
            ).isError shouldBe true
            seen shouldBe listOf("/notebooks/A")
        }

        test("library.listNotebooks forwards each caller unchanged and preserves Store's scoped walk fields") {
            val tools = McpTools(forwarder, MartRlsGuard(forwarder), "service-writes")
            listBearers.clear()
            val r = call(tools, "library.listNotebooks", """{"bearer":"first-caller"}""")
            r.isError shouldBe false
            val mart =
                r.structuredContent!!["result"]!!
                    .jsonArray
                    .single()
                    .jsonObject
            mart["nodeCount"]!!.jsonPrimitive.long shouldBe 5
            mart["graphHops"]!!.jsonPrimitive.int shouldBe 2
            mart["includePages"]!!.jsonPrimitive.content shouldBe "true"
            mart["conceptFloor"]!!.jsonPrimitive.content shouldBe "0.65"
            val other = call(tools, "library.listNotebooks", """{"bearer":"second-caller"}""")
            other.isError shouldBe false
            val otherMarts = other.structuredContent!!["result"]!!.jsonArray
            val otherMart = otherMarts.single().jsonObject
            otherMart["id"]!!.jsonPrimitive.content shouldBe "B"
            listBearers shouldBe listOf("Bearer first-caller", "Bearer second-caller")
        }

        test("library.listNotebooks refuses missing and Store-rejected credentials") {
            val tools = McpTools(forwarder, MartRlsGuard(forwarder), "service-writes")
            listBearers.clear()
            call(tools, "library.listNotebooks", "{}").let {
                it.isError shouldBe true
                it.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "PERMISSION_DENIED"
            }
            listBearers shouldBe emptyList()
            call(tools, "library.listNotebooks", """{"bearer":"rejected-caller"}""").let {
                it.isError shouldBe true
                it.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "PERMISSION_DENIED"
            }
            listBearers shouldBe listOf("Bearer rejected-caller")
        }

        test("the list identity mapping preserves Store outages, intermediary errors and other tool replies") {
            val tools = McpTools(forwarder, MartRlsGuard(forwarder), "service-writes")
            val upstreamErrors =
                listOf(
                    "store-offline" to "store_unavailable",
                    "gateway-rejection" to "gateway_unauthorized",
                )
            for ((bearer, error) in upstreamErrors) {
                val response = call(tools, "library.listNotebooks", """{"bearer":"$bearer"}""")
                response.isError shouldBe true
                response.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe error
            }
            val bearer = jwt(listOf("platform-area-a"))
            val named = call(tools, "library.search", """{"notebookId":"A","bearer":"$bearer"}""")
            named.isError shouldBe true
            named.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "notebook_identity_required"
        }

        test("the tool descriptions say what the new fields are") {
            val tools = McpTools(forwarder)
            tools.traverse.description!! shouldContain "distance"
            tools.listNotebooks.description!! shouldContain "nodeCount"
            tools.listNotebooks.description!! shouldContain "graphHops"
            tools.listNotebooks.description!! shouldContain "includePages"
            tools.listNotebooks.description!! shouldContain "conceptFloor"
        }
    })
