// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.docwh.store.mcp.rls.MartRlsGuard
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.util.Base64

class McpRetrievalUpstreamSpec :
    StringSpec({
        val context = "library.getContext"
        val requestBody = """{"notebookId":"M","query":"q","conceptIds":["cn.Item"],"includePages":false}"""
        val plain = """{"chunks":[],"grounded":false}"""
        val paid = """{"chunks":[{"pageId":42}],"grounded":true,"messages":[{"code":"upstream/notice"}]}"""
        val denial = """{"error":"PERMISSION_DENIED"}"""
        val caller = "h.${Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"sub":"owner"}""".toByteArray(),
        )}.s"

        class Fixture(
            upstream: String = "http://graphrag:7290/",
            upstreamStatus: HttpStatusCode = HttpStatusCode.OK,
            storeStatus: HttpStatusCode = HttpStatusCode.OK,
            storeBody: String = plain,
            upstreamDelayMs: Long = 0,
            upstreamFailure: Exception? = null,
        ) : AutoCloseable {
            val seen = mutableListOf<HttpRequestData>()
            private val http =
                HttpClient(
                    MockEngine { request ->
                        seen += request
                        when {
                            request.url.host == "graphrag" -> {
                                check(request.url.encodedPath == "/getContext")
                                upstreamFailure?.let { throw it }
                                delay(upstreamDelayMs)
                                respond(if (upstreamStatus == HttpStatusCode.OK) paid else denial, upstreamStatus)
                            }
                            request.url.encodedPath == "/notebooks/M" ->
                                respond("""{"id":"M","ownerUserId":"owner","visibilityRoles":["private"]}""")
                            request.url.encodedPath == "/getContext" -> respond(storeBody, storeStatus)
                            request.url.encodedPath == "/query" -> respond("""{"hits":[]}""")
                            else -> error("Unexpected request")
                        }
                    },
                )
            private val forwarder =
                LibraryForwarder(http, "http://docwh-store:7261", upstream, if (upstreamDelayMs == 0L) 1500 else 100)
            private val tools = McpTools(forwarder, MartRlsGuard(forwarder), storeServiceToken = "store-service-token")

            suspend fun call(
                bearer: String = caller,
                tool: String = context,
            ) = tools.dispatch(
                tool,
                CallToolRequest(
                    CallToolRequestParams(
                        tool,
                        JsonObject(
                            Json
                                .parseToJsonElement(
                                    if (tool == context) requestBody else """{"notebookId":"M","text":"q"}""",
                                ).jsonObject + ("bearer" to JsonPrimitive(bearer)),
                        ),
                    ),
                ),
            )

            fun routes() = seen.map { "${it.url.host}${it.url.encodedPath}" }

            fun verifyContextRequest(request: HttpRequestData) {
                request.headers[HttpHeaders.Authorization] shouldBe "Bearer $caller"
                Json.parseToJsonElement((request.body as TextContent).text) shouldBe
                    Json.parseToJsonElement(requestBody)
            }

            override fun close() = http.close()
        }

        "blank upstream keeps the direct answer and caller" {
            Fixture(upstream = " ").use { f ->
                f.call().structuredContent shouldBe Json.parseToJsonElement(plain)
                f.routes() shouldBe listOf("docwh-store/notebooks/M", "docwh-store/getContext")
                f.verifyContextRequest(f.seen.last())
            }
        }

        "paid upstream receives the scoped request after the store ACL check and keeps its messages" {
            Fixture().use { f ->
                f.call().structuredContent shouldBe Json.parseToJsonElement(paid)
                f.routes() shouldBe listOf("docwh-store/notebooks/M", "graphrag/getContext")
                f.verifyContextRequest(f.seen.last())
            }
        }

        "upstream server error, disconnect and deadline each retry the store once with the same scoped request" {
            val storeBody = """{"chunks":[],"grounded":false,"messages":[{"code":"store/notice"}]}"""
            listOf(
                Fixture(upstreamStatus = HttpStatusCode.BadGateway, storeBody = storeBody),
                Fixture(upstreamFailure = IOException("connection lost"), storeBody = storeBody),
                Fixture(upstreamDelayMs = 10_000, storeBody = storeBody),
            ).forEach { fixture ->
                fixture.use { f ->
                    val messages = f.call().structuredContent!!["messages"]!!.jsonArray
                    messages.map { it.jsonObject["code"] } shouldBe
                        listOf(JsonPrimitive("store/notice"), JsonPrimitive("retrieval/concept-plane-off"))
                    messages.last().jsonObject["severity"] shouldBe JsonPrimitive("WARNING")
                    f.routes() shouldBe
                        listOf("docwh-store/notebooks/M", "graphrag/getContext", "docwh-store/getContext")
                    f.seen.drop(1).forEach(f::verifyContextRequest)
                }
            }
        }

        "an unresolved upstream retries the store once with the original scoped request and caller" {
            Fixture(upstreamFailure = UnresolvedAddressException()).use { f ->
                val result = f.call()
                result.isError shouldBe false
                val answer = result.structuredContent!!
                JsonObject(answer - "messages") shouldBe Json.parseToJsonElement(plain)
                val warning = answer["messages"]!!.jsonArray.single().jsonObject
                warning["code"] shouldBe JsonPrimitive("retrieval/concept-plane-off")
                warning["severity"] shouldBe JsonPrimitive("WARNING")
                f.routes() shouldBe listOf("docwh-store/notebooks/M", "graphrag/getContext", "docwh-store/getContext")
                f.seen.drop(1).forEach(f::verifyContextRequest)
            }
        }

        "upstream cancellation propagates without a store retry" {
            Fixture(upstreamFailure = CancellationException("caller cancelled")).use { f ->
                shouldThrow<CancellationException> { f.call() }.message shouldBe "caller cancelled"
                f.routes() shouldBe listOf("docwh-store/notebooks/M", "graphrag/getContext")
            }
        }

        "an existing concept-plane-off warning in the fallback answer is kept once" {
            val storeBody = """{"chunks":[],"messages":[{"severity":"WARNING","code":"retrieval/concept-plane-off"}]}"""
            Fixture(upstreamStatus = HttpStatusCode.BadGateway, storeBody = storeBody).use { f ->
                f.call().structuredContent shouldBe Json.parseToJsonElement(storeBody)
                f.routes() shouldBe listOf("docwh-store/notebooks/M", "graphrag/getContext", "docwh-store/getContext")
            }
        }

        "ordinary tools keep using the store and its mart check" {
            Fixture().use { f ->
                f.call(tool = "library.search").isError shouldBe false
                f.routes() shouldBe listOf("docwh-store/notebooks/M", "docwh-store/query")
                f.seen.last().headers[HttpHeaders.Authorization] shouldBe "Bearer $caller"
            }
        }

        "a denied mart reaches neither retrieval destination" {
            Fixture().use { f ->
                val result = f.call(bearer = "invalid")
                result.isError shouldBe true
                result.structuredContent!!["error"] shouldBe JsonPrimitive("PERMISSION_DENIED")
                f.routes() shouldBe listOf("docwh-store/notebooks/M")
            }
        }

        "upstream caller denials are returned without a retry" {
            listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden).forEach { status ->
                Fixture(upstreamStatus = status).use { f ->
                    val result = f.call()
                    result.isError shouldBe true
                    result.structuredContent shouldBe Json.parseToJsonElement(denial)
                    f.routes() shouldBe listOf("docwh-store/notebooks/M", "graphrag/getContext")
                }
            }
        }

        "a caller denial on the fallback is returned verbatim" {
            Fixture(
                upstreamStatus = HttpStatusCode.BadGateway,
                storeStatus = HttpStatusCode.Forbidden,
                storeBody = denial,
            ).use { f ->
                val result = f.call()
                result.isError shouldBe true
                result.structuredContent shouldBe Json.parseToJsonElement(denial)
                f.routes() shouldBe listOf("docwh-store/notebooks/M", "graphrag/getContext", "docwh-store/getContext")
                f.seen.drop(1).forEach(f::verifyContextRequest)
            }
        }
    })
