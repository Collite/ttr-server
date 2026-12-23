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
import kotlinx.serialization.SerialName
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

    /** [complete] with what the gateway says about the call; [maxOutputTokens] caps the answer (null = no cap). */
    suspend fun chat(
        systemPrompt: String,
        userPrompt: String,
        maxOutputTokens: Int? = null,
    ): ChatAnswer = ChatAnswer(complete(systemPrompt, userPrompt))
}

/**
 * A chat answer: its [content], the call's tokens, what it cost ([costUsd]: 0 when the gateway has no price; on a
 * [cached] answer the cost it saved), the [model] that answered, and whether the answer was cut at the cap.
 */
data class ChatAnswer(
    val content: String,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val costUsd: Double = 0.0,
    val cached: Boolean = false,
    val model: String = "",
    val finishReason: String = "",
) {
    val cutAtCap: Boolean get() = finishReason == "length"
}

/** The gateway refused the call with a 4xx: nothing was asked of a provider. */
class LlmGatewayRefusedException(
    message: String,
) : IllegalArgumentException(message)

@Serializable
private data class ChatMessage(
    val role: String,
    val content: String,
)

@Serializable
private data class ChatBody(
    val model: String,
    val messages: List<ChatMessage>,
    @SerialName("max_tokens")
    val maxTokens: Int? = null,
)

@Serializable
private data class ChatReply(
    val choices: List<Choice> = emptyList(),
    val model: String? = null,
    val cached: Boolean? = null,
    val usage: TokenUsage? = null,
) {
    @Serializable
    data class Choice(
        val message: Message = Message(),
        @SerialName("finish_reason")
        val finishReason: String? = null,
    )

    @Serializable
    data class TokenUsage(
        @SerialName("prompt_tokens")
        val promptTokens: Long? = null,
        @SerialName("completion_tokens")
        val completionTokens: Long? = null,
        val cost: Double? = null,
    )

    @Serializable
    data class Message(
        val content: String? = null,
    )
}

/**
 * The chat call's own request timeout is [requestTimeout] (`docwh.pipeline.llmgateway.request-timeout`, default
 * [DEFAULT_REQUEST_TIMEOUT]): a compile prompt outlives [CALL_TIMEOUT], the bound the other calls of the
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
    ): String = chat(systemPrompt, userPrompt).content

    override suspend fun chat(
        systemPrompt: String,
        userPrompt: String,
        maxOutputTokens: Int?,
    ): ChatAnswer {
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
                        maxTokens = maxOutputTokens,
                    ),
                )
            }
        if (resp.status.value in CLIENT_ERRORS) {
            throw LlmGatewayRefusedException("LLM-gateway chat failed: ${resp.status}")
        }
        require(resp.status.isSuccess()) { "LLM-gateway chat failed: ${resp.status}" }
        val reply = json.decodeFromString<ChatReply>(resp.bodyAsText())
        val choice = reply.choices.firstOrNull()
        return ChatAnswer(
            content = choice?.message?.content.orEmpty(),
            tokensIn = reply.usage?.promptTokens ?: 0,
            tokensOut = reply.usage?.completionTokens ?: 0,
            costUsd = reply.usage?.cost ?: 0.0,
            cached = reply.cached == true,
            model = reply.model.orEmpty(),
            finishReason = choice?.finishReason.orEmpty(),
        )
    }

    companion object {
        private val CLIENT_ERRORS = 400..499

        /** A compile prompt's answer; CIO's 15 s default degraded every live compile. */
        val DEFAULT_REQUEST_TIMEOUT: Duration = 120.seconds

        /** Below it a value is a unit slip, not a timeout. */
        val MIN_REQUEST_TIMEOUT: Duration = 1.seconds
    }
}
