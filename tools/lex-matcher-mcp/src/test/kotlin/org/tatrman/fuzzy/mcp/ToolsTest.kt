// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.mcp

import io.kotest.core.spec.style.StringSpec
import io.mockk.coEvery
import io.mockk.mockk
import io.kotest.matchers.string.shouldContain
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.fuzzy.common.FuzzyMatch
import org.fuzzy.common.FuzzyMatchResponse
import org.tatrman.fuzzy.mcp.client.FuzzyClient

class ToolsTest :
    StringSpec({
        val mockClient = mockk<FuzzyClient>()
        val tools = Tools(mockClient, mockk())

        "overlapping matches retain their own candidates" {
            val client = mockk<FuzzyClient>()
            val concurrentTools = Tools(client, mockk())
            val arrived = Channel<Unit>(2)
            val release = CompletableDeferred<Unit>()
            coEvery { client.match(any(), any(), any(), any()) } coAnswers {
                val name = secondArg<String>()
                arrived.send(Unit)
                release.await()
                FuzzyMatchResponse(matches = listOf(FuzzyMatch(name, name, 0.95, "customer")), isError = false)
            }

            withTimeout(5_000) {
                val calls =
                    listOf("first-candidate", "second-candidate").map { name ->
                        async {
                            val request = mockk<CallToolRequest>()
                            coEvery { request.arguments } returns buildJsonObject { put("name", JsonPrimitive(name)) }
                            concurrentTools.matchCallback(request)
                        }
                    }
                repeat(2) { arrived.receive() }
                release.complete(Unit)
                (calls[0].await().content.single() as TextContent).text shouldContain "first-candidate"
                (calls[1].await().content.single() as TextContent).text shouldContain "second-candidate"
            }
        }

        "matchCallback returns error when name is missing" {
            val request = mockk<io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest>()
            coEvery { request.arguments } returns null

            val result = tools.matchCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            assert(result.content.isNotEmpty()) { "Expected content to be non-empty" }
            val textContent = result.content[0] as io.modelcontextprotocol.kotlin.sdk.types.TextContent
            assert(textContent.text == "Missing required argument: name") {
                "Expected 'Missing required argument: name' but got '${textContent.text}'"
            }
        }

        "matchCallback returns error when name is blank" {
            val request = mockk<io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest>()
            coEvery { request.arguments } returns buildJsonObject { }

            val result = tools.matchCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            assert(result.content.isNotEmpty()) { "Expected content to be non-empty" }
            val textContent = result.content[0] as io.modelcontextprotocol.kotlin.sdk.types.TextContent
            assert(textContent.text == "Missing required argument: name") {
                "Expected 'Missing required argument: name' but got '${textContent.text}'"
            }
        }

        "matchCallback returns successful result with matches" {
            val request = mockk<io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest>()
            coEvery { request.arguments } returns
                buildJsonObject {
                    put("name", JsonPrimitive("test"))
                }
            coEvery { mockClient.match(any(), any(), any(), any()) } returns
                FuzzyMatchResponse(
                    matches =
                        listOf(
                            FuzzyMatch(candidateId = "1", candidate = "test", score = 0.95, category = "customer"),
                        ),
                    isError = false,
                )

            val result = tools.matchCallback(request)

            assert(result.isError != true) { "Expected isError != true but was ${result.isError}" }
            assert(result.content.isNotEmpty()) { "Expected content to be non-empty" }
            val textContent = result.content[0] as? io.modelcontextprotocol.kotlin.sdk.types.TextContent
            assert(textContent != null) { "Expected TextContent but was null" }
            val text = textContent?.text ?: ""
            assert(text.contains("Match 1")) { "Expected text to contain 'Match 1' but was '$text'" }
        }

        "matchCallback returns error response when client returns error" {
            val request = mockk<io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest>()
            coEvery { request.arguments } returns
                buildJsonObject {
                    put("name", JsonPrimitive("test"))
                }
            coEvery { mockClient.match(any(), any(), any(), any()) } returns
                FuzzyMatchResponse(
                    isError = true,
                    error = "Downstream error",
                )

            val result = tools.matchCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            assert(result.content.isNotEmpty()) { "Expected content to be non-empty" }
            val textContent = result.content[0] as? io.modelcontextprotocol.kotlin.sdk.types.TextContent
            assert(textContent != null) { "Expected TextContent but was null" }
            val text = textContent?.text ?: ""
            assert(text.contains("Error")) { "Expected text to contain 'Error' but was '$text'" }
        }

        "matchCallback returns not-wired error when client is null" {
            // Stage 2.2 R2.3 — when fuzzy.client.host is blank (local no-
            // backend mode), Application passes `null` to Tools; the tool
            // must surface a clear error, not crash on the null deref.
            val unwired = Tools(null, mockk())
            val request = mockk<io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest>()
            coEvery { request.arguments } returns
                buildJsonObject {
                    put("name", JsonPrimitive("anything"))
                }

            val result = unwired.matchCallback(request)

            assert(result.isError == true) { "Expected isError=true but was ${result.isError}" }
            val textContent = result.content[0] as io.modelcontextprotocol.kotlin.sdk.types.TextContent
            assert(textContent.text.contains("not wired")) {
                "Expected 'not wired' but got '${textContent.text}'"
            }
        }
    })
