// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

/**
 * The rerank plugin slot (`rerank: <family> | off`): reorders the fused pool before MMR and the cut to k —
 * a cross-encoder through the gateway, or a local one (a `rerank` processor kind). None is registered: a profile
 * naming a family is refused 422 `retrieval/rerank-unavailable`, and `off` (the default) calls nothing.
 */
fun interface RerankPort {
    suspend fun rerank(
        query: String,
        pool: List<Fused>,
    ): List<Fused>
}

/** The identity reranker — the pool as fused. */
object NoopReranker : RerankPort {
    override suspend fun rerank(
        query: String,
        pool: List<Fused>,
    ): List<Fused> = pool
}
