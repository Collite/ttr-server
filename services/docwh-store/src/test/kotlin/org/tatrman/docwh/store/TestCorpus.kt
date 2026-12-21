// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.retrieval.ChunkResolver
import org.tatrman.docwh.store.retrieval.FusionConfig
import org.tatrman.docwh.store.retrieval.HybridFusion
import org.tatrman.docwh.store.retrieval.KeywordRecall
import org.tatrman.docwh.store.retrieval.QueryLemmatizer
import org.tatrman.docwh.store.retrieval.RerankPort
import org.tatrman.docwh.store.retrieval.RetrievalProfile
import org.tatrman.docwh.store.retrieval.RetrievalWeights
import org.tatrman.docwh.store.retrieval.VectorRecall
import org.tatrman.docwh.store.service.ContextService
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.InMemoryAnnotationAdapter
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.concept.InMemoryConceptAdapter
import org.tatrman.docwh.store.adapters.fulltext.InMemoryFullTextAdapter
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.InMemoryGraphAdapter
import org.tatrman.docwh.store.adapters.notebook.InMemoryNotebookAdapter
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.InMemoryRelationalAdapter
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.InMemoryVectorAdapter
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.concepts.ConceptMirror
import org.tatrman.docwh.store.concepts.ConceptSource
import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.AnnotationTier
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.ConceptStatus
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.BrowseService
import org.tatrman.docwh.store.service.PageLoadService
import org.tatrman.docwh.store.service.WithdrawService
import org.tatrman.docwh.store.service.CorpusReadService
import org.tatrman.docwh.store.service.IngestionService
import org.tatrman.docwh.store.service.NodeVectorInput
import org.tatrman.docwh.store.service.VectorLoadService
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.docwh.store.tx.SnapshotTransactor
import org.tatrman.dx.protocol.EngineTypes
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.corpus.PartRecord
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.model.MetadataValue

/**
 * The memory profile wired for the service specs — what `CorpusStores.memory` builds, minus the embeddings egress:
 * one id counter for units and annotations, the engine registry upserted, every store in the snapshot transactor.
 */
class TestCorpus {
    val notebooks = InMemoryNotebookAdapter()
    val relational = InMemoryRelationalAdapter(notebooks = notebooks)
    val annotations = InMemoryAnnotationAdapter(relational, relational.ids).also { it.upsertTypes(engineTypeRecords()) }
    val fullText = InMemoryFullTextAdapter()
    val graph = InMemoryGraphAdapter()
    val vector = InMemoryVectorAdapter(annotations)
    val concepts = InMemoryConceptAdapter()
    val tx = SnapshotTransactor(relational, annotations, fullText, notebooks, graph, concepts, vector)
    val ingestion = IngestionService(relational, fullText, notebooks, graph, annotations, tx)
    val annotationLoad = AnnotationLoadService(relational, annotations, tx, graph, concepts)
    val reads = CorpusReadService(relational, annotations, notebooks, tx)
    val pageLoad = PageLoadService(relational, graph, notebooks, tx, concepts, fullText)
    val browse = BrowseService(relational, notebooks, graph, concepts, tx)
    val withdraw = WithdrawService(relational, annotations, vector, notebooks, graph, fullText, tx)

    /**
     * `getContext` over these stores with [embeddings] (the query's and the corpus's space), the profile [defaults],
     * [minScore], the query [lemmatizer] and the registered [rerankers]; a degraded vector plane counted on [meters].
     */
    fun contextOf(
        embeddings: EmbeddingsPort,
        defaults: RetrievalProfile = TEST_PROFILE,
        minScore: Double = 0.0,
        lemmatizer: QueryLemmatizer? = null,
        rerankers: Map<String, RerankPort> = emptyMap(),
        meters: MeterRegistry = SimpleMeterRegistry(),
        maxSignalNodes: Int = ContextService.DEFAULT_MAX_SIGNAL_NODES,
    ) = ContextService(
        relational = relational,
        notebooks = notebooks,
        graph = graph,
        vector = vector,
        vectorRecall = VectorRecall(vector, embeddings, tx),
        keywordRecall = KeywordRecall(fullText, tx, lemmatizer),
        chunks = ChunkResolver(annotations, relational),
        fusion = HybridFusion(FusionConfig(minScore = minScore)),
        transactor = tx,
        defaults = defaults,
        rerankers = rerankers,
        meters = meters,
        maxSignalNodes = maxSignalNodes,
    )

