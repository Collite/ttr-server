// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.embeddings

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Embeddings via the LLM gateway. The LLM gateway exposes the
 * OpenAI-shaped embeddings surface — `POST /v1/embeddings`, request
 * `{model, input:[...]}` (standard OpenAI: `input` is a string or array — the 1.x
 * `{texts:[...]}` wrapper was dropped, LG-D3), response `{data:[{index, embedding}],
 * model}` — so this client speaks that wire directly. Batched; one `data` item per input,
 * keyed by `index`, which we sort by to restore submission order.
 *
 * There is no top-level `dimensions` field: the conformed dimension is checked
 * against the actual embedding length. A mismatch is a config error (two
 * embedding spaces would fragment the corpus), surfaced as
 * [EmbeddingDimensionMismatch]. A `data` length that does not match the inputs is
 * surfaced as [EmbeddingCountMismatch] rather than silently mis-aligning vectors.
 *
 * The request names the gateway's embeddings tier ([EmbedConfig.modelId], `embedding`), never a model; the result
 * carries the model the reply names. Vectors are keyed and recalled by that model, so when the gateway moves the tier
 * to another model, recall finds nothing from the old one until a re-embed, never a mix of two spaces.
 */
class EmbeddingDimensionMismatch(
    val expected: Int,
    val actual: Int,
) : RuntimeException("embedding dimension $actual != conformed $expected")

class EmbeddingCountMismatch(
    val expected: Int,
    val actual: Int,
) : RuntimeException("embedding count $actual != requested $expected")

/**
 * The gateway answered the embed with a non-2xx [status]. A 4xx other than 429 refuses these texts (too long, say); a 429
 * or a 5xx is the gateway's state, not the texts' — [PageEmbeddingService.backfillPages] tells the two apart.
 */
class EmbeddingRequestFailed(
    val status: Int,
) : RuntimeException("LLM-gateway embeddings failed: HTTP $status") {
    /** These texts are refused: a 4xx that is not a 429. */
    val refusesTexts: Boolean get() = status in 400..499 && status != 429
}

/** The reply named a model the vector store can't key by (it is inlined in the pgvector SQL). */
class UnusableEmbeddingModel(
    val model: String,
) : RuntimeException("embedding model name '${model.take(80)}' is not usable as a vector key")

private val MODEL_KEY = Regex("[A-Za-z0-9._:/-]{1,128}")

class LlmGatewayEmbeddingsClient(
    private val http: HttpClient,
    private val baseUrl: String,
    private val config: EmbedConfig,
    private val apiKey: String = "", // ttrk- gateway key (2.0 /v1 is key-gated); blank in tests/1.x-permit-all
) : EmbeddingsPort {
    @Serializable
    private data class EmbedBody(
        val model: String,
        val input: List<String>, // standard OpenAI embeddings input (array of strings)
    )

    @Serializable
    private data class EmbedItem(
        val index: Int = 0,
        val embedding: List<Float> = emptyList(),
    )

    @Serializable
    private data class EmbedReply(
        val data: List<EmbedItem> = emptyList(),
        val model: String = "",
        @SerialName("object") val obj: String = "list",
    )

    override suspend fun embed(texts: List<String>): EmbedResult {
        if (texts.isEmpty()) return EmbedResult(emptyList(), config.modelId, config.modelVersion, config.dimensions)
        val resp: HttpResponse =
            http.post("$baseUrl/v1/embeddings") {
                contentType(ContentType.Application.Json)
                if (apiKey.isNotBlank()) bearerAuth(apiKey)
                setBody(EmbedBody(config.modelId, texts))
            }
        if (!resp.status.isSuccess()) throw EmbeddingRequestFailed(resp.status.value)
        val reply: EmbedReply = resp.body()
        if (reply.data.size != texts.size) throw EmbeddingCountMismatch(texts.size, reply.data.size)
        // Restore submission order — OpenAI-shaped responses carry an `index` per item.
        val vectors = reply.data.sortedBy { it.index }.map { it.embedding.toFloatArray() }
        vectors.forEach { v ->
            if (v.size != config.dimensions) throw EmbeddingDimensionMismatch(config.dimensions, v.size)
        }
        val model = reply.model.ifBlank { config.modelId }
        if (!MODEL_KEY.matches(model)) throw UnusableEmbeddingModel(model)
        return EmbedResult(
            vectors = vectors,
            modelId = model,
            modelVersion = config.modelVersion,
            dimensions = config.dimensions,
        )
    }
}
