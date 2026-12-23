// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.compile

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.v1.EdgeKind
import org.tatrman.docwh.pipeline.clients.LlmGatewayClient
import org.tatrman.docwh.pipeline.resolve.ResolvedPage

/**
 * One detection's answer: its [edges], whether the LLM was [called], and whether that call [failed] — it threw, its
 * answer was not pairs, or every pair it named was unknown or a self-pair. A failed detection has no
 * edges and means "could not tell", not "none"; the compile artefact records it `contradiction`/`failed`.
 */
class Detection(
    val edges: List<EdgeDraft>,
    val called: Boolean,
    val failed: Boolean,
)

/**
 * The contradiction-flag pass: asks the LLM gateway whether any
 * pages assert conflicting facts and writes `CONTRADICTS` edges.
 * Parse-safe — a malformed/failed detection yields no contradictions (never
 * crashes the run), and says it failed ([Detection.failed]).
 */
class ContradictionDetector(
    private val llmGateway: LlmGatewayClient,
    private val systemPrompt: String = SYSTEM,
) {
    private val log = LoggerFactory.getLogger(ContradictionDetector::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Pair(
        val from: Int,
        val to: Int,
    )

    /** [meter] as in [WikiCompiler.compile]. */
    suspend fun detect(
        resolved: List<ResolvedPage>,
        meter: CallMeter? = null,
    ): Detection {
        if (resolved.size < 2) return Detection(emptyList(), called = false, failed = false)
        val pages = resolved.map { it.draft }
        val validLocalIds = pages.map { it.localId }.toSet()
        val userPrompt =
            pages.joinToString("\n\n") { "page ${it.localId} (${it.kind}): ${it.title}\n${it.contentMd.take(500)}" }
        val raw =
            try {
                (meter?.call(llmGateway, systemPrompt, userPrompt) ?: llmGateway.chat(systemPrompt, userPrompt)).content
            } catch (e: CostLimitException) {
                throw e
            } catch (e: Exception) {
                log.warn("contradiction detection failed (no edges): {}", e.message)
                return Detection(emptyList(), called = true, failed = true)
            }
        return try {
            val pairs = json.decodeFromString<List<Pair>>(raw.trim())
            // Drop hallucinated endpoints: an edge is kept only if BOTH localIds
            // exist in this page set and it is not a self-edge. Otherwise the LoadApi
            // would write a CONTRADICTS edge to a non-existent node (a dangling edge
            // the graph walk later follows into nothing).
            val (valid, dangling) =
                pairs.partition { it.from != it.to && it.from in validLocalIds && it.to in validLocalIds }
            if (dangling.isNotEmpty()) {
                log.warn("dropping {} contradiction edge(s) with unknown/self localIds: {}", dangling.size, dangling)
            }
            Detection(
                valid.map { EdgeDraft(it.from, it.to, EdgeKind.CONTRADICTS) },
                called = true,
                failed = pairs.isNotEmpty() && valid.isEmpty(),
            )
        } catch (e: Exception) {
            log.warn("contradiction output parse failed (no edges): {}", e.message)
            Detection(emptyList(), called = true, failed = true)
        }
    }

    companion object {
        val SYSTEM =
            """
            You compare wiki pages and flag CONTRADICTIONS — pairs that assert
            conflicting facts about the same entity/concept. Return ONLY a JSON
            array of {"from": <localId>, "to": <localId>} pairs; [] if none.
            """.trimIndent()
    }
}
