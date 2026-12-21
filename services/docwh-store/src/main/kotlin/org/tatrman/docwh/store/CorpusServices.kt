// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.docwh.store.clients.GrpcNlpClient
import org.tatrman.docwh.store.clients.NlpClient
import org.tatrman.docwh.store.clients.NlpQueryLemmatizer
import org.tatrman.docwh.store.retrieval.ChunkResolver
import org.tatrman.docwh.store.retrieval.RetrievalProfile
import org.tatrman.docwh.store.retrieval.RetrievalWeights
import org.tatrman.docwh.store.service.LemmaService
import org.tatrman.docwh.store.service.VectorLoadService
import com.typesafe.config.Config
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.concepts.ConceptMirror
import org.tatrman.docwh.store.concepts.ConceptSource
import org.tatrman.docwh.store.concepts.LexiconArchiveConceptSource
import org.tatrman.docwh.store.concepts.MetadataConceptSource
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.embeddings.QueryEmbeddingCache
import org.tatrman.docwh.store.http.CallerIdentity
import org.tatrman.docwh.store.retrieval.FusionConfig
import org.tatrman.docwh.store.retrieval.HybridFusion
import org.tatrman.docwh.store.retrieval.KeywordRecall
import org.tatrman.docwh.store.retrieval.VectorRecall
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.BrowseService
import org.tatrman.docwh.store.service.GraphMigrationService
import org.tatrman.docwh.store.service.ContextService
import org.tatrman.docwh.store.service.CorpusReadService
import org.tatrman.docwh.store.service.DocumentQueryService
import org.tatrman.docwh.store.service.IngestionService
import org.tatrman.docwh.store.service.NotebookService
import org.tatrman.docwh.store.service.PageEmbeddingService
import org.tatrman.docwh.store.service.PageLoadService
import org.tatrman.docwh.store.service.WithdrawService
import org.tatrman.docwh.store.bench.GraphArm
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toKotlinDuration

/**
 * The services over the wired [CorpusStores] — what `main` serves and what the postgres-profile component spec drives,
 * so both run one wiring. [of] upserts the engine registry on the way: payloads validate against it from the
 * first load.
 */