    /**
     * The vectors docwh-pipeline's `embed-chunks` family writes, since the store embeds no chunks: the
     * embed run [runId] recorded first as [visibility] (an empty load, as the embed family's contract asks), then
     * a vector per `Chunk` of [producer] — [chunkRun]'s, or the ACTIVE ones where it is null — through `POST
     * /load/vectors`' [VectorLoadService] under [runId]. Retrieval reads them while [runId] is ACTIVE, so a CANDIDATE
     * embed run is promoted with its chunk run. Each text is the chunk's as retrieval reads it
     * ([ChunkResolver.textOf]) with no `{context.prefix}`: the fakes here embed the text they are given. The vectors
     * written.
     */
    suspend fun embedChunks(
        embeddings: EmbeddingsPort,
        runId: String,
        producer: String = "chunk-recursive",
        visibility: RunVisibility = RunVisibility.ACTIVE,
        chunkRun: String? = null,
    ): Int {
        annotationLoad.load(runId, visibility, emptyList())
        val filter =
            AnnotationFilter(
                allowedSourceIds = null,
                types = listOf(TypeSelector(ChunkResolver.CHUNK)),
                producers = listOf(producer),
                runId = chunkRun,
                activeOnly = chunkRun == null,
            )
        return writeVectors(embeddings, chunksOf(filter)) { runId }
    }

    /**
     * The chunk vectors a pre-0.11.11 store wrote (`/admin/embedSource`, now retired): one per ACTIVE
     * `Chunk` whatever its producer (v1 `legacy-load` and V5 `migration` included), under the chunk's own run. A
     * warehouse keeps them and retrieval reads them; no 0.11.11 writer adds more. The vectors written.
     */
    suspend fun seedPreM3Vectors(embeddings: EmbeddingsPort): Int =
        writeVectors(
            embeddings,
            chunksOf(AnnotationFilter(allowedSourceIds = null, types = listOf(TypeSelector(ChunkResolver.CHUNK)))),
        ) { it.runId }

    private fun chunksOf(filter: AnnotationFilter): List<AnnotationRecord> =
        tx.inTransaction {
            val chunks = mutableListOf<AnnotationRecord>()
            var after: Long? = null
            do {
                val page = annotations.list(filter, after, 500)
                chunks += page.annotations
                after = page.nextAfterId
            } while (after != null)
            chunks
        }

    private suspend fun writeVectors(
        embeddings: EmbeddingsPort,
        chunks: List<AnnotationRecord>,
        runOf: (AnnotationRecord) -> String,
    ): Int {
        if (chunks.isEmpty()) return 0
        val text =
            tx
                .inTransaction { relational.unitsByIds(chunks.flatMap { c -> c.spans.map { it.unitId } }.toSet()) }
                .associate { it.id to it.contentText }
        val result = embeddings.embed(chunks.map { c -> ChunkResolver.textOf(c) { text[it].orEmpty() } })
        return VectorLoadService(relational, annotations, vector, tx, result.dimensions).load(
            chunks.mapIndexed { i, c ->
                NodeVectorInput(
                    NodeVectorRecord.CHUNK,
                    c.id,
                    result.vectors[i],
                    result.modelId,
                    result.modelVersion,
                    runOf(c),
                )
            },
        )
    }

