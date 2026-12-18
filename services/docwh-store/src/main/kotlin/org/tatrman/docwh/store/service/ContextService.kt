// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.adapters.vector.VectorPort
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.retrieval.Candidate
import org.tatrman.docwh.store.retrieval.CONCEPT_PLANE_OFF
import org.tatrman.docwh.store.retrieval.CONCEPT_SIGNAL_INVALID
import org.tatrman.docwh.store.retrieval.CONCEPT_SIGNAL_TOO_LARGE
import org.tatrman.docwh.store.retrieval.ChunkResolver
import org.tatrman.docwh.store.retrieval.ConceptSignal
import org.tatrman.docwh.store.retrieval.Citations
import org.tatrman.docwh.store.retrieval.ContextMatch
import org.tatrman.docwh.store.retrieval.ContextMatcher
import org.tatrman.docwh.store.retrieval.ContextResult
import org.tatrman.docwh.store.retrieval.Fused
import org.tatrman.docwh.store.retrieval.HybridFusion
import org.tatrman.docwh.store.retrieval.KeywordHits
import org.tatrman.docwh.store.retrieval.KeywordRecall
import org.tatrman.docwh.store.retrieval.MatchKind
import org.tatrman.docwh.store.retrieval.Mmr
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.RerankPort
import org.tatrman.docwh.store.retrieval.RetrievalProfile
import org.tatrman.docwh.store.retrieval.RetrievalRefusedException
import org.tatrman.docwh.store.retrieval.RetrievalNotice
import org.tatrman.docwh.store.retrieval.RetrievalWeights
import org.tatrman.docwh.store.retrieval.RetrievedChunk
import org.tatrman.docwh.store.retrieval.VectorRecall
import org.tatrman.docwh.store.retrieval.VectorRecallResult
import org.tatrman.docwh.store.tx.Transactor
import java.util.IdentityHashMap

/**
 * A `getContext` call (`ContextRequest`): the mart, the question, the concepts the caller resolved it
 * to ([conceptIds] — the Platform's resolver/lexicon, never this store), whether pages may answer ([includePages],
 * null = the profile's), the call's profile overrides, v1's `vectorBoost` (false = no vector recall), and the concept
 * plane computed by the caller ([conceptSignal]): given, it is the concept plane and [conceptIds] seed
 * nothing.
 */
data class ContextQuery(
    val notebookId: String,
    val query: String,
    val conceptIds: List<String> = emptyList(),
    val includePages: Boolean? = null,
    val profile: ProfileOverrides? = null,
    val vectorBoost: Boolean = true,
    val conceptSignal: ConceptSignal? = null,
)

/**
 * `getContext` — concept-aware, chunk-grain, citation-bearing retrieval. In order:
 *  1. **Profile**: the call's overrides over the mart's `retrieval_profile` over `docwh.store.retrieval.*`.
 *  2. **Seeds**: keyword hits on units (and pages), vector hits on chunks (and pages), and supplied concept signal
 *     nodes within the mart and its hop count. Concept IDs alone produce a [CONCEPT_PLANE_OFF] warning.
 *     An unreachable vector gateway degrades to graph + keyword and increments the failure meter.
 *  3. **Walk**: expand recall hits over the structural `CONTAINS`/`DERIVED_FROM` edges within the mart.
 *     Use the greater of a node's supplied concept score and 1/d for its distance from a recall hit. A supplied
 *     corroboration boosts a recall candidate in proportion to its relevance ([Candidate.corroboration]).
 *  4. **Chunks**: each candidate unit's active chunks of the profile's family, else its legacy chunks
 *     ([ChunkResolver]); text sliced by code points.
 *  5. **Fuse** at chunk grain ([HybridFusion], the profile's weights; graph-led wins ties); then `parentReturn`
 *     (one chunk per section, the section's text returned with the chunk's span), the reranker, and MMR or the top k.
 *  6. **Citations** `docwh://{notebook}/{source}/{unit}#c{start}-{end}`, `mentionIds` = the `MENTIONS` edges inside
 *     the chunk's span.
 *
 * Mart scope is mandatory; `"*"` is admin-only whole-corpus. Every store read runs in a [Transactor.read]; the query's
 * embedding, its lemmas and a reranker run outside one.
 */
