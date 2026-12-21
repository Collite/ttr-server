// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import com.google.protobuf.ByteString
import com.google.protobuf.util.JsonFormat
import org.tatrman.docwh.pipeline.catalog.AssetStage
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.clients.SourceTreeLoaded
import org.tatrman.docwh.pipeline.clients.LoadAnnotationsResult
import org.tatrman.docwh.pipeline.clients.StoreAnnotation
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.clients.StoreConcept
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.clients.StoreGraphNode
import org.tatrman.docwh.pipeline.clients.StoreTraversal
import org.tatrman.docwh.pipeline.clients.StoreNodeVector
import org.tatrman.docwh.pipeline.clients.StoreNotebook
import org.tatrman.docwh.pipeline.clients.StorePage
import org.tatrman.docwh.pipeline.clients.StoreUnitView
import org.tatrman.docwh.pipeline.clients.StoreRunState
import org.tatrman.docwh.pipeline.clients.StoreSource
import org.tatrman.docwh.pipeline.clients.StoreSourceTree
import org.tatrman.docwh.pipeline.clients.StoreTreeUnit
import org.tatrman.docwh.pipeline.clients.StoreUnit
import org.tatrman.docwh.pipeline.clients.StoreWithdrawn
import org.tatrman.docwh.pipeline.kinds.AssetBytes
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.stage.AssetContent
import org.tatrman.docwh.pipeline.stage.StageObject
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.dx.protocol.RunVisibility
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock the specs move by hand (vt, debounce). */
class TestClock(
    var now: Instant = Instant.parse("2026-10-31T10:00:00Z"),
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(seconds: Long) {
        now = now.plusSeconds(seconds)
    }
}

/** The PX registrations (`registrations/<doc>.json`) as requests, the document's bytes in `content`. */
object Registrations {
    fun of(
        doc: String,
        edit: RegisterAssetRequest.Builder.() -> Unit = {},
    ): RegisterAssetRequest {
        val b = RegisterAssetRequest.newBuilder()
        JsonFormat.parser().merge(Files.readString(TestPack.dir.resolve("registrations/$doc.json")), b)
        val ref = b.contentRef
        b.clearContentRef()
        b.content = ByteString.copyFrom(Files.readAllBytes(TestPack.dir.resolve(ref)))
        b.edit()
        return b.build()
    }
}

/** The stage in memory; [open] serves an object as the Seaweed store does, its tag the bytes' quoted SHA-256 prefix. */
class MemoryStage :
    AssetStage,
    AssetBytes,
    AssetContent {
    val objects = linkedMapOf<String, ByteArray>()

    override fun put(
        sourceFeed: String,
        assetId: String,
        originalName: String,
        mimeType: String,
        content: ByteArray,
    ): String =
        "$sourceFeed/$assetId-${RegisterAssetService.sha256Hex(content).take(12)}-$originalName".also {
            objects[it] = content
        }

    override fun find(assetRef: String): ByteArray? = objects[assetRef]

    override fun get(assetRef: String): ByteArray = objects[assetRef] ?: error("no object $assetRef")

    override fun open(assetRef: String): StageObject? =
        objects[assetRef]?.let {
            StageObject(it.inputStream(), it.size.toLong(), "\"${RegisterAssetService.sha256Hex(it).take(32)}\"")
        }
}

/**
 * docwh-store in memory, as far as the processing loop calls it: the unit tree (ids from 1000), annotation loads
 * idempotent by run, the annotation reads by unit or source and types — active only, plus a generation's runs with its
 * re-run producers' live output left out — and `runs_visibility` ([runState]) with supersede. [failNext] makes
 * the next call throw (a transient or a refusal), [failTimes] the next n calls; [refuseAnnotationsOf] makes every
 * annotation read of those units answer 400. A [seed]ed annotation's run is ACTIVE.
 */
class FakeStore : StoreClient {
    data class Source(
        val notebookId: String,
        val source: StoreSource,
        val units: List<StoreUnit>,
    )

    val sources = linkedMapOf<Long, Source>()
    val annotations = mutableListOf<StoreAnnotation>()
    private val runs = linkedMapOf<String, List<Long>>()

