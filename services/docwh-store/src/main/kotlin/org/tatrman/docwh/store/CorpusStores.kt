// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import com.typesafe.config.Config
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.adapters.concept.InMemoryConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedConceptAdapter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.InMemoryAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedNotebookAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.exposed.PgVectorAdapter
import org.tatrman.docwh.store.adapters.exposed.PostgresFullTextAdapter
import org.tatrman.docwh.store.adapters.fulltext.FullTextPort
import org.tatrman.docwh.store.adapters.fulltext.InMemoryFullTextAdapter
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.graph.InMemoryGraphAdapter
import org.tatrman.docwh.store.adapters.notebook.InMemoryNotebookAdapter
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.InMemoryRelationalAdapter
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.InMemoryVectorAdapter
import org.tatrman.docwh.store.adapters.vector.VectorPort
import org.tatrman.docwh.store.bench.GraphArm
import org.tatrman.docwh.store.bench.RetrievalBenchmark
import org.tatrman.docwh.store.embeddings.EmbedConfig
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.embeddings.LlmGatewayEmbeddingsClient
import org.tatrman.docwh.store.tx.SnapshotTransactor
import org.tatrman.docwh.store.tx.Transactor

/**
 * The wired corpus planes + the transaction boundary + the embedding egress.
 * Selected by `docwh.store.storage.profile` (polyglot behind
 * the Ports):
 * - `memory` (the default): in-memory adapters + a snapshot transactor.
 *  - `postgres` (deploy): Hikari pool + Flyway migrate + the Exposed/PG adapters.
 *
 * Inside `postgres`, `docwh.store.storage.graph = age | adjacency` picks the graph
 * plane (the rollback switch): `adjacency` (default
 * until the AGE arm is certified) is `graph_nodes`/`graph_edges`; `age` is
 * openCypher on `docwh_graph` (needs the AGE extension + graph, Flyway V6_1, and
 * `USAGE` on `ag_catalog` — checked at startup). The pool sets AGE's search path per
 * connection; `docwh.store.storage.age.load-library = true` adds `LOAD 'age'` where
 * the server does not preload AGE (`shared_preload_libraries`; default false).
 *
 * The vector plane + the LLM-gateway embeddings client join here;
 * the embedding model is a conformed corpus dimension ([EmbedConfig]).
 */
