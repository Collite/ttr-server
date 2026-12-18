// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.annotation.RunStateRow
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.AnnotationTier
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.tx.Transactor
import org.slf4j.LoggerFactory
import org.tatrman.dx.protocol.EngineTypes
import org.tatrman.dx.protocol.RunVisibility

/**
 * A request the store refuses — a load, an admin write or a `/traverse` too wide: the HTTP [status]
 * and the flat `ErrorDto` slug with its detail. 400 = the request is malformed or too wide;
 * 409 = the store cannot serve it as it stands; 422 = it is well-formed but breaks a rule of the annotation plane.
 */
class LoadRefusedException(
    val status: Int,
    val slug: String,
    val detail: String,
) : RuntimeException("$slug: $detail")

/** An annotation as a load presents it: the fields to write and the `runId` it carries (empty, or the load's). */
data class AnnotationInput(
    val annotation: NewAnnotation,
    val runId: String = "",
)

/** A non-fatal note a load answers with (`messages = 99`, a WARNING `ResponseMessage`). */
data class LoadNotice(
    val code: String,
    val message: String,
)

/** `LoadAnnotationsResponse`: [mentionsLinked] = the `MENTIONS` edges this load wrote. */
data class AnnotationLoadResult(
    val ids: List<Long>,
    val mentionsLinked: Int = 0,
    val notices: List<LoadNotice> = emptyList(),
)

/**
 * The annotation write of `LoadApi` (`LoadAnnotations`). Every annotation is checked before
 * anything is written — its type is in the registry (`Import.<name>` resolves to `Import`), its payload is
 * valid against that type's schema, each span lies inside its unit's NFC text (`0 <= start < end <= code points`) on a
 * unit of the annotation's own source, a `Chunk` spans something, its `derived_from` ids exist and each
 * `derived_from_local` index names an earlier annotation of the same request (the adapter stores that one's
 * new id in `derived_from`, after the stored ids) — then the rows, the
 * run's `runs_visibility` row and the run's `MENTIONS` edges are written in ONE transaction. A run already loaded is
 * a no-op that returns its ids (idempotent by run).
 *
 * `MENTIONS`: a `Mention` whose payload names a `concept` links its unit to that
 * concept's node — `(:Unit)-[:MENTIONS {annotation_id, span_unit_id, span_start, span_end, confidence,
 * producer}]->(:Concept)` ([mentionEdge]), one edge per annotation. The graph shows the ACTIVE annotations only, as
 * every read does: a load writes the edges of an ACTIVE run, [supersede] writes the new run's and removes
 * the old run's, and a CANDIDATE or SHADOW run is linked when it is promoted. A qname the concept mirror does not hold
 * gets no edge — never an invented node — and the load answers `annotation/concept-unknown` for it; the mirror links
 * those mentions when a refresh brings the concept (`ConceptMirror`).
 */