class CorpusServices(
    val ingestion: IngestionService,
    val notebooks: NotebookService,
    val queries: DocumentQueryService,
    val context: ContextService,
    val pageEmbedding: PageEmbeddingService,
    val pageLoad: PageLoadService,
    val annotationLoad: AnnotationLoadService,
    val reads: CorpusReadService,
    val identity: CallerIdentity,
    val browse: BrowseService,
    /** Null where no concept source is configured (`docwh.store.concepts.source`). */
    val conceptMirror: ConceptMirror?,
    /** Null in the memory profile, which has one graph arm. */
    val graphMigration: GraphMigrationService?,
    val snapshotPoll: Duration,
    val lemmas: LemmaService,
    val vectorLoad: VectorLoadService,
    /** A registered document leaves the warehouse (`POST /load/withdraw`). */
    val withdraw: WithdrawService,
    /** The graph arm wired, named in a withdrawal's answer. */
    val graphArm: GraphArm,
) {
    companion object {
        /**
         * `docwh.store.concepts.source = archive | metadata | none`; unset = `archive` where `archive-path` is set,
         * else no mirror.
         */
        internal fun conceptSourceOf(config: Config): ConceptSource? {
            fun str(path: String) = if (config.hasPath(path)) config.getString(path).trim() else ""
            val archivePath = str("docwh.store.concepts.archive-path")
            val source = str("docwh.store.concepts.source").ifEmpty { if (archivePath.isEmpty()) "none" else "archive" }
            return when (source) {
                "archive" -> {
                    require(archivePath.isNotEmpty()) { "docwh.store.concepts.source = archive needs archive-path" }
                    LexiconArchiveConceptSource(Path.of(archivePath))
                }
                "metadata" -> {
                    val url = str("docwh.store.metadata.url")
                    require(
                        url.isNotEmpty(),
                    ) { "docwh.store.concepts.source = metadata needs docwh.store.metadata.url" }
                    MetadataConceptSource(HttpClient(CIO), url)
                }
                "none" -> null
                else -> throw IllegalArgumentException("docwh.store.concepts.source must be archive | metadata | none")
            }
        }

        /** `docwh.store.retrieval.*` — the profile every mart and call starts from. */
        internal fun retrievalDefaultsOf(config: Config): RetrievalProfile {
            val r = config.getConfig("docwh.store.retrieval")

            fun str(key: String) = if (r.hasPath(key)) r.getString(key).trim() else ""
            return RetrievalProfile(
                chunking = str("chunking").ifEmpty { "chunk-recursive" },
                k = r.getInt("k"),
                graphHops = r.getInt("graph-hops"),
                weights =
                    RetrievalWeights(
                        r.getDouble("graph-weight"),
                        if (r.hasPath("vector-weight")) r.getDouble("vector-weight") else 1.0,
                        if (r.hasPath("keyword-weight")) r.getDouble("keyword-weight") else 1.0,
                    ),
                parentReturn = r.hasPath("parent-return") && r.getBoolean("parent-return"),
                mmr = str("mmr").ifEmpty { RetrievalProfile.OFF }.let { RetrievalProfile.lambdaOf(JsonPrimitive(it)) },
                rerank = str("rerank").takeIf { it.isNotEmpty() && it != RetrievalProfile.OFF },
                includePages = !r.hasPath("include-pages") || r.getBoolean("include-pages"),
            )
        }

        /** `docwh.store.retrieval.concept-floor`, in [0, 1]; unset = [ContextService.DEFAULT_CONCEPT_FLOOR]. */
        internal fun conceptFloorOf(config: Config): Double {
            val key = "docwh.store.retrieval.concept-floor"
            val floor = if (config.hasPath(key)) config.getDouble(key) else ContextService.DEFAULT_CONCEPT_FLOOR
            require(floor in 0.0..1.0) { "$key must be in [0, 1], was $floor" }
            return floor
        }

        /** `ignore` is the sole concept-ids mode. */
        internal fun checkConceptIdsMode(config: Config) {
            val key = "docwh.store.retrieval.concept-ids"
            require(!config.hasPath(key) || config.getString(key).trim() == "ignore") {
                "$key must be 'ignore'; the in-store concept walk has been retired"
            }
        }

        /** `docwh.store.retrieval.concept-signal.max-nodes`, ≥ 1; unset = [ContextService.DEFAULT_MAX_SIGNAL_NODES]. */
        internal fun maxSignalNodesOf(config: Config): Int {
            val key = "docwh.store.retrieval.concept-signal.max-nodes"
            val max = if (config.hasPath(key)) config.getInt(key) else ContextService.DEFAULT_MAX_SIGNAL_NODES
            require(max >= 1) { "$key must be ≥ 1, was $max" }
            return max
        }

        /**
         * The query side's embeddings: [embeddings] behind `docwh.store.retrieval.query-embedding-cache` (size, ttl);
         * unset = 1024 questions for 10 minutes.
         */
        internal fun queryEmbeddingsOf(
            config: Config,
            embeddings: EmbeddingsPort,
            meters: MeterRegistry,
        ): EmbeddingsPort {
            val key = "docwh.store.retrieval.query-embedding-cache"
            val size = if (config.hasPath("$key.size")) config.getInt("$key.size") else 1024
            val ttl =
                if (config.hasPath("$key.ttl")) config.getDuration("$key.ttl").toKotlinDuration() else 10.minutes
            require(size >= 0) { "$key.size must be ≥ 0, was $size" }
            return QueryEmbeddingCache(embeddings, size, ttl, meters)
        }

        /** nlp's gRPC client at `docwh.store.nlp.grpc` (host:port); null where it is empty. */
        internal fun nlpOf(config: Config): NlpClient? {
            val target =
                if (config.hasPath(
                        "docwh.store.nlp.grpc",
                    )
                ) {
                    config.getString("docwh.store.nlp.grpc").trim()
                } else {
                    ""
                }
            return target.takeIf { it.isNotEmpty() }?.let { GrpcNlpClient.of(it) }
        }

        fun of(
            stores: CorpusStores,
            config: Config,
            meters: MeterRegistry = SimpleMeterRegistry(),
        ): CorpusServices {
            val tx = stores.transactor
            val annotationLoad =
                AnnotationLoadService(
                    stores.relational,
                    stores.annotations,
                    tx,
                    stores.graph,
                    stores.concepts,
                ).also { it.upsertEngineTypes() }
            val nlp = nlpOf(config)
            // one lemmatizer for the two searches that take Czech questions: getContext's keyword plane and /query
            val queryLemmatizer =
                nlp?.let {
                    NlpQueryLemmatizer(it, config.getDuration("docwh.store.nlp.query-deadline").toKotlinDuration())
                }
            val ingestion =
                IngestionService(
                    stores.relational,
                    stores.fullText,
                    stores.notebooks,
                    stores.graph,
                    stores.annotations,
                    tx,
                )
            checkConceptIdsMode(config)
            return CorpusServices(
                ingestion = ingestion,
                notebooks =
                    NotebookService(
                        stores.notebooks,
                        tx,
                        relational = stores.relational,
                        retrievalDefaults = retrievalDefaultsOf(config),
                        conceptFloor = conceptFloorOf(config),
                    ),
                queries =
                    DocumentQueryService(
                        stores.relational,
                        stores.fullText,
                        stores.notebooks,
                        tx,
                        queryLemmatizer,
                        meters,
                    ),
                context =
                    ContextService(
                        relational = stores.relational,
                        notebooks = stores.notebooks,
                        graph = stores.graph,
                        vector = stores.vector,
                        vectorRecall =
                            VectorRecall(
                                stores.vector,
                                queryEmbeddingsOf(config, stores.embeddings, meters),
                                tx,
                            ),
                        keywordRecall =
                            KeywordRecall(stores.fullText, tx, queryLemmatizer, meters),
                        chunks = ChunkResolver(stores.annotations, stores.relational),
                        fusion =
                            HybridFusion(
                                FusionConfig(minScore = config.getDouble("docwh.store.retrieval.min-score")),
                            ),
                        transactor = tx,
                        defaults = retrievalDefaultsOf(config),
                        meters = meters,
                        maxSignalNodes = maxSignalNodesOf(config),
                    ),
                pageEmbedding =
                    PageEmbeddingService(
                        stores.relational,
                        stores.annotations,
                        stores.vector,
                        stores.embeddings,
                        tx,
                    ),
                pageLoad =
                    PageLoadService(
                        stores.relational,
                        stores.graph,
                        stores.notebooks,
                        tx,
                        stores.concepts,
                        stores.fullText,
                    ),
                annotationLoad = annotationLoad,
                reads = CorpusReadService(stores.relational, stores.annotations, stores.notebooks, tx),
                browse = BrowseService(stores.relational, stores.notebooks, stores.graph, stores.concepts, tx),
                conceptMirror =
                    conceptSourceOf(config)?.let {
                        ConceptMirror(it, stores.concepts, stores.graph, stores.annotations, stores.relational, tx)
                    },
                graphMigration =
                    if (stores.profile == "postgres") {
                        val session = AgeSession()
                        GraphMigrationService(
                            ExposedGraphAdapter(),
                            AgeGraphAdapter(session),
                            session,
                            stores.concepts,
                            tx,
                            live = stores.graphArm,
                            loadAge =
                                config.hasPath("docwh.store.storage.age.load-library") &&
                                    config.getBoolean("docwh.store.storage.age.load-library"),
                        )
                    } else {
                        null
                    },
                snapshotPoll = config.getDuration("docwh.store.metadata.snapshot-poll").toKotlinDuration(),
                lemmas =
                    LemmaService(
                        stores.relational,
                        stores.notebooks,
                        ingestion,
                        tx,
                        nlp,
                        config.getDuration("docwh.store.nlp.backfill-deadline").toKotlinDuration(),
                    ),
                vectorLoad =
                    VectorLoadService(
                        stores.relational,
                        stores.annotations,
                        stores.vector,
                        tx,
                        stores.embedConfig.dimensions,
                    ),
                withdraw =
                    WithdrawService(
                        stores.relational,
                        stores.annotations,
                        stores.vector,
                        stores.notebooks,
                        stores.graph,
                        stores.fullText,
                        tx,
                    ),
                graphArm = stores.graphArm,
                identity = CallerIdentity.fromConfig(config),
            )
        }
    }
}
