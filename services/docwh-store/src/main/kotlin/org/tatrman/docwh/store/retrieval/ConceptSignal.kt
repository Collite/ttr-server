// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

/**
 * The concept plane of a `getContext` call: what the caller's concepts reach in the
 * mart. [nodes] seed candidates — each a unit or page with its concept [SignalNode.score] (a concept's specificity / d,
 * the best over the concepts) and its least hop count [SignalNode.distance]; [corroboration] only boosts a candidate
 * recall found (the hub concepts below the floor).
 *
 * The caller supplies this signal after walking the graph through the published doors.
 */
data class ConceptSignal(
    val nodes: List<SignalNode> = emptyList(),
    val corroboration: List<SignalCorroboration> = emptyList(),
) {
    companion object {
        val NONE = ConceptSignal()
    }
}

/** A unit or page the concepts reach: its concept [score] and its least hop count [distance] (≥ 1) from a concept. */
data class SignalNode(
    val kind: String,
    val id: Long,
    val score: Double,
    val distance: Int,
)

/** A unit or page a hub concept reaches: it adds no candidate, its [score] boosts the one recall found. */
data class SignalCorroboration(
    val kind: String,
    val id: Long,
    val score: Double,
)

/** A field-99 message of a retrieval answer (`ResponseMessage`: severity `INFO | WARNING | ERROR`, a code, a text). */
data class RetrievalNotice(
    val code: String,
    val message: String,
    val severity: String = "WARNING",
)

/** The answer's message when concept ids arrived without a signal and the store ignores them. */
const val CONCEPT_PLANE_OFF = "retrieval/concept-plane-off"

/** The refusal (400) of a signal with more nodes, or more corroborations, than the cap. */
const val CONCEPT_SIGNAL_TOO_LARGE = "retrieval/concept-signal-too-large"

/** The refusal (400) of a signal entry no walk yields: a negative or non-finite score, a distance below 1. */
const val CONCEPT_SIGNAL_INVALID = "retrieval/concept-signal-invalid"