    /** The concept mirror over [source], on these stores. */
    fun mirrorOf(source: ConceptSource) = ConceptMirror(source, concepts, graph, annotations, relational, tx)

    fun notebook(id: String = "nb1"): String =
        notebooks.create(NewNotebook(id = id, displayName = "Mart", ownerUserId = "u")).id

    /**
     * A pre-0.11.11 v1 load, as a store that took it holds it (the store has no v1 path any
     * more): a DOCUMENT root (empty text, [title] in its metadata), a SECTION per part with [metadata], and one
     * `legacy-load` Chunk spanning each non-empty section under the ACTIVE run `legacy-src-<source id>` — the shape the
     * V5 backfill gives the v1 corpus too. Written through the v2 tree load and the annotation plane.
     */
    fun seedV1(
        notebookId: String,
        parts: List<String>,
        title: String = "",
        mimeType: String = "text/plain",
        metadata: Map<String, MetadataValue> = emptyMap(),
    ): V1Seed {
        val tree =
            listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "", mapOf("title" to MetadataSingle(title)))) +
                parts.mapIndexed { i, text -> NewUnit(-(i + 2L), -1, i, UnitKind.SECTION, text, metadata) }
        val loaded =
            ingestion.loadTree(notebookId, NewSource(mimeType = mimeType, title = title, metadata = metadata), tree)
        val sections = loaded.units.filter { it.kind == UnitKind.SECTION }
        tx.inTransaction {
            annotations.load(
                "legacy-src-${loaded.source.id}",
                RunState.ACTIVE,
                sections.filter { it.codePointLength > 0 }.map { u ->
                    NewAnnotation(
                        unitId = u.id,
                        spans = listOf(SpanRecord(u.id, 0, u.codePointLength)),
                        type = "Chunk",
                        payloadJson = """{"ordinal":0,"strategy":"v1-paragraph"}""",
                        producer = "legacy-load",
                    )
                },
            )
        }
        return V1Seed(loaded.source, sections.map { it.toPart() })
    }

    /** Mirror concepts as a refresh would (row + graph node), without a source. */
    fun mirror(vararg qnames: String) {
        val records =
            qnames.map {
                ConceptRecord(it, "kind", mapOf("en" to it.removePrefix("cn.")), ConceptStatus.PROMOTED, "snap-test")
            }
        concepts.upsert(records)
        records.forEach {
            graph.upsertConcept(
                GraphConcept(it.qname, it.kind, it.labels, it.status.name, it.snapshotId),
            )
        }
    }
}

/** [TestCorpus.seedV1]'s answer: the source and its sections seen as v1 parts (the ids a v1 load returned). */
data class V1Seed(
    val source: SourceRecord,
    val parts: List<PartRecord>,
)

/** The engine registry as the store keeps it (what `AnnotationLoadService.upsertEngineTypes` writes). */
fun engineTypeRecords(): List<AnnotationTypeRecord> =
    EngineTypes.load().map {
        AnnotationTypeRecord(
            it.key,
            AnnotationTier.STRUCTURAL,
            it.schemaJson,
            it.unitLevel,
            it.feedsRecords,
            it.version,
        )
    }

/** SECTION units with no DOCUMENT root — the shape a v1 part list had — for specs that pin ids across planes. */
fun RelationalPort.insertSections(
    sourceId: Long,
    vararg texts: String,
): List<UnitRecord> {
    val sections = texts.mapIndexed { i, text -> NewUnit(-(i + 1L), null, i, UnitKind.SECTION, text) }
    return insertUnits(sourceId, sections)
}

/** The retrieval defaults the specs start from: application.conf's, chunk family `chunk-recursive`. */
val TEST_PROFILE =
    RetrievalProfile(
        chunking = "chunk-recursive",
        k = 8,
        graphHops = 2,
        weights = RetrievalWeights(1.0, 1.0, 1.0),
        parentReturn = false,
        mmr = null,
        rerank = null,
        includePages = true,
    )
