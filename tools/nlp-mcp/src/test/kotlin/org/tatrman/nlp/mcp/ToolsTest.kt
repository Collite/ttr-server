// SPDX-License-Identifier: Apache-2.0
package org.tatrman.nlp.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.mockk
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.nlp.mcp.client.NlpAnalyzeResult
import org.tatrman.nlp.mcp.client.NlpClient
import org.tatrman.nlp.mcp.client.NlpClientException
import org.tatrman.nlp.mcp.client.NlpToken
import shared.ktor.mcp.safeMcpTool

private const val ONE = "must be a single value, not an object or a list"

class ToolsTest :
    StringSpec({
        val mockClient = mockk<NlpClient>()
        val tools = Tools(mockClient, mockk())

        fun analyzeRequest(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): CallToolRequest {
            val request = mockk<CallToolRequest>()
            coEvery { request.arguments } returns buildJsonObject(build)
            return request
        }

        "overlapping analyze calls return the language from their own RPC" {
            val client = mockk<NlpClient>()
            val concurrentTools = Tools(client, mockk())
            val arrived = Channel<Unit>(2)
            val release = CompletableDeferred<Unit>()
            coEvery { client.analyze(any(), any(), any(), any(), any()) } coAnswers {
                val text = firstArg<String>()
                arrived.send(Unit)
                release.await()
                NlpAnalyzeResult(
                    language = text,
                    languageConfidence = 1.0,
                    engineUsed = "test",
                    tokens = emptyList(),
                    sentences = emptyList(),
                    paragraphs = emptyList(),
                    entities = emptyList(),
                    traceId = "",
                    elapsedMs = 0,
                    messages = emptyList(),
                )
            }

            withTimeout(5_000) {
                val calls =
                    listOf("cs", "en").map { language ->
                        async {
                            concurrentTools.analyzeCallback(
                                analyzeRequest {
                                    put("text", language)
                                    put("ops", JsonArray(listOf(JsonPrimitive("LEMMATIZE"))))
                                },
                            )
                        }
                    }
                repeat(2) { arrived.receive() }
                release.complete(Unit)
                (calls[0].await().content.single() as TextContent).text shouldContain "Language: cs"
                (calls[1].await().content.single() as TextContent).text shouldContain "Language: en"
            }
        }

        "analyzeCallback returns error when text is missing" {
            val request = mockk<CallToolRequest>()
            coEvery { request.arguments } returns null

            val result = tools.analyzeCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            val text = (result.content[0] as TextContent).text
            assert(text == "Missing required argument: text") { "got '$text'" }
        }

        "analyzeCallback returns error when ops is missing" {
            val request = analyzeRequest { put("text", JsonPrimitive("Ahoj světe")) }

            val result = tools.analyzeCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            val text = (result.content[0] as TextContent).text
            assert(text.contains("Missing required argument: ops")) { "got '$text'" }
        }

        "analyzeCallback returns not-wired error when client is null" {
            val unwired = Tools(null, mockk())
            val request =
                analyzeRequest {
                    put("text", JsonPrimitive("Ahoj světe"))
                    put("ops", JsonArray(listOf(JsonPrimitive("LEMMATIZE"))))
                }

            val result = unwired.analyzeCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            val text = (result.content[0] as TextContent).text
            assert(text.contains("not wired")) { "Expected 'not wired' but got '$text'" }
        }

        "analyzeCallback returns formatted result on success" {
            val request =
                analyzeRequest {
                    put("text", JsonPrimitive("Ahoj světe"))
                    put("ops", JsonArray(listOf(JsonPrimitive("LEMMATIZE"))))
                }
            coEvery { mockClient.analyze(any(), any(), any(), any(), any()) } returns
                NlpAnalyzeResult(
                    language = "cs",
                    languageConfidence = 0.99,
                    engineUsed = "morphodita",
                    tokens =
                        listOf(
                            NlpToken(
                                text = "světe",
                                charStart = 5,
                                charEnd = 10,
                                lemma = "svět",
                                upos = "NOUN",
                                xpos = "NNIS5",
                                feats = emptyMap(),
                                depHead = 0,
                                depRelation = "root",
                            ),
                        ),
                    sentences = emptyList(),
                    paragraphs = emptyList(),
                    entities = emptyList(),
                    traceId = "t-1",
                    elapsedMs = 12,
                    messages = emptyList(),
                )

            val result = tools.analyzeCallback(request)

            assert(result.isError != true) { "Expected isError != true but was ${result.isError}" }
            val text = (result.content[0] as TextContent).text
            assert(text.contains("Language: cs")) { "got '$text'" }
            assert(text.contains("lemma=svět")) { "got '$text'" }
        }

        "analyzeCallback returns error response when client throws" {
            val request =
                analyzeRequest {
                    put("text", JsonPrimitive("Ahoj"))
                    put("ops", JsonArray(listOf(JsonPrimitive("LEMMATIZE"))))
                }
            coEvery { mockClient.analyze(any(), any(), any(), any(), any()) } throws
                NlpClientException("Downstream error")

            val result = tools.analyzeCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            val text = (result.content[0] as TextContent).text
            assert(text.contains("Error")) { "got '$text'" }
        }

        // A model mends its own call only when it reads what was wrong with it.
        listOf(
            """{"text":"Ahoj","ops":"NER"}""" to "ops must be a list",
            """{"text":"Ahoj","ops":[["NER"]]}""" to "ops must be a list of single values",
            """{"text":"Ahoj","ops":["NER"],"engineHints":"nametag"}""" to "engineHints must be an object",
            """{"text":"Ahoj","ops":["NER"],"engineHints":{"NER":["nametag"]}}""" to "engineHints.NER $ONE",
            """{"text":["Ahoj"],"ops":["NER"]}""" to "text $ONE",
            """{"text":"Ahoj","ops":["NER"],"language":{"code":"cs"}}""" to "language $ONE",
            """{"text":"Ahoj","ops":["NER"],"mode":["NORMAL"]}""" to "mode $ONE",
        ).forEach { (args, words) ->
            "a wrong argument is refused with its own words: $args" {
                val result =
                    safeMcpTool("analyze", 5_000) { tools.analyzeCallback(it) }(
                        CallToolRequest(CallToolRequestParams("analyze", Json.parseToJsonElement(args).jsonObject)),
                    )
                result.isError shouldBe true
                result.structuredContent
                    ?.get("errorCode")
                    ?.jsonPrimitive
                    ?.content shouldBe "INVALID_ARGUMENT"
                result.structuredContent
                    ?.get("error")
                    ?.jsonPrimitive
                    ?.content shouldBe words
                (result.content.single() as TextContent).text shouldContain words
            }
        }
    })
