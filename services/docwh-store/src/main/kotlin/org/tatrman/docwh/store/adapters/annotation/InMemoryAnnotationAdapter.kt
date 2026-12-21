// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.annotation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.model.JsonText
import org.tatrman.docwh.store.tx.SnapshotStore
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The in-memory annotation plane — the memory profile's and the specs' adapter. It takes its ids from the relational
 * plane's counter ([ids], the `corpus_node_id` stand-in), reads a unit's source through [relational] for the mart
 * filter, and refuses a type the registry does not hold, as the `annotations.type` foreign key does. Implements
 * [SnapshotStore] so a load joins the one-tx rollback.
 */
class InMemoryAnnotationAdapter(
    private val relational: RelationalPort,
    private val ids: AtomicLong,
) : AnnotationPort,
    SnapshotStore {
    private val annotations = linkedMapOf<Long, AnnotationRecord>()
    private val runs = linkedMapOf<String, RunState>()
    private val generations = linkedMapOf<String, String>()
    private val registry = linkedMapOf<String, AnnotationTypeRecord>()

    override fun load(
        runId: String,
        visibility: RunState,
        batch: List<NewAnnotation>,
        generation: String?,
    ): List<Long> {
        if (runId in runs) return annotations.values.filter { it.runId == runId }.map { it.id }
        val unknown = batch.map { it.type }.firstOrNull { it !in registry }
        check(unknown == null) { "annotation type '$unknown' is not in the registry" }
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS).toString()
        // the batch's ids first, in batch order: a row's local lineage names an earlier row's id
        val out = batch.map { ids.incrementAndGet() }
        batch.forEachIndexed { i, a ->
            val id = out[i]
            annotations[id] =
                AnnotationRecord(
                    id = id,
                    unitId = a.unitId,
                    spans = a.spans,
                    type = a.type,
                    payloadJson = JsonText.compact(a.payloadJson),
                    producer = a.producer,
                    producerVersion = a.producerVersion,
                    runId = runId,
                    derivedFrom = a.storedLineage(i, out),
                    confidence = a.confidence,
                    createdAt = now,
                    reusedFrom = a.reusedFrom,
                )
        }
        runs[runId] = visibility
        generation?.let { generations[runId] = it }
        return out
    }

    override fun get(id: Long): AnnotationRecord? = annotations[id]

    override fun existing(ids: Collection<Long>): Set<Long> = ids.filter { it in annotations }.toSet()

    override fun list(
        filter: AnnotationFilter,
        afterId: Long?,
        pageSize: Int,
    ): AnnotationPage {
        val sourceOf = HashMap<Long, Long?>()
        val matching =
            annotations.values
                .asSequence()
                .filter { afterId == null || it.id > afterId }
                .filter { filter.unitId == null || it.unitId == filter.unitId }
                .filter { filter.unitIds == null || it.unitId in filter.unitIds }
                .filter { filter.runId == null || it.runId == filter.runId }
                .filter { filter.producers.isEmpty() || it.producer in filter.producers }
                .filter { filter.types.isEmpty() || filter.types.any { s -> matches(it, s) } }
                .filter { filter.concepts == null || conceptOf(it) in filter.concepts }
                .filter {
                    !filter.activeOnly ||
                        (active(it) && (filter.generation == null || it.producer !in filter.generationProducers)) ||
                        (filter.generation != null && generations[it.runId] == filter.generation)
                }.filter {
                    val source = sourceOf.getOrPut(it.unitId) { relational.getUnit(it.unitId)?.sourceId }
                    (filter.sourceId == null || source == filter.sourceId) &&
                        (filter.allowedSourceIds == null || source in filter.allowedSourceIds)
                }.take(pageSize + 1)
                .toList()
        val page = matching.take(pageSize)
        return AnnotationPage(page, if (matching.size > pageSize) page.last().id else null)
    }

    override fun supersede(
        oldRunId: String?,
        newRunId: String,
    ) {
        check(newRunId in runs) { "run '$newRunId' was never loaded" }
        check(runs[newRunId] != RunState.SUPERSEDED) { "run '$newRunId' was superseded; promote a new run" }
        check(oldRunId == null || runs[oldRunId] != RunState.SUPERSEDED) { "run '$oldRunId' was already superseded" }
        if (oldRunId != null) {
            val replacements = annotations.values.filter { it.runId == newRunId }
            annotations.values
                .filter { it.runId == oldRunId && it.supersededBy == null }
                .forEach { old ->
                    replacements
                        .firstOrNull { it.unitId == old.unitId && it.type == old.type && it.producer == old.producer }
                        ?.let { annotations[old.id] = old.copy(supersededBy = it.id) }
                }
            if (oldRunId in runs) runs[oldRunId] = RunState.SUPERSEDED
        }
        runs[newRunId] = RunState.ACTIVE
    }

    override fun byUnit(unitId: Long): List<AnnotationRecord> = annotations.values.filter { it.unitId == unitId }

    override fun idsOfUnits(unitIds: Collection<Long>): Set<Long> =
        unitIds.toSet().let { wanted ->
            annotations.values
                .filter { it.unitId in wanted }
                .map { it.id }
                .toSet()
        }

    override fun deleteOfUnits(unitIds: Collection<Long>): Int {
        val gone = idsOfUnits(unitIds)
        // as Postgres's superseded_by FK: an annotation that stays may not point at one that goes
        annotations.values.firstOrNull { it.id !in gone && it.supersededBy in gone }?.let {
            error("annotation ${it.id} is superseded by ${it.supersededBy}, which a withdrawal would delete")
        }
        gone.forEach { annotations.remove(it) }
        return gone.size
    }

    override fun runState(runId: String): RunState? = runs[runId]

    override fun runStates(runIds: Collection<String>): Map<String, RunStateRow> =
        runIds.mapNotNull { id -> runs[id]?.let { id to RunStateRow(it, generations[id]) } }.toMap()

    override fun upsertTypes(types: List<AnnotationTypeRecord>) {
        types.forEach { registry[it.key] = it }
    }

    override fun type(key: String): AnnotationTypeRecord? = registry[key]

    override fun types(): List<AnnotationTypeRecord> = registry.values.toList()

    override fun typeKeys(): Set<String> = registry.keys.toSet()

    override fun snapshot(): () -> Unit {
        val a = LinkedHashMap(annotations)
        val r = LinkedHashMap(runs)
        val g = LinkedHashMap(generations)
        val t = LinkedHashMap(registry)
        return {
            annotations.clear()
            annotations.putAll(a)
            runs.clear()
            runs.putAll(r)
            generations.clear()
            generations.putAll(g)
            registry.clear()
            registry.putAll(t)
        }
    }

    private fun active(a: AnnotationRecord): Boolean = runs[a.runId] == RunState.ACTIVE && a.supersededBy == null

    /** The payload's `concept` when it is a string. */
    private fun conceptOf(a: AnnotationRecord): String? =
        ((Json.parseToJsonElement(a.payloadJson) as? JsonObject)?.get("concept") as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content

    private fun matches(
        a: AnnotationRecord,
        s: TypeSelector,
    ): Boolean {
        if (a.type != s.type) return false
        if (s.kind == null) return true
        val kind = (Json.parseToJsonElement(a.payloadJson) as? JsonObject)?.get("kind") as? JsonPrimitive
        return kind?.isString == true && kind.content == s.kind
    }
}