    /** `runs_visibility`: run id → (state, generation). */
    val runState = linkedMapOf<String, Pair<String, String?>>("seed" to ("ACTIVE" to null))
    val superseded = mutableListOf<Pair<String?, String>>()
    var nextId = 1000L
    private val failures = ArrayDeque<StoreException>()
    var refuseAnnotationsOf: Set<Long> = emptySet()
    val calls = mutableListOf<String>()

    var failNext: StoreException?
        get() = failures.firstOrNull()
        set(value) {
            failures.clear()
            value?.let(failures::addLast)
        }

    fun failTimes(
        n: Int,
        e: StoreException,
    ) = repeat(n) { failures.addLast(e) }

    private fun guard(call: String) {
        calls += call
        failures.removeFirstOrNull()?.let { throw it }
    }

    fun unitsOfSource(id: Long): List<StoreUnit> = sources.getValue(id).units

    fun sectionsOf(documentId: String): List<StoreUnit> =
        sources.values
            .single { it.source.metadata["documentId"]?.single == documentId }
            .units
            .filter { it.kind == "SECTION" }

    override fun loadSource(
        notebookId: String,
        source: StoreSource,
        units: List<StoreUnit>,
    ): SourceTreeLoaded {
        guard("loadSource")
        val sourceId = nextId++
        val ids = units.associate { it.id to nextId++ }
        val real =
            units.map { u ->
                u.copy(id = ids.getValue(u.id), sourceId = sourceId, parentId = u.parentId?.let(ids::getValue))
            }
        sources[sourceId] = Source(notebookId, source.copy(id = sourceId), real)
        return SourceTreeLoaded(sourceId, ids.mapKeys { it.key.toString() })
    }

    override fun sourcesOf(
        documentId: String,
        version: String,
    ): List<StoreSource> {
        guard("sourcesOf")
        return sources.values
            .filter {
                it.source.metadata["documentId"]?.single == documentId &&
                    it.source.metadata["version"]?.single == version
            }.map { it.source }
    }

    override fun unitsOf(
        sourceId: Long,
        text: Boolean,
    ): StoreSourceTree {
        guard("unitsOf")
        return StoreSourceTree(
            sourceId,
            sources.getValue(sourceId).units.map {
                StoreTreeUnit(it.id, it.kind, it.parentId, it.idx, contentText = if (text) it.contentText else "")
            },
        )
    }

    /** The concept mirror, and which pages are `ABOUT` each concept (in which mart). */
    val concepts = linkedMapOf<String, StoreConcept>()
    val about = linkedMapOf<String, MutableList<Pair<String, Long>>>()

    val notebooks = linkedMapOf<String, StoreNotebook>()

    override fun notebook(id: String): StoreNotebook? {
        guard("notebook")
        return notebooks[id]
    }

    override fun concept(qname: String): StoreConcept? {
        guard("concept")
        return concepts[qname]
    }

    override fun traverse(
        fromQname: String,
        edges: List<String>,
        hops: Int,
        notebookId: String,
    ): StoreTraversal {
        guard("traverse")
        val pageIds = about[fromQname].orEmpty().filter { it.first == notebookId }.map { it.second }
        return StoreTraversal(
            listOf(StoreGraphNode(0, "concept", qname = fromQname)) +
                pageIds.map { StoreGraphNode(it, "page", pages[it]?.title.orEmpty()) },
        )
    }

    override fun loadAnnotations(
        runId: String,
        visibility: RunVisibility,
        annotations: List<StoreAnnotation>,
        generation: String?,
    ): LoadAnnotationsResult {
        guard("loadAnnotations")
        runs[runId]?.let { return LoadAnnotationsResult(it) }
        val ids = annotations.map { a -> nextId++.also { this.annotations += a.copy(id = it, runId = runId) } }
        runs[runId] = ids
        runState[runId] = visibility.name to generation
        return LoadAnnotationsResult(ids)
    }