class CorpusStores(
    val relational: RelationalPort,
    val annotations: AnnotationPort,
    val fullText: FullTextPort,
    val notebooks: NotebookPort,
    val graph: GraphPort,
    val vector: VectorPort,
    val embeddings: EmbeddingsPort,
    val embedConfig: EmbedConfig,
    val transactor: Transactor,
    val profile: String,
    val concepts: ConceptPort,
) {
    /** The graph plane actually wired (what a [RetrievalBenchmark] report names). */
    val graphArm: GraphArm
        get() =
            when (graph) {
                is AgeGraphAdapter -> GraphArm.AGE
                is ExposedGraphAdapter -> GraphArm.ADJACENCY
                else -> GraphArm.MEMORY
            }

    companion object {
        fun fromConfig(config: Config): CorpusStores {
            val profile =
                if (config.hasPath(
                        "docwh.store.storage.profile",
                    )
                ) {
                    config.getString("docwh.store.storage.profile")
                } else {
                    "memory"
                }
            return if (profile == "postgres") postgres(config) else memory(config)
        }

        private fun embedConfigOf(config: Config): EmbedConfig =
            if (config.hasPath("docwh.store.embed.model-id")) {
                EmbedConfig(
                    modelId = config.getString("docwh.store.embed.model-id"),
                    modelVersion = config.getString("docwh.store.embed.model-version"),
                    dimensions = config.getInt("docwh.store.embed.dimensions"),
                )
            } else {
                EmbedConfig("embedding", "1", 1536) // the gateway's embeddings tier; 1536 until the local bge-m3 is up
            }

        private fun embeddingsOf(
            config: Config,
            embedConfig: EmbedConfig,
        ): EmbeddingsPort {
            val base =
                if (config.hasPath("docwh.store.llmgateway.base-url")) {
                    config.getString("docwh.store.llmgateway.base-url")
                } else {
                    "http://${configOr(config, "docwh.store.llmgateway.host", "llm-gateway")}:" +
                        (
                            if (config.hasPath(
                                    "docwh.store.llmgateway.port",
                                )
                            ) {
                                config.getInt("docwh.store.llmgateway.port")
                            } else {
                                8080
                            }
                        )
                }
            // Lenient: the OpenAI-shaped LLM-gateway reply carries extra keys
            // (`object`, `usage`, …) the client does not model.
            val http =
                HttpClient(CIO) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
            val apiKey = configOr(config, "docwh.store.llmgateway.api-key", "")
            return LlmGatewayEmbeddingsClient(http, base, embedConfig, apiKey)
        }

        private fun configOr(
            config: Config,
            path: String,
            default: String,
        ): String = if (config.hasPath(path)) config.getString(path) else default

        fun memory(config: Config): CorpusStores {
            // the mart listings read membership from the notebooks plane
            val notebooks = InMemoryNotebookAdapter()
            val relational = InMemoryRelationalAdapter(notebooks = notebooks)
            // one id counter for units and annotations, as the shared corpus_node_id sequence
            val annotations = InMemoryAnnotationAdapter(relational, relational.ids)
            val fullText = InMemoryFullTextAdapter()
            val graph = InMemoryGraphAdapter()
            val concepts = InMemoryConceptAdapter()
            val vector = InMemoryVectorAdapter(annotations)
            val embedConfig = embedConfigOf(config)
            return CorpusStores(
                relational = relational,
                annotations = annotations,
                fullText = fullText,
                notebooks = notebooks,
                graph = graph,
                vector = vector,
                embeddings = embeddingsOf(config, embedConfig),
                embedConfig = embedConfig,
                transactor = SnapshotTransactor(relational, annotations, fullText, notebooks, graph, concepts, vector),
                profile = "memory",
                concepts = concepts,
            )
        }

        /** The postgres-profile graph plane: `docwh.store.storage.graph = age | adjacency` (default adjacency). */
        internal fun graphOf(config: Config): GraphPort =
            when (graphArmOf(config)) {
                "age" -> AgeGraphAdapter(AgeSession())
                else -> ExposedGraphAdapter()
            }

        private fun graphArmOf(config: Config): String =
            configOr(config, "docwh.store.storage.graph", "adjacency").also { arm ->
                require(arm == "age" || arm == "adjacency") {
                    "docwh.store.storage.graph must be age | adjacency, was '$arm'"
                }
            }

        /**
         * What the pool runs on every new connection for the configured graph arm: AGE's
         * preamble for `age` (`load-library` defaults to false — docwh-pg preloads AGE and
         * its role may not `LOAD` it), nothing for `adjacency`.
         */
        internal fun connectionInitSqlOf(config: Config): String? =
            if (graphArmOf(config) == "age") {
                val load =
                    config.hasPath("docwh.store.storage.age.load-library") &&
                        config.getBoolean("docwh.store.storage.age.load-library")
                AgeSession.connectionInitSql(load)
            } else {
                null
            }

        /**
         * The postgres-profile pool, shared by Flyway and every plane. [connectionInitSql]
         * runs once per physical connection at connect, outside any transaction, so a
         * rolled-back caller cannot undo it — the AGE arm's search path.
         */
        fun pool(
            jdbcUrl: String,
            user: String,
            password: String,
            maximumPoolSize: Int,
            connectionInitSql: String?,
        ): HikariDataSource =
            HikariDataSource(
                HikariConfig().apply {
                    this.jdbcUrl = jdbcUrl
                    username = user
                    this.password = password
                    this.maximumPoolSize = maximumPoolSize
                    this.connectionInitSql = connectionInitSql
                },
            )

        private fun postgres(config: Config): CorpusStores {
            val ds =
                pool(
                    jdbcUrl = config.getString("docwh.store.db.url"),
                    user = config.getString("docwh.store.db.user"),
                    password = configOr(config, "docwh.store.db.password", ""),
                    maximumPoolSize = 8,
                    connectionInitSql = connectionInitSqlOf(config),
                )
            try {
                Flyway
                    .configure()
                    .dataSource(ds)
                    .load()
                    .migrate()
            } catch (e: Exception) {
                ds.close() // a refused migration (V6_1 names a missing grant) must not leave the pool open
                throw e
            }
            val database = Database.connect(ds)
            val graph = graphOf(config)
            // the AGE arm refuses to start without its graph, grant and preamble — not on the first ingest
            if (graph is AgeGraphAdapter) {
                try {
                    transaction(database) { graph.checkReady() }
                } catch (e: IllegalStateException) {
                    ds.close()
                    throw e
                }
            }
            val embedConfig = embedConfigOf(config)
            return CorpusStores(
                relational = ExposedRelationalAdapter(),
                annotations = ExposedAnnotationAdapter(),
                fullText = PostgresFullTextAdapter(),
                notebooks = ExposedNotebookAdapter(),
                graph = graph,
                vector = PgVectorAdapter(),
                embeddings = embeddingsOf(config, embedConfig),
                embedConfig = embedConfig,
                transactor = ExposedTransactor(database),
                profile = "postgres",
                concepts = ExposedConceptAdapter(),
            )
        }
    }
}
