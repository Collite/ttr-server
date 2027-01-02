// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/** One gateway embeddings answer: the vectors in submission order, the model the reply names, the input tokens. */
class Embedded(
    val vectors: List<FloatArray>,
    val model: String,
    val tokensIn: Long,
)

/**
 * A refusal or a failure of the LLM gateway. [transient] — unreachable (0), a 5xx, a 401 (a key the gateway has not
 * reloaded yet), a 408 or a 429 (its rate window) — means "try again later" ([org.tatrman.docwh.pipeline.dispatch.isTransient]);
 * anything else is the gateway's answer about this input.
 */
class GatewayException(
    val status: Int,
    message: String,
) : RuntimeException(message) {
    val transient: Boolean get() = status == 0 || status >= 500 || status in setOf(401, 408, 429)
}

/** The embeddings surface of the LLM gateway, as the `embed` kind calls it. */
fun interface Embeddings {
    /** [texts] embedded through [route] (the gateway's tier, never a model name). */
    fun embed(
        route: String,
        texts: List<String>,
    ): Embedded
}

/**
 * The gateway's OpenAI-shaped `POST /v1/embeddings`, the shape docwh-store's
 * `LlmGatewayEmbeddingsClient` speaks: request `{model: <route>, input: [...]}`, reply `{data: [{index, embedding}],
 * model, usage: {prompt_tokens}}`, items put back in submission order by `index`. The bearer is the pipeline's gateway
 * key (`docwh.pipeline.llmgateway.api-key`). Embeddings are deterministic,
 * so no cache bypass is asked. A reply whose item count differs from the inputs is refused, never mis-aligned.
 */
class HttpEmbeddingsClient(
    private val http: HttpClient,
    private val base: String,
    private val apiKey: String,
) : Embeddings {
    private val log = LoggerFactory.getLogger(HttpEmbeddingsClient::class.java)

    @Serializable
    private data class Body(
        val model: String,
        val input: List<String>,
    )

    @Serializable
    private data class Item(
        val index: Int = 0,
        val embedding: List<Float> = emptyList(),
    )

    @Serializable
    private data class Usage(
        @SerialName("prompt_tokens") val promptTokens: Long = 0,
    )

    @Serializable
    private data class Reply(
        val data: List<Item> = emptyList(),
        val model: String = "",
        val usage: Usage = Usage(),
    )

    override fun embed(
        route: String,
        texts: List<String>,
    ): Embedded =
        runBlocking {
            val response =
                try {
                    http.post("$base/v1/embeddings") {
                        contentType(ContentType.Application.Json)
                        if (apiKey.isNotBlank()) bearerAuth(apiKey)
                        setBody(JSON.encodeToString(Body.serializer(), Body(route, texts)))
                    }
                } catch (e: Exception) {
                    throw GatewayException(0, "POST /v1/embeddings: ${e.message?.lineSequence()?.first()}")
                }
            val text = response.bodyAsText()
            if (!response.status.isSuccess()) {
                log.warn("POST /v1/embeddings → {}: {}", response.status.value, text.take(300))
                throw GatewayException(response.status.value, "POST /v1/embeddings → ${response.status.value}")
            }
            val reply = JSON.decodeFromString(Reply.serializer(), text)
            if (reply.data.size != texts.size) {
                throw GatewayException(502, "embeddings: ${reply.data.size} vectors for ${texts.size} inputs")
            }
            Embedded(
                reply.data.sortedBy { it.index }.map { it.embedding.toFloatArray() },
                reply.model.ifBlank { route },
                reply.usage.promptTokens,
            )
        }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
