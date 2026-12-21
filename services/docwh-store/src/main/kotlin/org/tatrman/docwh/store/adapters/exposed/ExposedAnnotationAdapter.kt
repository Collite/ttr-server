// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.upsert
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPage
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.annotation.RunStateRow
import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.AnnotationTier
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.model.JsonText
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * The live annotation plane on Postgres (V5: `annotations`, `annotation_types`, `runs_visibility`). Runs inside the
 * caller's transaction. Ids come from the shared `corpus_node_id` sequence — a batch takes its ids in one query.
 * [list] filters with one parameterized query (ids and mart source ids are server-controlled Longs and inlined, as
 * the other planes do; every caller string is bound) and maps the page through the Exposed DSL.
 * Integration-verified (`ExposedAnnotationAdapterSpec`); the unit gate uses the in-memory adapter.
 */
class ExposedAnnotationAdapter : AnnotationPort {
    override fun load(
        runId: String,
        visibility: RunState,
        batch: List<NewAnnotation>,
        generation: String?,
    ): List<Long> {
        if (runState(runId) != null) {
            return Annotations
                .select(Annotations.id)
                .where { Annotations.runId eq runId }
                .orderBy(Annotations.id)
                .map { it[Annotations.id] }
        }
        val ids = nextCorpusIds(batch.size)
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        // ids come in batch order (ORDER BY 1), so a row's local lineage names an earlier row's id
        Annotations.batchInsert(batch.indices, shouldReturnGeneratedValues = false) { i ->
            val a = batch[i]
            val id = ids[i]
            this[Annotations.id] = id
            this[Annotations.unitId] = a.unitId
            this[Annotations.spans] = JsonText.spans(a.spans)
            this[Annotations.type] = a.type
            this[Annotations.payload] = JsonText.compact(a.payloadJson)
            this[Annotations.producer] = a.producer
            this[Annotations.producerVersion] = a.producerVersion
            this[Annotations.runId] = runId
            this[Annotations.derivedFrom] = a.storedLineage(i, ids)
            this[Annotations.confidence] = a.confidence
            this[Annotations.createdAt] = now
            this[Annotations.reusedFrom] = a.reusedFrom
        }
        RunsVisibility.insert {
            it[RunsVisibility.runId] = runId
            it[RunsVisibility.visibility] = visibility.name
            it[RunsVisibility.generation] = generation
            it[updatedAt] = now
        }
        return ids
    }

    override fun get(id: Long): AnnotationRecord? =
        Annotations
            .selectAll()
            .where { Annotations.id eq id }
            .singleOrNull()
            ?.toAnnotation()

    override fun existing(ids: Collection<Long>): Set<Long> =
        if (ids.isEmpty()) {
            emptySet()
        } else {
            Annotations
                .select(Annotations.id)
                .where { Annotations.id inList ids.distinct() }
                .map { it[Annotations.id] }
                .toSet()
        }

    override fun list(
        filter: AnnotationFilter,
        afterId: Long?,
        pageSize: Int,
    ): AnnotationPage {
        if (filter.allowedSourceIds != null &&
            filter.allowedSourceIds.isEmpty()
        ) {
            return AnnotationPage(emptyList(), null)
        }
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        afterId?.let { where += "a.id > $it" }
        filter.allowedSourceIds?.let { where += "u.source_id IN (${it.joinToString(",")})" }
        filter.sourceId?.let { where += "u.source_id = $it" }
        filter.unitId?.let { where += "a.unit_id = $it" }
        filter.unitIds?.let {
            if (it.isEmpty()) return AnnotationPage(emptyList(), null)
            where += "a.unit_id IN (${it.joinToString(",")})"
        }
        filter.runId?.let {
            where += "a.run_id = ?"
            args += it
        }
        if (filter.producers.isNotEmpty()) {
            where += filter.producers.joinToString(" OR ", "(", ")") { "a.producer = ?" }
            args += filter.producers
        }
        if (filter.types.isNotEmpty()) {
            where +=
                filter.types.joinToString(" OR ", "(", ")") { s ->
                    args += s.type
                    if (s.kind == null) {
                        "a.type = ?"
                    } else {
                        args += s.kind
                        "(a.type = ? AND a.payload->>'kind' = ?)"
                    }
                }
        }
        filter.concepts?.let {
            if (it.isEmpty()) return AnnotationPage(emptyList(), null)
            where += it.joinToString(",", "a.payload->>'concept' IN (", ")") { "?" }
            args += it
        }
        if (filter.activeOnly) {
            val live = "(r.visibility = '${RunState.ACTIVE.name}' AND a.superseded_by IS NULL)"
            val active =
                if (filter.generation == null || filter.generationProducers.isEmpty()) {
                    live
                } else {
                    args += filter.generationProducers
                    "($live AND a.producer NOT IN (${filter.generationProducers.joinToString(",") { "?" }}))"
                }
            where +=
                if (filter.generation == null) {
                    active
                } else {
                    args += filter.generation
                    "($active OR r.generation = ?)"
                }
        }
        val sql =
            "SELECT a.id FROM annotations a JOIN units u ON u.id = a.unit_id " +
                "LEFT JOIN runs_visibility r ON r.run_id = a.run_id " +
                (if (where.isEmpty()) "" else "WHERE ${where.joinToString(" AND ")} ") +
                "ORDER BY a.id LIMIT ${pageSize + 1}"
        val ids =
            TransactionManager.current().exec(sql, args = args.map { TextColumnType() to it }) { rs ->
                val out = mutableListOf<Long>()
                while (rs.next()) out += rs.getLong(1)
                out
            } ?: emptyList()
        val pageIds = ids.take(pageSize)
        val rows =
            if (pageIds.isEmpty()) {
                emptyList()
            } else {
                Annotations
                    .selectAll()
                    .where { Annotations.id inList pageIds }
                    .orderBy(Annotations.id)
                    .map { it.toAnnotation() }
            }
        return AnnotationPage(rows, if (ids.size > pageSize) pageIds.last() else null)
    }

