// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.annotation

import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.corpus.SpanRecord

/**
 * The annotation plane (`annotations`, `annotation_types`, `runs_visibility`). Annotations are
 * immutable: a re-run writes new rows, [supersede] links the old ones to them and flips the runs' visibility, nothing
 * is updated in place or deleted. `LoadApi` is the single writer. Whether an annotation is visible is a
 * property of its run, not of the row.
 *
 * Writes run inside the caller's [org.tatrman.docwh.store.tx.Transactor] boundary, so a load joins the same
 * transaction as anything written with it (`MENTIONS` edges).
 */
interface AnnotationPort {
    /**
     * Write one run's annotations and its `runs_visibility` row (with the work item's [generation], kept for the run);
     * returns the new ids in [batch] order. Idempotent by [runId] (a redelivered work item re-writes
     * nothing): a run already recorded returns its existing ids, in id order, and writes nothing.
     */
    fun load(
        runId: String,
        visibility: RunState,
        batch: List<NewAnnotation>,
        generation: String? = null,
    ): List<Long>

    fun get(id: Long): AnnotationRecord?

    /** Which of [ids] exist (lineage checks). */
    fun existing(ids: Collection<Long>): Set<Long>

    /** One page of the annotations matching [filter], by ascending id after [afterId]. */
    fun list(
        filter: AnnotationFilter,
        afterId: Long?,
        pageSize: Int,
    ): AnnotationPage

    /**
     * Promote [newRunId] to ACTIVE; when [oldRunId] is given, mark it SUPERSEDED and set each of its annotations'
     * `superseded_by` to the new run's annotation with the same `(unit_id, type, producer)` — the lowest id when
     * several match, none when nothing does. SUPERSEDED is terminal: a superseded run on either side throws.
     */
    fun supersede(
        oldRunId: String?,
        newRunId: String,
    )

    /** Every annotation on [unitId], any run, by id. */
    fun byUnit(unitId: Long): List<AnnotationRecord>

    /** The ids of every annotation on [unitIds], of any run and state (a withdrawal reads them first). */
    fun idsOfUnits(unitIds: Collection<Long>): Set<Long>

    /** A withdrawal: delete every annotation on [unitIds]; answers how many went. */
    fun deleteOfUnits(unitIds: Collection<Long>): Int

    /** The state of [runId], or null when no load recorded it. */
    fun runState(runId: String): RunState?

    /** The state and generation of each of [runIds] a load recorded (promotion retries, state recovery). */
    fun runStates(runIds: Collection<String>): Map<String, RunStateRow>

    /** Upsert registry entries by key (`POST /load/types`, and the engine set at boot). */
    fun upsertTypes(types: List<AnnotationTypeRecord>)

    fun type(key: String): AnnotationTypeRecord?

    fun types(): List<AnnotationTypeRecord>

    /** The registry's keys, without their schemas (the read side's selector check). */
    fun typeKeys(): Set<String>
}

/**
 * An annotation to write; `run_id` is the load's, `id`/`created_at` the store's. [derivedFromLocal]:
 * indices of earlier annotations of the same batch; [AnnotationPort.load] stores the ids it assigns them in
 * `derived_from`, after [derivedFrom] — the service has checked each is earlier than its own index.
 */
data class NewAnnotation(
    val unitId: Long,
    val spans: List<SpanRecord>,
    val type: String,
    val payloadJson: String,
    val producer: String,
    val producerVersion: String = "",
    val derivedFrom: List<Long> = emptyList(),
    val confidence: Double? = null,
    val reusedFrom: Long? = null,
    val derivedFromLocal: List<Int> = emptyList(),
) {
    /**
     * The `derived_from` to store for the batch's annotation at [index] whose batch took [ids]: [derivedFrom], then the
     * ids of its [derivedFromLocal] parents. A parent that is not earlier in the batch is the service's 422; here it is
     * a bug, never a row pointing at itself or at nothing.
     */
    fun storedLineage(
        index: Int,
        ids: List<Long>,
    ): List<Long> {
        if (derivedFromLocal.isEmpty()) return derivedFrom
        return derivedFrom +
            derivedFromLocal.map {
                check(it in 0 until index) { "derived_from_local $it of annotation $index is not an earlier one" }
                ids[it]
            }
    }
}

/**
 * A type filter: annotations of [type], and — for a selector `Mention[item]` — whose payload `kind` is
 * [kind]. A declared registry key like `Statement[review]` is a type, never a selector; the service decides which.
 */
data class TypeSelector(
    val type: String,
    val kind: String? = null,
)

/**
 * `ListAnnotationsRequest` after the mart is resolved: [allowedSourceIds] is the mart's member sources
 * (an annotation is visible iff its unit's source is in the mart), null for the pipeline's service identity.
 * [activeOnly] keeps the annotations of ACTIVE runs that nothing superseded — plus, with [generation], every
 * annotation of the runs of that generation (`consume.visibility: active+generation`, a step reads
 * its own plan's candidates, never another generation's). [concepts] keeps the annotations whose payload `concept` is
 * one of these qnames — the concept mirror's late `MENTIONS` link. [unitIds] keeps the annotations on
 * these units — retrieval's chunk resolution reads the chunks of many sections at once.
 * [generationProducers] (with [generation]): the producers a reprocessing generation re-runs — their ACTIVE
 * annotations are left out, so a candidate step reads the generation's output of a re-run family and never the live
 * one beside it (an empty candidate run hides the live output too); other producers are read ACTIVE as before.
 */
data class AnnotationFilter(
    val allowedSourceIds: Set<Long>?,
    val sourceId: Long? = null,
    val unitId: Long? = null,
    val types: List<TypeSelector> = emptyList(),
    val producers: List<String> = emptyList(),
    val runId: String? = null,
    val activeOnly: Boolean = true,
    val generation: String? = null,
    val generationProducers: Set<String> = emptySet(),
    val concepts: Set<String>? = null,
    val unitIds: Set<Long>? = null,
)

/** A page and the id the next one starts after (null on the last page). */
data class AnnotationPage(
    val annotations: List<AnnotationRecord>,
    val nextAfterId: Long?,
)

/**
 * A `runs_visibility` row: the run's state and the generation its load recorded — `g0` for registration traffic; null for a pre-v2 run, or a live embed/compile run loaded before docwh-pipeline recorded `g0`.
 */
data class RunStateRow(
    val state: RunState,
    val generation: String?,
)
