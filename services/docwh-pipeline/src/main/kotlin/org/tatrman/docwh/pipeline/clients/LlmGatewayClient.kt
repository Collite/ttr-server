// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The LLM egress for the compile stage (the COMPILE stage is
 * LLM-gateway-driven). A thin chat-completion client; the compile is batch/offline
 * (never on the query path). Speaks the LLM-gateway standard OpenAI chat surface —
 * `POST /v1/chat/completions`, `{model, messages:[{role,content}]}`, reply
 * `{choices:[{message:{content}}]}`. Wiremock-tested.
 */
interface LlmGatewayClient {
    suspend fun complete(
        systemPrompt: String,
        userPrompt: String,
    ): String
}

@Serializable
private data class ChatMessage(
    val role: String,
    val content: String,
)

@Serializable
private data class ChatBody(
    val model: String,
    val messages: List<ChatMessage>,
)

@Serializable
private data class ChatReply(
    val choices: List<Choice> = emptyList(),
) {
    @Serializable
    data class Choice(
        val message: Message = Message(),
    )

    @Serializable
    data class Message(
        val content: String = "",
    )
}

/**
 * The chat call's own request timeout is [requestTimeout] (`docwh.pipeline.llmgateway.request-timeout`, default
 * [DEFAULT_REQUEST_TIMEOUT]; T8f W5-3): a compile prompt outlives [CALL_TIMEOUT], the bound the other calls of the
 * pipeline's client keep. [http] must have [HttpTimeout] installed ([pipelineHttpClient]): a per-request timeout on a
 * client without the plugin switches CIO's own bound off and leaves the call unbounded, so such a client is refused.
 */
class HttpLlmGatewayClient(
    private val http: HttpClient,
    private val baseUrl: String,
    private val model: String,
    private val apiKey: String = "", // ttrk- gateway key (2.0 /v1 is key-gated); blank in tests
    val requestTimeout: Duration = DEFAULT_REQUEST_TIMEOUT,
) : LlmGatewayClient {
    init {
        require(http.pluginOrNull(HttpTimeout) != null) {
            "the LLM gateway client needs HttpTimeout installed (pipelineHttpClient): without it the chat call is unbounded"
        }
        // a sanity bound (a sub-millisecond value is 0 on the wire). The missing unit, the slip that
        // makes `1200` 1.2 s, is refused where the value is read (llmGatewayOf)
        require(requestTimeout >= MIN_REQUEST_TIMEOUT) {
            "the LLM gateway request timeout must be at least 1s (was $requestTimeout)"
        }
    }

    // Providers add fields such as Azure content_filter_results to the chat envelope.
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun complete(
        systemPrompt: String,
        userPrompt: String,
    ): String {
        val resp: HttpResponse =
            http.post("$baseUrl/v1/chat/completions") {
                timeout { requestTimeoutMillis = requestTimeout.inWholeMilliseconds }
                contentType(ContentType.Application.Json)
                if (apiKey.isNotBlank()) bearerAuth(apiKey)
                setBody(
                    ChatBody(
                        model = model,
                        messages =
                            listOf(
                                ChatMessage("system", systemPrompt),
                                ChatMessage("user", userPrompt),
                            ),
                    ),
                )
            }
        require(resp.status.isSuccess()) { "LLM-gateway chat failed: ${resp.status}" }
        return json
            .decodeFromString<ChatReply>(resp.bodyAsText())
            .choices
            .firstOrNull()
            ?.message
            ?.content
            ?: ""
    }

    companion object {
        /** A compile prompt's answer; CIO's 15 s default degraded every live compile (T8f W5-3). */
        val DEFAULT_REQUEST_TIMEOUT: Duration = 120.seconds

        /** Below it a value is a unit slip, not a timeout. */
        val MIN_REQUEST_TIMEOUT: Duration = 1.seconds
    }
}
