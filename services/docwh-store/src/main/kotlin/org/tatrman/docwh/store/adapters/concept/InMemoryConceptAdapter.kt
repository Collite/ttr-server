// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.concept

import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.tx.SnapshotStore

/** The memory profile's concept mirror; snapshot-able so a refresh rolls back with the graph writes beside it. */
class InMemoryConceptAdapter :
    ConceptPort,
    SnapshotStore {
    private val concepts = linkedMapOf<String, ConceptRecord>()
    private var last: String? = null

    override fun upsert(concepts: List<ConceptRecord>) {
        concepts.forEach { this.concepts[it.qname] = it }
        concepts.lastOrNull()?.let { last = it.snapshotId }
    }

    override fun get(qname: String): ConceptRecord? = concepts[qname]

    override fun byQnames(qnames: Collection<String>): List<ConceptRecord> =
        qnames.distinct().mapNotNull { concepts[it] }

    override fun existing(qnames: Collection<String>): Set<String> = qnames.filter { it in concepts }.toSet()

    override fun all(): List<ConceptRecord> = concepts.values.toList()

    override fun lastSnapshotId(): String? = last

    /**
     * Nothing to take: the memory profile has no isolation (a write is seen at once) and its stores are plain
     * collections, not safe under concurrent writers at all — the lock is the postgres profile's guarantee.
     */
    override fun lockMirror(exclusive: Boolean) = Unit

    override fun snapshot(): () -> Unit {
        val c = LinkedHashMap(concepts)
        val l = last
        return {
            concepts.clear()
            concepts.putAll(c)
            last = l
        }
    }
}