class AnnotationLoadService(
    private val relational: RelationalPort,
    private val annotations: AnnotationPort,
    private val transactor: Transactor,
    private val graph: GraphPort,
    private val concepts: ConceptPort,
    private val schemas: PayloadSchemas = PayloadSchemas(),
) {
    fun load(
        runId: String,
        visibility: RunVisibility,
        batch: List<AnnotationInput>,
        generation: String? = null,
    ): AnnotationLoadResult {
        if (runId.isBlank()) throw LoadRefusedException(400, "run_id required", "every load names its run")
        val state =
            when (visibility) {
                RunVisibility.CANDIDATE -> RunState.CANDIDATE
                RunVisibility.ACTIVE -> RunState.ACTIVE
                RunVisibility.SHADOW -> RunState.SHADOW
                RunVisibility.RUN_VISIBILITY_UNSPECIFIED ->
                    throw LoadRefusedException(400, "visibility required", "CANDIDATE | ACTIVE | SHADOW")
            }
        return transactor.inTransaction {
            if (annotations.runState(runId) != null) {
                return@inTransaction AnnotationLoadResult(annotations.load(runId, state, emptyList()))
            }
            val registry = annotations.types().associateBy { it.key }
            // a derived Import.<name> row only satisfies the foreign key: it resolves to Import's current schema
            val declared = registry.filterValues { !it.version.startsWith(DERIVED) }.keys
            val units =
                relational
                    .unitsByIds(
                        batch.flatMap { i ->
                            i.annotation.spans.map { it.unitId } +
                                i.annotation.unitId
                        },
                    ).associateBy { it.id }
            val lineage = annotations.existing(batch.flatMap { it.annotation.derivedFrom })
            val derivedTypes = linkedMapOf<String, AnnotationTypeRecord>()
            val mentioned = arrayOfNulls<String>(batch.size) // the concept qname of each Mention that names one
            batch.forEachIndexed { i, input ->
                val a = input.annotation
                val at = "annotation $i (${a.type})"
                if (input.runId.isNotEmpty() && input.runId != runId) {
                    throw LoadRefusedException(
                        422,
                        "annotation/run",
                        "$at carries run '${input.runId}', the load is '$runId'",
                    )
                }
                if (a.producer.isBlank()) {
                    throw LoadRefusedException(
                        422,
                        "annotation/producer",
                        "$at names no producer",
                    )
                }
                val key =
                    EngineTypes.resolve(a.type, declared)
                        ?: throw LoadRefusedException(
                            422,
                            "annotation/unknown-type",
                            "$at: '${a.type}' is not in the registry",
                        )
                val type = registry.getValue(key)
                schemas.violations(type, a.payloadJson).firstOrNull()?.let { v ->
                    throw LoadRefusedException(
                        422,
                        "annotation/schema",
                        "$at: ${v.pointer.ifEmpty { "/" }}: ${v.message}",
                    )
                }
                val sourceId =
                    units[a.unitId]?.sourceId
                        ?: throw LoadRefusedException(422, "unit/not-found", "$at: unit ${a.unitId}")
                a.spans.forEach { s ->
                    val spanUnit = units[s.unitId]
                    val length = spanUnit?.codePointLength
                    if (length == null || s.start < 0 || s.start >= s.end || s.end > length) {
                        throw LoadRefusedException(
                            422,
                            "annotation/span",
                            "$at: span [${s.start}, ${s.end}) on unit ${s.unitId} " +
                                (if (length == null) "(no such unit)" else "is outside its $length code points"),
                        )
                    }
                    // a span never leaves its source: a reader of this source's mart gets offsets into this source
                    if (spanUnit.sourceId != sourceId) {
                        throw LoadRefusedException(
                            422,
                            "annotation/span",
                            "$at: span on unit ${s.unitId} is outside source $sourceId",
                        )
                    }
                }
                // a Chunk's text is sliced from its spans, so a Chunk with none would embed ""
                if (key == CHUNK && a.spans.isEmpty()) {
                    throw LoadRefusedException(422, "annotation/span", "$at: a Chunk spans its text")
                }
                a.derivedFrom.firstOrNull { it !in lineage }?.let {
                    throw LoadRefusedException(422, "annotation/lineage", "$at: derived_from $it does not exist")
                }
                // a local parent comes first in the request, so the adapter has its id when it writes this row
                a.derivedFromLocal.firstOrNull { it !in 0 until i }?.let {
                    throw LoadRefusedException(
                        422,
                        "annotation/lineage",
                        "$at: derived_from_local $it is not an earlier annotation of this request",
                    )
                }
                if (key != a.type) {
                    val derived = type.copy(key = a.type, version = DERIVED + type.version)
                    if (registry[a.type] != derived) derivedTypes.getOrPut(a.type) { derived }
                }
                if (key == MENTION) mentioned[i] = conceptOf(a.payloadJson)
            }
            // an Import.<name> no pack declared is stored under its own key with Import's schema (annotations.type is a
            // FK), marked `derived:` so it keeps resolving to Import and follows it
            if (derivedTypes.isNotEmpty()) annotations.upsertTypes(derivedTypes.values.toList())
            // a refresh adding one of these concepts either commits before `existing` or sees this load (R1)
            if (mentioned.any { it != null }) concepts.lockMirror(exclusive = false)
            val known = concepts.existing(mentioned.filterNotNull())
            val unknown =
                mentioned
                    .filterNotNull()
                    .filterNot { it in known }
                    .groupingBy { it }
                    .eachCount()
            val ids =
                annotations.load(
                    runId,
                    state,
                    batch.map {
                        it.annotation
                    },
                    generation?.takeIf { it.isNotBlank() },
                )
            val edges =
                if (state != RunState.ACTIVE) {
                    emptyList()
                } else {
                    batch.indices.mapNotNull { i ->
                        mentioned[i]?.takeIf { it in known }?.let { qname ->
                            batch[i].annotation.let {
                                mentionEdge(ids[i], it.unitId, it.spans, it.confidence, it.producer, qname)
                            }
                        }
                    }
                }
            graph.relateAll(edges)
            AnnotationLoadResult(
                ids,
                edges.size,
                unknown.map { (qname, n) ->
                    LoadNotice(
                        "annotation/concept-unknown",
                        "$qname is not a mirrored concept: $n Mention(s) of it are loaded without a MENTIONS edge; " +
                            "they are linked when the mirror holds the concept",
                    )
                },
            )
        }
    }

    /** `POST /runs/states`: the recorded state and generation of each of [runIds]; unknown ids are absent. */
    fun runStates(runIds: List<String>): Map<String, RunStateRow> {
        if (runIds.size > MAX_RUN_STATES) {
            throw LoadRefusedException(400, "runs/too-many", "${runIds.size} run ids; at most $MAX_RUN_STATES")
        }
        return transactor.inTransaction { annotations.runStates(runIds.distinct()) }
    }

    /**
     * `POST /load/supersede` (`SupersedeRunRequest`): [newRunId] becomes ACTIVE; with [oldRunId]
     * the old run becomes SUPERSEDED and its annotations point at their replacements. P2's `PromoteRun` uses both
     * forms. One transaction. SUPERSEDED is terminal (`candidate → active → superseded`): a superseded run can be
     * neither promoted again — its rows keep `superseded_by`, so nothing of it would show — nor superseded twice.
     */

    fun supersede(
        oldRunId: String?,
        newRunId: String,
    ) {
        if (newRunId.isBlank()) throw LoadRefusedException(400, "new_run_id required", "the run to promote")
        if (oldRunId == newRunId) throw LoadRefusedException(422, "run/supersede", "a run cannot supersede itself")
        transactor.inTransaction {
            when (annotations.runState(newRunId)) {
                null -> throw LoadRefusedException(422, "run/not-found", newRunId)
                RunState.SUPERSEDED ->
                    throw LoadRefusedException(422, "run/supersede", "run $newRunId was superseded; promote a new run")
                else -> Unit
            }
            if (oldRunId != null) {
                when (annotations.runState(oldRunId)) {
                    null -> throw LoadRefusedException(422, "run/not-found", oldRunId)
                    RunState.SUPERSEDED ->
                        throw LoadRefusedException(422, "run/supersede", "run $oldRunId was already superseded")
                    else -> Unit
                }
            }
            annotations.supersede(oldRunId, newRunId)
            // the graph follows the visible set: the new run's mentions in, the old run's out — the new run's after
            // the mirror's lock, so a refresh adding one of their concepts commits first or sees this promote (R1)
            concepts.lockMirror(exclusive = false)
            graph.relateAll(mentionEdgesOf(newRunId))
            oldRunId?.let { graph.unrelateAll(mentionEdgesOf(it)) }
        }
    }

    /** The `MENTIONS` edges of [runId]'s Mentions whose concept the mirror holds, read a page at a time. */
    private fun mentionEdgesOf(runId: String): List<GraphEdgeRef> {
        val mentions = mutableListOf<AnnotationRecord>()
        var after: Long? = null
        do {
            val page =
                annotations.list(
                    AnnotationFilter(
                        allowedSourceIds = null,
                        types = listOf(TypeSelector(MENTION)),
                        runId = runId,
                        activeOnly = false,
                    ),
                    after,
                    PAGE,
                )
            mentions += page.annotations
            after = page.nextAfterId
        } while (after != null)
        val qnames = mentions.associate { it.id to conceptOf(it.payloadJson) }
        val known = concepts.existing(qnames.values.filterNotNull())
        return mentions.mapNotNull { a -> qnames[a.id]?.takeIf { it in known }?.let { mentionEdge(a, it) } }
    }

    /**
     * `POST /load/types` (the pipeline calls it at pack load): upsert a pack's [types] as registry [version]. A pack extends the
     * engine registry and never overrides it: an engine key is refused, while `Import.<name>` stays a
     * pack's to declare. A structural type that feeds records, or a schema that does not compile, refuses the
     * whole registry (`annotation/registry`).
     */
    fun upsertTypes(
        version: String,
        types: List<AnnotationTypeRecord>,
    ) {
        if (version.startsWith(DERIVED)) {
            throw LoadRefusedException(422, "annotation/registry", "version '$version': '$DERIVED' is the store's")
        }
        types.firstOrNull { it.key in engineKeys }?.let {
            throw LoadRefusedException(422, "annotation/registry", "${it.key} is an engine type")
        }
        val checked = checked(version, types)
        transactor.inTransaction { annotations.upsertTypes(checked) }
    }

    /**
     * The engine registry (`EngineTypes`) as version `engine-<n>` — run at every boot; idempotent. A store
     * that already holds a newer engine (a pod of an older image booting after a newer one) is left as it is. Every
     * derived `Import.<name>` row takes the new `Import` schema in the same transaction.
     */
    fun upsertEngineTypes() {
        val engine = EngineTypes.load()
        val version = engine.first().version
        val records =
            checked(
                version,
                engine.map {
                    AnnotationTypeRecord(
                        key = it.key,
                        tier = AnnotationTier.STRUCTURAL,
                        schemaJson = it.schemaJson,
                        unitLevel = it.unitLevel,
                        feedsRecords = it.feedsRecords,
                        version = it.version,
                    )
                },
            )
        transactor.inTransaction {
            val stored = annotations.types()
            val newest = stored.filter { it.key in engineKeys }.mapNotNull { engineNumber(it.version) }.maxOrNull()
            val mine = engineNumber(version)
            if (newest != null && mine != null && newest > mine) {
                log.warn("the store holds engine-{}, this image {}: the engine registry stays", newest, version)
                return@inTransaction
            }
            val import = records.firstOrNull { it.key == IMPORT }
            val derived =
                if (import == null) {
                    emptyList()
                } else {
                    stored
                        .filter { it.version.startsWith(DERIVED) }
                        .map { import.copy(key = it.key, version = DERIVED + import.version) }
                }
            annotations.upsertTypes(records + derived)
        }
    }

    /** [types] as registry [version], each checked: a key, feeds-records rule, a schema that compiles. */
    private fun checked(
        version: String,
        types: List<AnnotationTypeRecord>,
    ): List<AnnotationTypeRecord> {
        if (version.isBlank()) {
            throw LoadRefusedException(
                400,
                "version required",
                "a registry upsert names its version",
            )
        }
        types.forEach { t ->
            if (t.key.isBlank()) throw LoadRefusedException(422, "annotation/registry", "a type has no key")
            if (t.tier == AnnotationTier.STRUCTURAL && t.feedsRecords) {
                throw LoadRefusedException(
                    422,
                    "annotation/registry",
                    "${t.key}: only a MODEL type may feed records",
                )
            }
            try {
                schemas.compile(t.schemaJson)
            } catch (e: IllegalArgumentException) {
                throw LoadRefusedException(422, "annotation/registry", "${t.key}: ${e.message}")
            }
        }
        return types.map { it.copy(version = version) }
    }

    private companion object {
        val log = LoggerFactory.getLogger(AnnotationLoadService::class.java)

        const val CHUNK = "Chunk"
        const val IMPORT = "Import"

        /** Annotations per read page when a promote collects a run's mentions. */
        const val PAGE = 500

        /** Run ids per `POST /runs/states` (a promotion's pairs, one recovery batch). */
        const val MAX_RUN_STATES = 1000

        /** The version prefix of a registry row the store derived (an undeclared `Import.<name>`), never a pack's. */
        const val DERIVED = "derived:"

        val engineKeys: Set<String> by lazy { EngineTypes.load().map { it.key }.toSet() }

        fun engineNumber(version: String): Int? =
            version.removePrefix("engine-").takeIf { it != version }?.toIntOrNull()
    }
}

