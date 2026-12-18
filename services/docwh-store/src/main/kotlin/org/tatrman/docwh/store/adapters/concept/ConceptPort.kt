// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.concept

import org.tatrman.docwh.store.corpus.ConceptRecord

/**
 * The concept mirror's table (`concepts`): what `ConceptMirror` copied from the model, by qname.
 * Nothing is ever deleted — a concept gone from the model keeps its row, status and old snapshot id, because a
 * `MENTIONS` edge may point at it. Writes run inside the caller's `Transactor`.
 */
interface ConceptPort {
    /** Upsert [concepts] by qname, stamping each row's update time. */
    fun upsert(concepts: List<ConceptRecord>)

    fun get(qname: String): ConceptRecord?

    /** The mirrored concepts among [qnames], in one read (unknown qnames are absent). */
    fun byQnames(qnames: Collection<String>): List<ConceptRecord>

    /** Which of [qnames] are mirrored — the check that keeps a load from inventing a concept node. */
    fun existing(qnames: Collection<String>): Set<String>

    fun all(): List<ConceptRecord>

    /** The snapshot the last refresh wrote (its newest row's), null before the first. */
    fun lastSnapshotId(): String?

    /**
     * Take the mirror's lock until the CURRENT transaction ends: [exclusive] for a refresh that writes
     * a new snapshot, shared for a writer that decides by [existing] whether a concept is mirrored before it writes
     * `MENTIONS` or `ABOUT` — the annotation load, the promote, the page load. Each writer then either sees the
     * refresh's concepts or the refresh's late link sees the writer's committed rows, so no edge falls between them.
     */
    fun lockMirror(exclusive: Boolean)
}
