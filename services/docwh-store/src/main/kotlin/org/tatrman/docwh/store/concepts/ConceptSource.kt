// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import org.tatrman.docwh.store.corpus.ConceptStatus

/** One concept as a source serves it: the row the mirror writes, plus the edges it mirrors. */
data class SourcedConcept(
    val qname: String,
    val kind: String,
    val labels: Map<String, String>,
    val status: ConceptStatus = ConceptStatus.PROMOTED,
    /** `IS_A` targets (qnames). */
    val isA: List<String> = emptyList(),
    /** `INVOLVES` targets (qnames). */
    val involves: List<String> = emptyList(),
)

/** A model snapshot's concepts, keyed by the snapshot's id (`RefreshConceptsRequest`). */
data class ConceptSnapshot(
    val snapshotId: String,
    val concepts: List<SourcedConcept>,
)

/** A source cannot serve a snapshot now — unreadable, unreachable, or not the snapshot asked for. */
class ConceptSourceException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Where the concept mirror reads cn from: the lexicon archive v6 the resolver already consumes
 * ([LexiconArchiveConceptSource], the default until metadata serves concepts), or metadata's `GET /v1/cn/concepts`
 * ([MetadataConceptSource]). `docwh.store.concepts.source = archive | metadata`.
 */
interface ConceptSource {
    /**
     * The current snapshot, or — with [snapshotId] — that snapshot; throws [ConceptSourceException] when the source
     * cannot serve it.
     */
    suspend fun snapshot(snapshotId: String? = null): ConceptSnapshot
}