class ContextService(
    private val relational: RelationalPort,
    private val notebooks: NotebookPort,
    private val graph: GraphPort,
    private val vector: VectorPort,
    private val vectorRecall: VectorRecall,
    private val keywordRecall: KeywordRecall,
    private val chunks: ChunkResolver,
    private val fusion: HybridFusion,
    private val transactor: Transactor,
    private val defaults: RetrievalProfile,
    /** The registered rerankers by family; none is registered, so a profile naming one is refused. */
    private val rerankers: Map<String, RerankPort> = emptyMap(),
    /** Where a degraded vector plane is counted (the probe server's `/metrics` in the service). */
    private val meters: MeterRegistry = SimpleMeterRegistry(),
    /** The most nodes (and corroborations) a given signal may carry (`…retrieval.concept-signal.max-nodes`). */
    private val maxSignalNodes: Int = DEFAULT_MAX_SIGNAL_NODES,
) {
    private val log = LoggerFactory.getLogger(ContextService::class.java)

    private data class Scope(
        val sourceIds: Set<Long>?,
        val pageIds: Set<Long>?,
        val profile: ProfileOverrides?,
    )

    /** Which recall planes a retrieval runs and over which vector node kinds. */
    private data class Planes(
        val keyword: Boolean,
        val vector: Boolean,
        val nodeKinds: Set<String>,
        val walk: Boolean,
        /** Only the candidates the vector plane scored: `findSimilar`. */
        val vectorOnly: Boolean = false,
    )

    private class MatchDetails(
        query: String,
        keyword: KeywordHits,
        vector: VectorRecallResult,
    ) {
        private val keywordUnits = keyword.units.mapTo(HashSet()) { it.partId }
        private val keywordPages = keyword.pages.mapTo(HashSet()) { it.pageId }
        private val vectorNodes = vector.hits.mapTo(HashSet()) { it.nodeKind to it.nodeId }
        private val matcher = if (keywordUnits.isEmpty()) null else ContextMatcher(query, keyword.queryAlignment)
        private val matchesByUnit = HashMap<Long, List<ContextMatch>>()

        fun kind(candidate: Candidate): MatchKind {
            val chunk = candidate.chunk
            return if (chunk == null) {
                val pageId = checkNotNull(candidate.pageId)
                when {
                    pageId in keywordPages -> MatchKind.KEYWORD
                    (NodeVectorRecord.PAGE to pageId) in vectorNodes -> MatchKind.VECTOR
                    else -> MatchKind.CONCEPT
                }
            } else {
                when {
                    chunk.unitId in keywordUnits -> MatchKind.KEYWORD
                    (NodeVectorRecord.CHUNK to chunk.chunkId) in vectorNodes -> MatchKind.VECTOR
                    else -> MatchKind.CONCEPT
                }
            }
        }

        fun matches(unit: UnitRecord): List<ContextMatch> =
            matchesByUnit.getOrPut(unit.id) { matcher?.matches(unit).orEmpty() }
    }

    suspend fun getContext(q: ContextQuery): ContextResult {
        q.conceptSignal?.let(::checkSignal)
        val planeOff = q.conceptSignal == null && q.conceptIds.isNotEmpty()
        val result = answer(q)
        return if (planeOff) result.copy(messages = result.messages + PLANE_OFF_NOTICE) else result
    }

    private suspend fun answer(q: ContextQuery): ContextResult {
        val scope = scopeOf(q.notebookId) ?: return EMPTY
        val profile = profileOf(q, scope)
        val kinds = if (profile.includePages) NodeVectorRecord.KINDS else setOf(NodeVectorRecord.CHUNK)
        return retrieve(
            q,
            scope,
            profile,
            Planes(keyword = true, vector = q.vectorBoost, nodeKinds = kinds, walk = true),
        )
    }

    private fun profileOf(
        q: ContextQuery,
        scope: Scope,
    ): RetrievalProfile =
        RetrievalProfile.resolve(
            defaults,
            scope.profile,
            q.profile?.validated(),
            q.includePages?.let { ProfileOverrides(includePages = it) },
        )

    /**
     * A given signal's size cap and the shape a walk yields: a finite score in [0, 1] (the
     * fusion reads the concept plane as already in [0, 1]), a distance ≥ 1, a kind that is a graph node kind (exact
     * case, F3). Refused before anything is read.
     */
    private fun checkSignal(signal: ConceptSignal) {
        if (signal.nodes.size > maxSignalNodes || signal.corroboration.size > maxSignalNodes) {
            throw RetrievalRefusedException(
                400,
                CONCEPT_SIGNAL_TOO_LARGE,
                "the concept signal carries ${signal.nodes.size} nodes and ${signal.corroboration.size} " +
                    "corroborations; at most $maxSignalNodes each",
            )
        }

        fun ok(
            kind: String,
            score: Double,
        ) = kind in GraphNodeRef.KINDS && score.isFinite() && score in 0.0..1.0
        val bad =
            signal.nodes.firstOrNull { !ok(it.kind, it.score) || it.distance < 1 }?.toString()
                ?: signal.corroboration.firstOrNull { !ok(it.kind, it.score) }?.toString()
        if (bad != null) {
            throw RetrievalRefusedException(
                400,
                CONCEPT_SIGNAL_INVALID,
                "a signal entry needs a graph node kind, a finite score in [0, 1] and a distance ≥ 1: $bad",
            )
        }
    }

    /**
     * Vector similarity only (`SimilarRequest`): the chunks and/or pages ([nodeKinds]: `chunk`, `page`;
     * empty = both) nearest the text, in the mart, ranked by cosine — no keyword recall, no walk. Of the mart's profile
     * only `k` and `chunking` apply: no `parentReturn`, MMR or reranker reorders it, and only what the
     * vector plane found is returned, never a found chunk's siblings at score 0. Each hit's `score` is its cosine
     * (`1 − distance`), not normalized to the best hit's: docproc's `link` gates it absolutely.
     * A vector-recall failure is [RetrievalRefusedException] 503 `retrieval/vector-unavailable`, never an empty answer
     *: an empty answer means "nothing similar", which a failed recall did not establish.
     */
    suspend fun findSimilar(
        notebookId: String,
        query: String,
        k: Int? = null,
        nodeKinds: Set<String> = emptySet(),
    ): ContextResult {
        val kinds = nodeKinds.ifEmpty { NodeVectorRecord.KINDS }
        require(kinds.all { it in NodeVectorRecord.KINDS }) { "nodeKinds must be chunk | page, was $nodeKinds" }
        val scope = scopeOf(notebookId) ?: return EMPTY
        val profile =
            RetrievalProfile
                .resolve(defaults, scope.profile, k?.let { ProfileOverrides(k = it).validated() })
                .copy(
                    weights = RetrievalWeights(0.0, 1.0, 0.0),
                    graphHops = 0,
                    includePages =
                        NodeVectorRecord.PAGE in kinds,
                    parentReturn = false,
                    mmr = null,
                    rerank = null,
                )
        return retrieve(
            ContextQuery(notebookId, query),
            scope,
            profile,
            Planes(keyword = false, vector = true, nodeKinds = kinds, walk = false, vectorOnly = true),
        )
    }

    private suspend fun retrieve(
        q: ContextQuery,
        scope: Scope,
        profile: RetrievalProfile,
        planes: Planes,
    ): ContextResult {
        if (scope.sourceIds?.isEmpty() == true && scope.pageIds?.isEmpty() == true) return EMPTY
        val reranker =
            profile.rerank?.let {
                rerankers[it]
                    ?: throw RetrievalRefusedException(
                        422,
                        "retrieval/rerank-unavailable",
                        "no reranker '$it' is registered",
                    )
            }
        val expand = maxOf(profile.k * EXPANSION, profile.k)
        val families = setOf(profile.chunking) + ChunkResolver.LEGACY_PRODUCERS
        val pageScope = if (profile.includePages) scope.pageIds else emptySet()
        // the two recall planes are independent: the vector plane's embed round-trip and the keyword plane's lemmas run
        // concurrently, so latency is the slower plane's
        val (keywordHits, vectorHits) =
            coroutineScope {
                val kw =
                    async {
                        if (planes.keyword) {
                            keywordRecall.recall(
                                q.query,
                                expand,
                                scope.sourceIds,
                                pageScope,
                                profile.includePages,
                                includeAlignment = true,
                            )
                        } else {
                            KeywordHits.NONE
                        }
                    }
                val vec =
                    async {
                        if (planes.vector) {
                            recallVectors(
                                q.query,
                                expand,
                                planes.nodeKinds,
                                scope.sourceIds,
                                pageScope,
                                families,
                                planes.vectorOnly,
                            )
                        } else {
                            VectorRecallResult.NONE
                        }
                    }
                kw.await() to vec.await()
            }

        val pool =
            transactor.read {
                val martUnits = scope.sourceIds?.let { relational.unitIdsOfSources(it) }
                val martPages = pageScope
                val signal =
                    q.conceptSignal
                        ?.takeIf { planes.walk }
                        ?.let { fenced(it, martUnits, martPages, profile.graphHops) }
                        ?: ConceptSignal.NONE
                val conceptGraph = HashMap<GraphNodeRef, Double>()
                val conceptReach = HashMap<GraphNodeRef, Int>()
                // a hub concept's signal: no candidate of its own, a boost to the ones recall found
                val corroboration = HashMap<GraphNodeRef, Double>()
                signal.nodes.forEach { n ->
                    val node = GraphNodeRef(n.kind, n.id)
                    conceptReach.merge(node, n.distance, ::minOf)
                    conceptGraph.merge(node, n.score, ::maxOf)
                }
                signal.corroboration.forEach { c -> corroboration.merge(GraphNodeRef(c.kind, c.id), c.score, ::maxOf) }
                val vecUnits = vectorHits.hits.mapNotNull { it.unitId }
                val vecPages = vectorHits.hits.mapNotNull { it.pageId }
                val recallSeeds =
                    (keywordHits.units.map { it.partId } + vecUnits).distinct().map {
                        GraphNodeRef(
                            GraphNodeRef.UNIT,
                            it,
                        )
                    } +
                        (keywordHits.pages.map { it.pageId } + vecPages).distinct().map {
                            GraphNodeRef(
                                GraphNodeRef.PAGE,
                                it,
                            )
                        }
                val expansion =
                    if (!planes.walk || recallSeeds.isEmpty() || profile.graphHops == 0) {
                        emptyMap()
                    } else {
                        graph.reach(recallSeeds, STRUCTURAL_EDGES, profile.graphHops, martUnits, martPages)
                    }
                // a node's graph signal: its best concept signal or 1/d for its structural distance to a recall hit
                val graphScore = HashMap<GraphNodeRef, Double>(conceptGraph)
                expansion.forEach { (n, d) -> graphScore.merge(n, 1.0 / d, ::maxOf) }
                val distance = HashMap<GraphNodeRef, Int>()
                (conceptReach.entries + expansion.entries).forEach { (n, d) -> distance.merge(n, d, ::minOf) }

                val kwByUnit = keywordHits.units.associate { it.partId to it.score }
                val kwByPage = keywordHits.pages.associate { it.pageId to it.score }
                val vecByChunk =
                    vectorHits.hits.filter { it.nodeKind == NodeVectorRecord.CHUNK }.associate {
                        it.nodeId to
                            it.score
                    }
                val vecByPage =
                    vectorHits.hits.filter { it.nodeKind == NodeVectorRecord.PAGE }.associate {
                        it.nodeId to
                            it.score
                    }

                fun nearestGraphIds(kind: String): List<Long> =
                    distance.entries
                        .asSequence()
                        .filter { it.key.kind == kind }
                        .sortedWith(compareBy({ it.value }, { it.key.id }))
                        .take(MAX_GRAPH_NODES)
                        .map { it.key.id }
                        .toList()

                val unitIds = (kwByUnit.keys + vecUnits + nearestGraphIds(GraphNodeRef.UNIT)).toSet()
                val pageIds =
                    if (profile.includePages) {
                        kwByPage.keys + vecByPage.keys + nearestGraphIds(GraphNodeRef.PAGE)
                    } else {
                        emptySet()
                    }
                val queryTokens = HybridFusion.tokens(q.query)
                val candidates =
                    chunks.resolve(unitIds, profile.chunking).flatMap { (unitId, own) ->
                        val node = GraphNodeRef(GraphNodeRef.UNIT, unitId)
                        val overlap =
                            own.associate {
                                it.chunkId to
                                    (HybridFusion.tokens(it.text) intersect queryTokens).size
                            }
                        val best = overlap.values.maxOrNull() ?: 0
                        own.map { c ->
                            Candidate(
                                chunk = c,
                                pageId = null,
                                text = c.text,
                                graph = graphScore[node] ?: 0.0,
                                conceptHit = conceptReach[node] == 1,
                                corroboration = corroboration[node] ?: 0.0,
                                vector = vecByChunk[c.chunkId] ?: 0.0,
                                keyword = kwByUnit[unitId] ?: 0.0,
                                keywordShare = (1.0 + overlap.getValue(c.chunkId)) / (1.0 + best),
                            )
                        }
                    } +
                        relational.pagesByIds(pageIds).map { p ->
                            val node = GraphNodeRef(GraphNodeRef.PAGE, p.id)
                            Candidate(
                                chunk = null,
                                pageId = p.id,
                                text = p.contentMd,
                                title = p.title,
                                graph = graphScore[node] ?: 0.0,
                                conceptHit = conceptReach[node] == 1,
                                corroboration = corroboration[node] ?: 0.0,
                                vector = vecByPage[p.id] ?: 0.0,
                                keyword = kwByPage[p.id] ?: 0.0,
                            )
                        }
                val fused =
                    fusion.fuse(
                        if (planes.vectorOnly) candidates.filter { it.vector > 0.0 } else candidates,
                        profile.weights,
                    )
                if (!fused.grounded) {
                    null
                } else {
                    // findSimilar answers each hit's own cosine: fusion's `vector / vecMax`
                    // puts a hybrid query's planes on one scale, and findSimilar has one plane, where it would make
                    // every top hit 1.0 — a caller's absolute threshold would mean nothing. Order and ties stay fusion's.
                    val scored =
                        if (planes.vectorOnly) {
                            fused.ranked.map { it.copy(score = it.candidate.vector) }
                        } else {
                            fused.ranked
                        }
                    // small to big: one chunk per section, the best
                    val ranked =
                        if (profile.parentReturn) {
                            scored.distinctBy {
                                it.candidate.unitId
                                    ?: -it.candidate.pageId!!
                            }
                        } else {
                            scored
                        }
                    ranked.take(expand)
                }
            } ?: return EMPTY

        val reranked = reranker?.rerank(q.query, pool) ?: pool
        val selected =
            profile.mmr?.let { lambda ->
                val vectors = transactor.read { chunkVectors(reranked, vectorHits) }
                val tokens = IdentityHashMap<Candidate, Set<String>>() // each candidate's words, once
                Mmr.select(
                    reranked,
                    profile.k,
                    lambda,
                ) { a, b -> similarity(a.candidate, b.candidate, vectors, tokens) }
            } ?: reranked.take(profile.k)
        val matchDetails = if (planes.vectorOnly) null else MatchDetails(q.query, keywordHits, vectorHits)
        return transactor.read {
            ContextResult(
                selected.map { cite(it, q.notebookId, profile.parentReturn, matchDetails) },
                grounded = true,
            )
        }
    }

    /**
     * A given signal inside the caller's mart and its profile's hop count: a unit outside [martUnits], a page
     * outside [martPages], and a node kind that is neither (`concept`, `entity`, …), are dropped and change nothing; the
     * pre-DX kind `part` reads as `unit`. The admin scope (null) keeps every unit or page. [graphHops] drops nodes
     * beyond the hop limit. At 0 there is no concept plane. A corroboration carries no
     * distance, so above 0 it is taken at the caller's hop count.
     */
    private fun fenced(
        signal: ConceptSignal,
        martUnits: Set<Long>?,
        martPages: Set<Long>?,
        graphHops: Int,
    ): ConceptSignal {
        if (graphHops <= 0) return ConceptSignal.NONE

        fun unitKind(kind: String) = if (kind == GraphNodeRef.PART) GraphNodeRef.UNIT else kind

        fun inMart(
            kind: String,
            id: Long,
        ) = when (kind) {
            GraphNodeRef.UNIT -> martUnits?.contains(id) ?: true
            GraphNodeRef.PAGE -> martPages?.contains(id) ?: true
            else -> false
        }
        return ConceptSignal(
            signal.nodes
                .map { it.copy(kind = unitKind(it.kind)) }
                .filter { it.distance <= graphHops && inMart(it.kind, it.id) },
            signal.corroboration
                .map { it.copy(kind = unitKind(it.kind)) }
                .filter { inMart(it.kind, it.id) },
        )
    }

    /** The chunk vectors of the pool in the query's model (MMR's similarity); none without a vector recall. */
    private fun chunkVectors(
        pool: List<Fused>,
        recall: VectorRecallResult,
    ): Map<Long, FloatArray> {
        val model = recall.modelId ?: return emptyMap()
        val ids = pool.mapNotNull { it.candidate.chunk?.chunkId }
        return vector.vectorsOf(NodeVectorRecord.CHUNK, ids, model, recall.modelVersion.orEmpty())
    }

    /** Cosine of the two chunks' vectors when both have one, else the Jaccard of their words ([tokens] caches them). */
    private fun similarity(
        a: Candidate,
        b: Candidate,
        vectors: Map<Long, FloatArray>,
        tokens: MutableMap<Candidate, Set<String>>,
    ): Double {
        val va = a.chunk?.chunkId?.let { vectors[it] }
        val vb = b.chunk?.chunkId?.let { vectors[it] }
        if (va != null && vb != null) return Mmr.cosine(va, vb)
        return Mmr.jaccard(
            tokens.getOrPut(a) { HybridFusion.tokens(a.text) },
            tokens.getOrPut(b) { HybridFusion.tokens(b.text) },
        )
    }

    /** The answer's chunk: its citation, its text (the section's with `parentReturn`), its mentions. */
    private fun cite(
        f: Fused,
        notebookId: String,
        parentReturn: Boolean,
        matchDetails: MatchDetails?,
    ): RetrievedChunk {
        val c = f.candidate
        val matchKind = matchDetails?.kind(c)
        val chunk =
            c.chunk ?: return RetrievedChunk(
                unitId = 0,
                sourceId = 0,
                pageId = c.pageId,
                text = c.text,
                score = f.score,
                lead = f.lead,
                citation = Citations.citationForPage(c.pageId!!, c.title, notebookId),
                matchKind = matchKind,
            )
        val unit = relational.getUnit(chunk.unitId)
        val sourceTitle = relational.sourceTitles(listOf(chunk.sourceId))[chunk.sourceId].orEmpty()
        val spanText =
            if (chunk.span.unitId ==
                chunk.unitId
            ) {
                unit?.contentText
            } else {
                relational.getUnit(chunk.span.unitId)?.contentText
            }
        return RetrievedChunk(
            unitId = chunk.unitId,
            sourceId = chunk.sourceId,
            text = if (parentReturn) spanText ?: chunk.text else chunk.text,
            score = f.score,
            lead = f.lead,
            citation = Citations.citationFor(chunk, sourceTitle, unit?.idx ?: 0, notebookId),
            chunkId = chunk.chunkId,
            span = chunk.span,
            mentionIds = mentionsWithin(chunk.span, chunk.unitId),
            matches =
                if (matchKind == MatchKind.KEYWORD &&
                    unit != null
                ) {
                    matchDetails?.matches(unit).orEmpty()
                } else {
                    emptyList()
                },
            matchKind = matchKind,
        )
    }

    /** The annotation ids of the `MENTIONS` edges from [unitId] whose span lies inside [span] (same unit, contained). */
    private fun mentionsWithin(
        span: SpanRecord,
        unitId: Long,
    ): List<Long> =
        graph
            .neighbors(GraphNodeRef(GraphNodeRef.UNIT, unitId), MENTIONS)
            .mapNotNull { e ->
                val p = e.properties
                val spanUnit = (p["span_unit_id"] as? Number)?.toLong() ?: return@mapNotNull null
                val start = (p["span_start"] as? Number)?.toLong() ?: return@mapNotNull null
                val end = (p["span_end"] as? Number)?.toLong() ?: return@mapNotNull null
                val id = (p["annotation_id"] as? Number)?.toLong() ?: return@mapNotNull null
                id.takeIf { spanUnit == span.unitId && start >= span.start && end <= span.end }
            }.distinct()
            .sorted()

    /**
     * The vector plane. A failure degrades a hybrid retrieval to graph + keyword; with [vectorOnly] (`findSimilar`) the
     * vector plane is the only one, so an empty answer would read as "nothing similar" when nothing was looked at:
     * it is refused instead, 503 `retrieval/vector-unavailable`.
     */
    private suspend fun recallVectors(
        query: String,
        k: Int,
        nodeKinds: Set<String>,
        sourceIds: Set<Long>?,
        pageIds: Set<Long>?,
        families: Set<String>,
        vectorOnly: Boolean,
    ): VectorRecallResult =
        try {
            vectorRecall.recall(query, k, nodeKinds, sourceIds, pageIds, families)
        } catch (e: CancellationException) {
            // the keyword plane failed and took this one down with it, or the caller left: not a vector failure, and
            // the cancellation must reach the scope
            throw e
        } catch (e: Exception) {
            val reason = e::class.simpleName ?: "unknown"
            // not DEBUG: a retrieval without its vector plane still answers, so nothing else shows it degraded
            log.warn(
                "vector recall failed, {}: {}: {}",
                if (vectorOnly) "refusing findSimilar (503)" else "degrading to graph + keyword",
                reason,
                e.message,
            )
            meters.counter(VECTOR_FAILURES, "reason", reason).increment()
            if (vectorOnly) {
                // the class only: the cause's message may carry the embedding gateway's body
                throw RetrievalRefusedException(503, VECTOR_UNAVAILABLE, "vector recall failed ($reason)")
            }
            VectorRecallResult.NONE
        }

    /** The mart's sources, pages and stored profile; null for an unknown mart; no filter and no profile for `*`. */
    private fun scopeOf(notebookId: String): Scope? {
        if (notebookId == ADMIN_SCOPE) return Scope(null, null, null)
        return transactor.read {
            notebooks.get(notebookId)?.let {
                Scope(
                    notebooks.memberSourceIds(notebookId),
                    notebooks.memberPageIds(notebookId),
                    ProfileOverrides.parse(it.retrievalProfile),
                )
            }
        }
    }

    companion object {
        const val ADMIN_SCOPE = "*"
        const val EXPANSION = 3 // recall over-fetch, and the rerank/MMR pool, before trimming to k

        /** Graph-only units and pages a walk may add (nearest first) — a hub concept reaches many. */
        const val MAX_GRAPH_NODES = 200

        /**
         * The default concept floor published in the mart reading: between `cn.Item` in `hartland-mini`'s public mart (0.60, a hub) and a concept two of
         * five nodes name (0.70, the concept-led spec). A dial, not a law: kinds stay hubs until the lexicon names
         * instances (DH P6).
         */
        const val DEFAULT_CONCEPT_FLOOR = 0.65

        /** The default cap of a given concept signal's nodes (and of its corroborations). */
        const val DEFAULT_MAX_SIGNAL_NODES = 2000

        /**
         * Retrievals whose vector plane failed, tagged `reason`: a `getContext` degraded to graph + keyword, a
         * `findSimilar` refused with [VECTOR_UNAVAILABLE].
         */
        const val VECTOR_FAILURES = "docwh.store.retrieval.vector.failures"

        /** `findSimilar`'s refusal (503) when its only plane, the vector one, failed. */
        const val VECTOR_UNAVAILABLE = "retrieval/vector-unavailable"

        private val EMPTY = ContextResult(emptyList(), grounded = false)
        private val PLANE_OFF_NOTICE =
            RetrievalNotice(
                CONCEPT_PLANE_OFF,
                "No concept signal was supplied; recall and the structural expansion answered.",
            )
        private val MENTIONS = setOf(GraphEdgeKind.MENTIONS)
        val STRUCTURAL_EDGES = setOf(GraphEdgeKind.CONTAINS, GraphEdgeKind.DERIVED_FROM)
    }
}
