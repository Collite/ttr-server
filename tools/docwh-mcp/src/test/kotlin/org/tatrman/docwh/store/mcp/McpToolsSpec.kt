// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get as wmGet
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post as wmPost
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.mockk.mockk
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicInteger

/**
 * JSON↔HTTP fidelity for the `library.*` tools
 * against a Wiremock'd docwh-store. Each tool forwards to the right endpoint,
 * carries the OBO bearer through, passes the store's response (incl. Rule-6
 * `messages`) verbatim, and propagates errors as the store's status.
 */
class McpToolsSpec :
    StringSpec({
        fun wiremock() =
            WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort()).also {
                it.start()
            }

        fun forwarder(wm: WireMockServer) = LibraryForwarder(HttpClient(CIO), "http://localhost:${wm.port()}")

        fun obj(json: String) = Json.parseToJsonElement(json) as JsonObject

        "library.getContext forwards to POST /getContext with the args body + bearer" {
            val wm = wiremock()
            try {
                val response =
                    """
                    {"chunks":[
                      {"unitId":1,"matchKind":"keyword","matches":[{"unitId":1,"start":0,"end":1,"term":"X"}]},
                      {"unitId":2,"matchKind":"vector","matches":[]}
                    ],"grounded":true,"messages":[]}
                    """.trimIndent()
                wm.stubFor(
                    wmPost(urlPathEqualTo("/getContext"))
                        .withHeader("Authorization", equalTo("Bearer tok"))
                        .withRequestBody(matchingJsonPath("$.notebookId", equalTo("nb")))
                        .willReturn(
                            aResponse()
                                .withStatus(200)
                                .withHeader("Content-Type", "application/json")
                                .withBody(response),
                        ),
                )
                val result =
                    runBlocking {
                        forwarder(
                            wm,
                        ).forward(LibrarySpecs.getContext(obj("""{"notebookId":"nb","query":"q"}""")), "tok")
                    }
                result.status shouldBe 200
                result.body shouldBe response
            } finally {
                wm.stop()
            }
        }

        "two in-flight page reads return their own store responses" {
            val bothInside = CompletableDeferred<Unit>()
            val entered = AtomicInteger()
            val http =
                HttpClient(MockEngine) {
                    engine {
                        addHandler { request ->
                            val id = request.url.segments.last()
                            if (entered.incrementAndGet() == 2) bothInside.complete(Unit)
                            withTimeout(5_000) { bothInside.await() }
                            respond("""{"id":$id}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                        }
                    }
                }
            http.use {
                val server = buildDocwhMcpServer(McpTools(LibraryForwarder(http, "http://store")))
                val tool = server.tools.getValue("library.getPage").handler
                val connection = mockk<ClientConnection>()
                val pages =
                    coroutineScope {
                        listOf("41", "42")
                            .map { id ->
                                async {
                                    val args = obj("""{"id":"$id","notebookId":"nb"}""")
                                    tool(connection, CallToolRequest(CallToolRequestParams("library.getPage", args)))
                                }
                            }.awaitAll()
                    }
                pages.map { it.isError == true } shouldBe listOf(false, false)
                pages.map { it.structuredContent!!["id"]!!.jsonPrimitive.content } shouldBe listOf("41", "42")
            }
        }

        "library.getPage forwards to GET /pages/{id}" {
            val wm = wiremock()
            try {
                wm.stubFor(
                    wmGet(
                        urlPathEqualTo("/pages/42"),
                    ).willReturn(aResponse().withStatus(200).withBody("""{"id":42}""")),
                )
                val result =
                    runBlocking {
                        forwarder(wm).forward(LibrarySpecs.getPage(obj("""{"id":"42","notebookId":"nb"}""")), null)
                    }
                result.status shouldBe 200
                result.body shouldContain "42"
            } finally {
                wm.stop()
            }
        }

        "the four corpus reads forward to the store's GET routes, the list filters as query parameters" {
            val wm = wiremock()
            try {
                wm.stubFor(wmGet(urlPathEqualTo("/annotations")).willReturn(aResponse().withStatus(200).withBody("{}")))
                wm.stubFor(
                    wmGet(urlPathEqualTo("/annotations/42")).willReturn(aResponse().withStatus(200).withBody("{}")),
                )
                wm.stubFor(wmGet(urlPathEqualTo("/units/7")).willReturn(aResponse().withStatus(200).withBody("{}")))
                wm.stubFor(
                    wmGet(urlPathEqualTo("/concepts/cn.Item")).willReturn(aResponse().withStatus(200).withBody("{}")),
                )
                runBlocking {
                    val f = forwarder(wm)
                    val list =
                        LibrarySpecs.listAnnotations(
                            obj(
                                """{"notebookId":"nb 1","unitId":7,"types":["Mention[item]","Chunk"],"activeOnly":false,"bearer":"x"}""",
                            ),
                        )
                    list.path shouldBe
                        "/annotations?notebookId=nb+1&unitId=7&types=Mention%5Bitem%5D%2CChunk&activeOnly=false"
                    f.forward(list, "t").status shouldBe 200
                    f.forward(LibrarySpecs.getAnnotation(obj("""{"id":42,"notebookId":"nb"}""")), "t").status shouldBe
                        200
                    f.forward(LibrarySpecs.getUnit(obj("""{"id":7,"notebookId":"nb"}""")), "t").status shouldBe 200
                    f.forward(LibrarySpecs.getConcept(obj("""{"qname":"cn.Item"}""")), "t").status shouldBe 200
                }
                wm
                    .findAll(
                        com.github.tomakehurst.wiremock.client.WireMock
                            .getRequestedFor(urlPathEqualTo("/annotations/42")),
                    ).single()
                    .queryParameter("notebookId")
                    .firstValue() shouldBe "nb"
            } finally {
                wm.stop()
            }
        }

        "every tool has a manifest, getContext takes concepts and a profile, traverse states its limits" {
            val tools = McpTools(LibraryForwarder(HttpClient(CIO), "http://unused"))
            tools.all.map { it.name }.toSet() shouldBe
                setOf(
                    "library.getContext",
                    "library.search",
                    "library.findSimilar",
                    "library.getPage",
                    "library.traverse",
                    "library.getSource",
                    "library.listNotebooks",
                    "library.createNotebook",
                    "library.listAnnotations",
                    "library.getAnnotation",
                    "library.getUnit",
                    "library.getConcept",
                    // the Library's two entry lists
                    "library.listPages",
                    "library.listSources",
                )
            ManifestLoader().loadAll().map { it.tool.capabilityId.substringBefore(":") }.toSet() shouldBe
                tools.all.map { it.name }.toSet()
            tools.getContext.inputSchema.properties!!
                .keys shouldContainAll
                listOf("conceptIds", "includePages", "profile")
            tools.findSimilar.inputSchema.properties!!
                .keys shouldContainAll listOf("nodeKinds", "k")
            tools.traverse.description!! shouldContain "600"
            tools.traverse.description!! shouldContain "500 nearest"
            tools.traverse.description!! shouldContain "200"
        }

        "library.search + findSimilar + traverse + getSource + notebooks map to the right endpoints" {
            val wm = wiremock()
            try {
                listOf("/query", "/findSimilar", "/traverse", "/notebooks").forEach {
                    wm.stubFor(wmPost(urlPathEqualTo(it)).willReturn(aResponse().withStatus(200).withBody("[]")))
                }
                wm.stubFor(wmGet(urlPathEqualTo("/notebooks")).willReturn(aResponse().withStatus(200).withBody("[]")))
                wm.stubFor(wmGet(urlPathEqualTo("/sources/7")).willReturn(aResponse().withStatus(200).withBody("{}")))

                runBlocking {
                    val f = forwarder(wm)
                    f.forward(LibrarySpecs.search(obj("""{"notebookId":"nb"}""")), "t").status shouldBe 200
                    f.forward(LibrarySpecs.findSimilar(obj("""{"notebookId":"nb","query":"q"}""")), "t").status shouldBe
                        200
                    f.forward(LibrarySpecs.traverse(obj("""{"fromNodeId":1,"notebookId":"nb"}""")), "t").status shouldBe
                        200
                    f.forward(LibrarySpecs.getSource(obj("""{"id":"7","notebookId":"nb"}""")), "t").status shouldBe 200
                    f.forward(LibrarySpecs.listNotebooks(), "t").status shouldBe 200
                    f.forward(LibrarySpecs.createNotebook(obj("""{"displayName":"M"}""")), "t").status shouldBe 200
                }
            } finally {
                wm.stop()
            }
        }

        "an RLS denial propagates as the store's status (403)" {
            val wm = wiremock()
            try {
                wm.stubFor(
                    wmPost(urlPathEqualTo("/getContext")).willReturn(
                        aResponse().withStatus(403).withBody("""{"error":"PERMISSION_DENIED"}"""),
                    ),
                )
                val result =
                    runBlocking {
                        forwarder(
                            wm,
                        ).forward(LibrarySpecs.getContext(obj("""{"notebookId":"secret","query":"q"}""")), "tok")
                    }
                result.status shouldBe 403
                result.body shouldContain "PERMISSION_DENIED"
            } finally {
                wm.stop()
            }
        }
    })