    /** Answers a failure for a supersede of (old, new) instead of doing it — a 5xx mid-promotion. */
    var supersedeFails: ((String?, String) -> StoreException?)? = null

    override fun supersede(
        oldRunId: String?,
        newRunId: String,
    ) {
        guard("supersede")
        supersedeFails?.invoke(oldRunId, newRunId)?.let { throw it }
        check(runState[newRunId]?.first.let { it != null && it != "SUPERSEDED" }) { "run $newRunId: run/supersede" }
        oldRunId?.let { o ->
            check(runState[o]?.first.let { it != null && it != "SUPERSEDED" }) { "run $o: run/supersede" }
            runState[o] = "SUPERSEDED" to runState[o]?.second
        }
        runState[newRunId] = "ACTIVE" to runState[newRunId]?.second
        superseded += oldRunId to newRunId
    }

    val pages = linkedMapOf<Long, StorePage>()
    val vectors = mutableListOf<StoreNodeVector>()

    override fun unit(id: Long): StoreUnitView {
        guard("unit")
        return StoreUnitView(sources.values.flatMap { it.units }.first { it.id == id })
    }

    override fun page(id: Long): StorePage {
        guard("page")
        return pages.getValue(id)
    }

    override fun loadVectors(vectors: List<StoreNodeVector>): Int {
        guard("loadVectors")
        this.vectors += vectors
        return vectors.size
    }

    /** Every source of [documentId] leaves, with its units and annotations; a second call answers zeros. */
    override fun withdraw(documentId: String): StoreWithdrawn {
        guard("withdraw:$documentId")
        val gone = sources.filterValues { it.source.metadata["documentId"]?.single == documentId }
        val units = gone.values.flatMap { s -> s.units.map { it.id } }.toSet()
        val dropped = annotations.count { it.unitId in units }
        annotations.removeAll { it.unitId in units }
        gone.keys.forEach { sources.remove(it) }
        return StoreWithdrawn(
            documentId,
            gone.keys.toList(),
            units = units.size,
            annotations = dropped,
            graphArm = "adjacency",
        )
    }

    override fun runStates(runIds: List<String>): Map<String, StoreRunState> {
        guard("runStates")
        return runIds
            .mapNotNull { id ->
                runState[id]?.let { (s, g) -> id to StoreRunState(id, s, g.orEmpty()) }
            }.toMap()
    }

    override fun listAnnotations(
        unitId: Long?,
        sourceId: Long?,
        types: List<String>,
        generation: String?,
        generationProducers: List<String>,
        producers: List<String>,
    ): List<StoreAnnotation> {
        guard("listAnnotations")
        if (unitId != null && unitId in refuseAnnotationsOf) {
            throw StoreException(400, "annotations/invalid", "GET /annotations → 400: refused for unit $unitId")
        }
        val units =
            sourceId?.let { s ->
                sources[s]
                    ?.units
                    ?.map { it.id }
                    ?.toSet()
                    .orEmpty()
            }
        return annotations.filter { a ->
            val (state, gen) = runState[a.runId] ?: ("ACTIVE" to null)
            val live = state == "ACTIVE" && (generation == null || a.producer !in generationProducers)
            (unitId == null || a.unitId == unitId) &&
                (units == null || a.unitId in units) &&
                (producers.isEmpty() || a.producer in producers) &&
                (types.isEmpty() || a.type.substringBefore('[') in types) &&
                (live || (generation != null && gen == generation))
        }
    }

    /** An annotation a worker wrote, as the predicate reads see it. */
    fun seed(
        unitId: Long,
        type: String,
        payloadJson: String,
    ): Long =
        nextId++.also {
            annotations +=
                StoreAnnotation(id = it, unitId = unitId, type = type, payloadJson = payloadJson, runId = "seed")
        }
}

/** [inner] with each transaction's [StateTx] wrapped by [wrap]: the specs' fault and latch injection. */
class InterceptedState(
    private val inner: ProcessingState,
    private val wrap: (StateTx) -> StateTx,
) : ProcessingState by inner {
    override fun <T> tx(block: StateTx.() -> T): T = inner.tx { wrap(this).block() }
}
