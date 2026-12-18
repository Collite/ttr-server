// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import org.tatrman.docwh.store.corpus.SpanRecord

/** How a chunk surfaced (`RetrievalLead`). */
enum class RetrievalLead { GRAPH, VECTOR, KEYWORD }

/** The recall plane behind the search match, independent of the fused lead. */
enum class MatchKind { KEYWORD, VECTOR, CONCEPT }

data class ContextMatch(
    val unitId: Long,
    val start: Int,
    val end: Int,
    val term: String,
)

/**
 * A Store retrieval citation onto a unit's chunk or a page (`Citation`). [sourceRef] is
 * `docwh://{notebook}/{source}/{unit}#c{start}-{end}` for a chunk (the span's code-point offsets),
 * `docwh://{notebook}/page/{page}` for a page. [partId] is [unitId] under its v1 name, one release.
 */
data class Citation(
    val sourceId: Long,
    val unitId: Long,
    val pageId: Long? = null,
    val title: String,
    val locator: String, // "¶12" / "page"
    val sourceRef: String,
) {
    val partId: Long get() = unitId
}

/**
 * A retrieved, cited chunk (`ContextChunk`): a `Chunk` annotation ([chunkId], [span] on its section
 * [unitId]) or a page ([pageId]; unit, chunk and span absent). [text] is the chunk's text — or, with the profile's
 * `parentReturn`, its section's whole text, [span] marking the chunk in it. [mentionIds] are the `Mention` annotations
 * (their `MENTIONS` edges) inside the chunk's span. [partId] is [unitId] under its v1 name, one release.
 *
 * [score] depends on the call: `findSimilar`'s is the hit's cosine (`1 − distance`), not normalized;
 * `getContext`'s is the fused score, its recall planes max-normalized over the candidates ([HybridFusion]), so the top
 * hit's plane is 1 — a rank, not an absolute similarity.
 */
data class RetrievedChunk(
    val unitId: Long,
    val sourceId: Long,
    val pageId: Long? = null,
    val text: String,
    val score: Double,
    val lead: RetrievalLead,
    val citation: Citation,
    val chunkId: Long? = null,
    val span: SpanRecord? = null,
    val mentionIds: List<Long> = emptyList(),
    val matches: List<ContextMatch> = emptyList(),
    val matchKind: MatchKind? = null,
) {
    val partId: Long get() = unitId
}

/**
 * The result of `getContext`. `grounded = false` is the NO_GROUNDING signal —
 * nothing in-mart cleared `min-score` and no named concept is mentioned, so [chunks] is empty and NO fabricated
 * citations are returned (`STATUS_NO_GROUNDING`; a client renders a
 * CALLOUT). An empty mart yields the same empty, non-grounded result — never an
 * error. [messages] are the answer's field-99 messages (e.g. [CONCEPT_PLANE_OFF]); none on most answers.
 */
data class ContextResult(
    val chunks: List<RetrievedChunk>,
    val grounded: Boolean,
    val messages: List<RetrievalNotice> = emptyList(),
)

/** A refused retrieval: the HTTP status and the flat `ErrorDto` slug the routes answer with. */
class RetrievalRefusedException(
    val status: Int,
    val slug: String,
    override val message: String,
) : RuntimeException(message)
