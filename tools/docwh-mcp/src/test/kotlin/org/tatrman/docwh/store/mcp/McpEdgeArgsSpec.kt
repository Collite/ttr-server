// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.store.mcp.rls.MartRlsGuard
import shared.ktor.mcp.safeMcpTool

/**
 * The `library.*` id tools cannot be steered into another mart. An id is a JSON number or a string of
 * digits, else the call is an `isError` result and nothing reaches the store (not even the RLS check's ACL read); every
 * store URL is built from encoded segments, so a `/`, `?` or `#` in a caller's value stays inside its segment.
 */
class McpEdgeArgsSpec :
    FunSpec({
        /** A store that answers `{}` and records every URL it was asked for. */
        class Store {
            val seen = mutableListOf<Url>()
            val forwarder =
                LibraryForwarder(
                    HttpClient(
                        MockEngine { request ->
                            seen += request.url
                            respond("{}", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                        },
                    ),
                    "http://docwh-store:7261",
                )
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

        val idTools =
            mapOf(
                "library.getPage" to "pages",
                "library.getSource" to "sources",
                "library.getAnnotation" to "annotations",
                "library.getUnit" to "units",
            )

        idTools.forEach { (tool, kind) ->
            test("$tool: an id carrying a query is refused, and the store sees no request — not even the ACL read") {
                val store = Store()
                val tools = McpTools(store.forwarder, MartRlsGuard(store.forwarder))
                listOf(
                    """"204?notebookId=B#"""",
                    """"204?notebookId=B&x="""",
                    """"../notebooks/B"""",
                    """"-1"""",
                    "204.5",
                    "-3",
                    """{"n":1}""",
                ).forEach { id ->
                    val r = call(tools, tool, """{"notebookId":"A","id":$id}""")
                    r.isError shouldBe true
                    r.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "INVALID_ARGUMENT"
                    r.structuredContent!!["errorCode"]!!.jsonPrimitive.content shouldBe "INVALID_ARGUMENT"
                }
                store.seen.shouldBeEmpty()
            }

            test("$tool: an id as a number or as a string of digits is one request to /$kind/204?notebookId=A") {
                val store = Store()
                val tools = McpTools(store.forwarder)
                call(tools, tool, """{"notebookId":"A","id":204}""").isError shouldBe false
                call(tools, tool, """{"notebookId":"A","id":"204"}""").isError shouldBe false
                store.seen.map { it.encodedPath } shouldContainExactly listOf("/$kind/204", "/$kind/204")
                store.seen.map { it.parameters.getAll("notebookId") } shouldContainExactly
                    listOf(listOf("A"), listOf("A"))
            }
        }

        // A model mends its own call only when it reads what was wrong with it.
        listOf(
            Triple("library.getPage", """{"id":7}""", "missing 'notebookId' arg"),
            Triple("library.getSource", """{"id":7}""", "missing 'notebookId' arg"),
            Triple("library.getAnnotation", """{"id":7}""", "missing 'notebookId' arg"),
            Triple("library.getUnit", """{"id":7,"notebookId":null}""", "missing 'notebookId' arg"),
            Triple("library.getConcept", """{}""", "missing 'qname' arg"),
            Triple("library.getUnit", """{"id":7,"notebookId":["A"]}""", "invalid notebookId"),
            Triple("library.getConcept", """{"qname":{"name":"cn.Item"}}""", "invalid qname"),
            Triple("library.listPages", """{"notebookId":"A","limit":{"n":1}}""", "invalid limit"),
            Triple("library.listAnnotations", """{"notebookId":"A","types":[["Verdict"]]}""", "invalid types"),
            Triple("library.listAnnotations", """{"notebookId":"A","types":[null]}""", "invalid types"),
            Triple("library.search", """{"query":"q","notebookId":["A"]}""", "invalid notebookId"),
        ).forEach { (tool, args, words) ->
            test("$tool refuses $args with its own words, and the store sees no request") {
                val store = Store()
                val tools = McpTools(store.forwarder, MartRlsGuard(store.forwarder))
                val params = CallToolRequestParams(tool, Json.parseToJsonElement(args) as JsonObject)
                val r = safeMcpTool(tool, 5_000) { tools.dispatch(tool, it) }(CallToolRequest(params))
                r.isError shouldBe true
                r.structuredContent!!["error"]!!.jsonPrimitive.content shouldBe "INVALID_ARGUMENT"
                r.structuredContent!!["errorCode"]!!.jsonPrimitive.content shouldBe "INVALID_ARGUMENT"
                r.structuredContent!!["detail"]?.jsonPrimitive?.content shouldBe words
                store.seen.shouldBeEmpty()
            }
        }

        test("the mart id is one query value, however it is spelled") {
            val store = Store()
            call(McpTools(store.forwarder), "library.getUnit", """{"notebookId":"A&notebookId=B","id":7}""")
            store.seen
                .single()
                .parameters
                .getAll("notebookId") shouldBe listOf("A&notebookId=B")
        }

        test("a qname is one segment; the annotation filters are query values") {
            val store = Store()
            val tools = McpTools(store.forwarder)
            call(tools, "library.getConcept", """{"qname":"cn.Item/../x?y"}""")
            call(tools, "library.listAnnotations", """{"notebookId":"A","unitId":"7&notebookId=B"}""")
            store.seen[0].encodedPath shouldBe "/concepts/cn.Item%2F..%2Fx%3Fy"
            store.seen[1].parameters.getAll("notebookId") shouldBe listOf("A")
            store.seen[1].parameters.getAll("unitId") shouldBe listOf("7&notebookId=B")
        }

        test("the RLS check reads the ACL of the mart named, as one segment: A/../B is not B") {
            val store = Store()
            runBlocking {
                MartRlsGuard(store.forwarder).check(
                    "library.getContext",
                    Json.parseToJsonElement("""{"notebookId":"A/../B","query":"q"}""") as JsonObject,
                    null,
                )
            }
            store.seen.first().encodedPath shouldBe "/notebooks/A%2F..%2FB"
        }

        test("addToNotebook's mart is one segment") {
            LibrarySpecs
                .addToNotebook(
                    Json.parseToJsonElement("""{"notebookId":"A/../B"}""") as JsonObject,
                ).path shouldBe
                "/notebooks/A%2F..%2FB/members"
        }
    })
