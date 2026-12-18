// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.embeddings

/**
 * The embedding model egress. One multilingual model for
 * the whole corpus — a conformed dimension. The LLM-gateway `EmbedText` client
 * implements this.
 */
interface EmbeddingsPort {
    suspend fun embed(texts: List<String>): EmbedResult
}

data class EmbedResult(
    val vectors: List<FloatArray>,
    /** The model that produced [vectors]: the vector space they belong to, never the tier name asked for. */
    val modelId: String,
    val modelVersion: String,
    val dimensions: Int,
)

/**
 * The conformed corpus embedding dimension. Declared once;
 * the `doc_vectors` column N and the pipeline `EmbedConfig` must agree with it —
 * a mismatch is a config error, not two coexisting spaces.
 */
data class EmbedConfig(
    /** The model asked of the gateway: `embedding`, its embeddings tier, so the gateway alone picks the model. */
    val modelId: String,
    val modelVersion: String,
    val dimensions: Int,
)