/** The `Mention` annotation type (the engine registry's key). */
internal const val MENTION = "Mention"

/** A Mention payload's `concept` (a string), or null — the payload is valid JSON by now. */
internal fun conceptOf(payloadJson: String): String? =
    (Json.parseToJsonElement(payloadJson).jsonObject["concept"] as? JsonPrimitive)
        ?.takeIf { it.isString && it.content.isNotBlank() }
        ?.content

/**
 * The one `MENTIONS` edge shape — the load's, the promote's and the mirror's late link:
 * `(:Unit)-[:MENTIONS {annotation_id, span_unit_id, span_start, span_end, confidence, producer}]->(:Concept)` from the
 * annotation's first span. A span may sit on another unit of the same source, so `span_unit_id` names
 * the unit whose text the offsets index; a Mention without spans carries none of the three.
 */
internal fun mentionEdge(
    id: Long,
    unitId: Long,
    spans: List<SpanRecord>,
    confidence: Double?,
    producer: String,
    qname: String,
): GraphEdgeRef {
    val span = spans.firstOrNull()
    val properties =
        buildMap<String, Any> {
            put("annotation_id", id)
            span?.let {
                put("span_unit_id", it.unitId)
                put("span_start", it.start.toLong())
                put("span_end", it.end.toLong())
            }
            confidence?.let { put("confidence", it) }
            put("producer", producer)
        }
    return GraphEdgeRef(
        GraphNodeRef(GraphNodeRef.UNIT, unitId),
        GraphNodeRef.concept(qname),
        GraphEdgeKind.MENTIONS,
        properties = properties,
    )
}

/** [mentionEdge] for a stored annotation. */
internal fun mentionEdge(
    a: AnnotationRecord,
    qname: String,
): GraphEdgeRef = mentionEdge(a.id, a.unitId, a.spans, a.confidence, a.producer, qname)
