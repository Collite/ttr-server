// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** How much each recall plane counts in fusion (`weights`). */
data class RetrievalWeights(
    val graph: Double,
    val vector: Double,
    val keyword: Double,
)

/**
 * The retrieval profile `getContext` runs with: the mart's dials, resolved — a call's overrides over the
 * mart's `notebooks.retrieval_profile` over `docwh.store.retrieval.*` ([resolve]).
 *  - [chunking]: the chunk family (a `Chunk` producer) retrieval reads; a unit without chunks of it falls back to its
 *    legacy chunks ([ChunkResolver.LEGACY_PRODUCERS]), so a v1 corpus keeps answering.
 *  - [mmr]: λ in [0, 1] for MMR diversity, null = off. [rerank]: a reranker family, null = off.
 */
data class RetrievalProfile(
    val chunking: String,
    val k: Int,
    val graphHops: Int,
    val weights: RetrievalWeights,
    val parentReturn: Boolean,
    val mmr: Double?,
    val rerank: String?,
    val includePages: Boolean,
) {
    companion object {
        const val OFF = "off"

        /** [base] with every key [overrides] sets replaced, in order — later overrides win. */
        fun resolve(
            base: RetrievalProfile,
            vararg overrides: ProfileOverrides?,
        ): RetrievalProfile =
            overrides.filterNotNull().fold(base) { p, o ->
                p.copy(
                    chunking = o.chunking?.takeIf { it.isNotBlank() } ?: p.chunking,
                    k = o.k ?: p.k,
                    graphHops = o.graphHops ?: p.graphHops,
                    weights =
                        RetrievalWeights(
                            o.weights?.graph ?: p.weights.graph,
                            o.weights?.vector ?: p.weights.vector,
                            o.weights?.keyword ?: p.weights.keyword,
                        ),
                    parentReturn = o.parentReturn ?: p.parentReturn,
                    mmr = if (o.mmr == null) p.mmr else lambdaOf(o.mmr),
                    rerank = if (o.rerank.isNullOrBlank()) p.rerank else o.rerank.takeIf { it != OFF },
                    includePages = o.includePages ?: p.includePages,
                )
            }

        /**
         * `mmr`: `"off"` or λ — a number, or a number in a string (the proto carries a string). Anything else, or a λ
         * outside [0, 1], is an [IllegalArgumentException] (the routes answer 400).
         */
        fun lambdaOf(mmr: JsonElement): Double? {
            val p = mmr as? JsonPrimitive ?: throw IllegalArgumentException("mmr must be \"off\" or a number in [0, 1]")
            if (p is JsonNull || (p.isString && p.content == OFF)) return null
            val lambda =
                (if (p.isString) p.content.toDoubleOrNull() else p.doubleOrNull)
                    ?: throw IllegalArgumentException("mmr must be \"off\" or a number in [0, 1], was ${p.content}")
            require(lambda in 0.0..1.0) { "mmr λ must be in [0, 1], was $lambda" }
            return lambda
        }
    }
}

/** A partial weights object — an absent plane keeps the weight below it. */
@Serializable
data class WeightsOverride(
    val graph: Double? = null,
    val vector: Double? = null,
    val keyword: Double? = null,
)

/**
 * A partial profile: what a mart stores (`notebooks.retrieval_profile`, camelCase keys) and what a `getContext` call
 * overrides. Absent keys keep the value below them. `mmr` is `"off"` or λ; `rerank` is `"off"` or a family.
 */
@Serializable
data class ProfileOverrides(
    val chunking: String? = null,
    val k: Int? = null,
    val graphHops: Int? = null,
    val weights: WeightsOverride? = null,
    val parentReturn: Boolean? = null,
    val mmr: JsonElement? = null,
    val rerank: String? = null,
    val includePages: Boolean? = null,
) {
    /**
     * Refuses what [RetrievalProfile.resolve] would carry into a bad retrieval ([IllegalArgumentException]), and
     * returns it [normalized].
     */
    fun validated(): ProfileOverrides {
        k?.let { require(it in 1..MAX_K) { "k must be in 1..$MAX_K, was $it" } }
        graphHops?.let { require(it in 0..MAX_HOPS) { "graphHops must be in 0..$MAX_HOPS, was $it" } }
        weights?.let { w ->
            listOfNotNull(w.graph, w.vector, w.keyword).forEach { require(it >= 0.0) { "weights must be ≥ 0" } }
        }
        mmr?.let { RetrievalProfile.lambdaOf(it) }
        return normalized()
    }

    /**
     * `mmr` in the proto's form, a string — `"off"` or λ (`0.5` → `"0.5"`) — so a proto3-JSON reader of
     * `RetrievalProfile` takes what the store answers. A stored `mmr` it cannot read is left as is.
     */
    fun normalized(): ProfileOverrides {
        val m = mmr ?: return this
        val lambda = runCatching { RetrievalProfile.lambdaOf(m) }.getOrElse { return this }
        return copy(mmr = JsonPrimitive(lambda?.toString() ?: RetrievalProfile.OFF))
    }

    fun toJson(): JsonObject = Json.encodeToJsonElement(serializer(), this) as JsonObject

    companion object {
        const val MAX_K = 50
        const val MAX_HOPS = 3
        private val lenient = Json { ignoreUnknownKeys = true }

        val EMPTY = ProfileOverrides()

        /** A stored profile (the `retrieval_profile` column); unknown keys are ignored, a malformed one is empty. */
        fun parse(json: String): ProfileOverrides =
            runCatching { lenient.decodeFromString(serializer(), json) }.getOrDefault(EMPTY)
    }
}
