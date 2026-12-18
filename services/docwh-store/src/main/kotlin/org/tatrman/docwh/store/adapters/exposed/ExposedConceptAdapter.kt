// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.ConceptStatus
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** The concept mirror on Postgres (`concepts`, V6). One refresh stamps its rows with one time, so the newest names it. */
class ExposedConceptAdapter : ConceptPort {
    override fun upsert(concepts: List<ConceptRecord>) {
        if (concepts.isEmpty()) return
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        Concepts.batchUpsert(concepts, shouldReturnGeneratedValues = false) { c ->
            this[Concepts.qname] = c.qname
            this[Concepts.kind] = c.kind
            this[Concepts.labels] = JsonObject(c.labels.mapValues { JsonPrimitive(it.value) }).toString()
            this[Concepts.status] = c.status.name
            this[Concepts.snapshotId] = c.snapshotId
            this[Concepts.updatedAt] = now
        }
    }

    override fun get(qname: String): ConceptRecord? =
        Concepts
            .selectAll()
            .where { Concepts.qname eq qname }
            .firstOrNull()
            ?.toRecord()

    override fun byQnames(qnames: Collection<String>): List<ConceptRecord> =
        if (qnames.isEmpty()) {
            emptyList()
        } else {
            Concepts
                .selectAll()
                .where { Concepts.qname inList qnames.distinct() }
                .map { it.toRecord() }
        }

    override fun existing(qnames: Collection<String>): Set<String> =
        if (qnames.isEmpty()) {
            emptySet()
        } else {
            Concepts
                .select(Concepts.qname)
                .where { Concepts.qname inList qnames.distinct() }
                .map { it[Concepts.qname] }
                .toSet()
        }

    override fun all(): List<ConceptRecord> = Concepts.selectAll().orderBy(Concepts.qname).map { it.toRecord() }

    override fun lastSnapshotId(): String? =
        Concepts
            .select(Concepts.snapshotId)
            .orderBy(Concepts.updatedAt to SortOrder.DESC, Concepts.qname to SortOrder.ASC)
            .limit(1)
            .firstOrNull()
            ?.get(Concepts.snapshotId)

    /** A transaction-scoped advisory lock on one key; at READ COMMITTED the statements after it see what it waited for. */
    override fun lockMirror(exclusive: Boolean) {
        val fn = if (exclusive) "pg_advisory_xact_lock" else "pg_advisory_xact_lock_shared"
        TransactionManager.current().exec("SELECT $fn($MIRROR_LOCK)") { it.next() }
    }

    private fun ResultRow.toRecord() =
        ConceptRecord(
            qname = this[Concepts.qname],
            kind = this[Concepts.kind],
            labels =
                Json
                    .parseToJsonElement(
                        this[Concepts.labels],
                    ).jsonObject
                    .mapValues { it.value.jsonPrimitive.content },
            status = ConceptStatus.valueOf(this[Concepts.status]),
            snapshotId = this[Concepts.snapshotId],
        )
}

/** The advisory-lock key of the concept mirror (`docwhcm` in ASCII) — one key for the whole database. */
private const val MIRROR_LOCK = 0x646F637768636DL
