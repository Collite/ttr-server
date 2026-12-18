// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.embeddings

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlin.time.Duration

/**
 * The question's embedding, remembered: every `getContext` and `findSimilar` embeds its
 * question through the LLM gateway, which rate-limits the store's team, so a question asked again — a retried turn, a
 * second agent, a benchmark repeat — costs no gateway call. In front of the query side only (`VectorRecall`); the
 * corpus backfill embeds in batches, which would pass through.
 *
 * Keyed by the exact text; a hit returns the vector with the model that embedded it, so recall reads that model's
 * space. At most [size] questions, least recently asked out first; each for [ttl], which bounds how long a hit outlives
 * the gateway moving its embeddings tier to another model. A failed embed is not remembered. Size 0 = off. Hits and
 * misses are counted on [meters] ([LOOKUPS], tagged `result`).
 */
class QueryEmbeddingCache(
    private val embeddings: EmbeddingsPort,
    private val size: Int,
    private val ttl: Duration,
    private val meters: MeterRegistry = SimpleMeterRegistry(),
    private val nanoTime: () -> Long = System::nanoTime,
) : EmbeddingsPort {
    private class Entry(
        val result: EmbedResult,
        val expiresAt: Long,
    )

    private val entries =
        object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>) =
                this.size > this@QueryEmbeddingCache.size
        }

    override suspend fun embed(texts: List<String>): EmbedResult {
        if (size <= 0 || texts.size != 1) return embeddings.embed(texts)
        val text = texts.single()
        val now = nanoTime()
        val cached =
            synchronized(entries) {
                entries[text]?.takeIf { now - it.expiresAt < 0 } ?: run {
                    entries.remove(text)
                    null
                }
            }
        meters.counter(LOOKUPS, "result", if (cached == null) "miss" else "hit").increment()
        if (cached != null) return cached.result
        val result = embeddings.embed(texts)
        synchronized(entries) { entries[text] = Entry(result, now + ttl.inWholeNanoseconds) }
        return result
    }

    companion object {
        /** Query-embedding lookups, tagged `result` = `hit` | `miss`. */
        const val LOOKUPS = "docwh.store.retrieval.query.embeddings"
    }
}