    override fun supersede(
        oldRunId: String?,
        newRunId: String,
    ) {
        val newState = runState(newRunId)
        check(newState != null) { "run '$newRunId' was never loaded" }
        check(newState != RunState.SUPERSEDED) { "run '$newRunId' was superseded; promote a new run" }
        check(
            oldRunId == null || runState(oldRunId) != RunState.SUPERSEDED,
        ) { "run '$oldRunId' was already superseded" }
        val tx = TransactionManager.current()
        if (oldRunId != null) {
            tx.exec(
                """
                UPDATE annotations o SET superseded_by = m.new_id
                  FROM (SELECT x.id AS old_id,
                               (SELECT min(n.id) FROM annotations n
                                 WHERE n.run_id = ? AND n.unit_id = x.unit_id AND n.type = x.type
                                   AND n.producer = x.producer) AS new_id
                          FROM annotations x WHERE x.run_id = ? AND x.superseded_by IS NULL) m
                 WHERE o.id = m.old_id AND m.new_id IS NOT NULL
                """.trimIndent(),
                args = listOf(TextColumnType() to newRunId, TextColumnType() to oldRunId),
            )
            setState(oldRunId, RunState.SUPERSEDED)
        }
        setState(newRunId, RunState.ACTIVE)
    }

    override fun idsOfUnits(unitIds: Collection<Long>): Set<Long> =
        idsByIds("SELECT id FROM annotations WHERE unit_id = ANY(?)", unitIds)

    /**
     * One statement, so `superseded_by` between two of them is checked at its end: only an annotation that stays and
     * points at one that goes fails, and the withdrawal's transaction rolls back whole.
     */
    override fun deleteOfUnits(unitIds: Collection<Long>): Int =
        updateByIds("DELETE FROM annotations WHERE unit_id = ANY(?)", unitIds)

    override fun byUnit(unitId: Long): List<AnnotationRecord> =
        Annotations
            .selectAll()
            .where { Annotations.unitId eq unitId }
            .orderBy(Annotations.id)
            .map { it.toAnnotation() }

    override fun runState(runId: String): RunState? =
        RunsVisibility
            .selectAll()
            .where { RunsVisibility.runId eq runId }
            .singleOrNull()
            ?.let { RunState.valueOf(it[RunsVisibility.visibility]) }

    override fun runStates(runIds: Collection<String>): Map<String, RunStateRow> =
        if (runIds.isEmpty()) {
            emptyMap()
        } else {
            RunsVisibility
                .selectAll()
                .where { RunsVisibility.runId inList runIds }
                .associate {
                    it[RunsVisibility.runId] to
                        RunStateRow(RunState.valueOf(it[RunsVisibility.visibility]), it[RunsVisibility.generation])
                }
        }

    override fun upsertTypes(types: List<AnnotationTypeRecord>) {
        types.forEach { t ->
            AnnotationTypes.upsert {
                it[key] = t.key
                it[tier] = t.tier.name.lowercase()
                it[schema] = t.schemaJson
                it[unitLevel] = t.unitLevel
                it[feedsRecords] = t.feedsRecords
                it[version] = t.version
            }
        }
    }

    override fun type(key: String): AnnotationTypeRecord? =
        AnnotationTypes
            .selectAll()
            .where { AnnotationTypes.key eq key }
            .singleOrNull()
            ?.toType()

    override fun types(): List<AnnotationTypeRecord> =
        AnnotationTypes
            .selectAll()
            .orderBy(AnnotationTypes.key)
            .map { it.toType() }

    override fun typeKeys(): Set<String> =
        AnnotationTypes
            .select(AnnotationTypes.key)
            .map { it[AnnotationTypes.key] }
            .toSet()

    private fun setState(
        runId: String,
        state: RunState,
    ) {
        TransactionManager.current().exec(
            "UPDATE runs_visibility SET visibility = '${state.name}', updated_at = now() WHERE run_id = ?",
            args = listOf(TextColumnType() to runId),
        )
    }

    private fun ResultRow.toAnnotation() =
        AnnotationRecord(
            id = this[Annotations.id],
            unitId = this[Annotations.unitId],
            spans = JsonText.spansOf(this[Annotations.spans]),
            type = this[Annotations.type],
            payloadJson = JsonText.compact(this[Annotations.payload]),
            producer = this[Annotations.producer],
            producerVersion = this[Annotations.producerVersion],
            runId = this[Annotations.runId],
            derivedFrom = this[Annotations.derivedFrom],
            confidence = this[Annotations.confidence],
            createdAt = this[Annotations.createdAt].toInstant().toString(),
            supersededBy = this[Annotations.supersededBy],
            reusedFrom = this[Annotations.reusedFrom],
        )

    private fun ResultRow.toType() =
        AnnotationTypeRecord(
            key = this[AnnotationTypes.key],
            tier = AnnotationTier.valueOf(this[AnnotationTypes.tier].uppercase()),
            schemaJson = this[AnnotationTypes.schema],
            unitLevel = this[AnnotationTypes.unitLevel],
            feedsRecords = this[AnnotationTypes.feedsRecords],
            version = this[AnnotationTypes.version],
        )
}
