// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import com.typesafe.config.Config
import com.typesafe.config.ConfigValueType
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.HttpClient
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.artefacts.ArtefactSweeper
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.catalog.LineageRecorder
import org.tatrman.docwh.pipeline.catalog.InMemoryAssetCatalog
import org.tatrman.docwh.pipeline.catalog.PostgresAssetCatalog
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.clients.HttpStoreClient
import org.tatrman.docwh.pipeline.clients.MartSync
import org.tatrman.docwh.pipeline.clients.RegistrySync
import org.tatrman.docwh.pipeline.dispatch.CompletionConsumer
import org.tatrman.docwh.pipeline.dispatch.DEFAULT_MAX_DELIVERIES
import org.tatrman.docwh.pipeline.dispatch.WarehouseReadiness
import org.tatrman.docwh.pipeline.dispatch.WorkItemDispatcher
import org.tatrman.docwh.pipeline.clients.HttpCorpusPageWriter
import org.tatrman.docwh.pipeline.clients.HttpEmbeddingsClient
import org.tatrman.docwh.pipeline.clients.HttpLlmGatewayClient
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.compile.CompileCost
import org.tatrman.docwh.pipeline.compile.ContradictionDetector
import org.tatrman.docwh.pipeline.compile.ModelPrices
import org.tatrman.docwh.pipeline.compile.WikiCompiler
import org.tatrman.docwh.pipeline.kinds.compile.CompileKind
import org.tatrman.docwh.pipeline.kinds.EmbedKind
import org.tatrman.docwh.pipeline.kinds.HostedWorker
import org.tatrman.docwh.pipeline.kinds.SplitKind
import org.tatrman.docwh.pipeline.kinds.hosted
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.grpc.PackProtos
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.runs.RunLifecycle
import org.tatrman.docwh.pipeline.queue.PipelineMetrics
import org.tatrman.docwh.pipeline.state.ExposedProcessingState
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.Recovery
import org.tatrman.pgmq.PgmqMigrations
import org.tatrman.pgmq.Queues
import java.time.Duration
import kotlin.time.toKotlinDuration

private val log = LoggerFactory.getLogger("org.tatrman.docwh.pipeline.Processing")

/** A JDBC target from `<prefix>.{url, user, password}`; null when `url` is empty. */
internal data class DbTarget(
    val url: String,
    val user: String,
    val password: String,
) {
    fun pool(
        name: String,
        schema: String? = null,
    ): HikariDataSource =
        HikariDataSource(
            HikariConfig().apply {
                poolName = name
                jdbcUrl = url
                // The JDBC URL may include credentials. Set the user and
                // the password only when the config names them
                user.takeIf { it.isNotBlank() }?.let { username = it }
                this@DbTarget.password.takeIf { it.isNotBlank() }?.let { password = it }
                maximumPoolSize = 8
                schema?.let { this.schema = it }
            },
        )

    companion object {
        fun of(
            config: Config,
            prefix: String,
        ): DbTarget? {
            fun s(k: String) = configOr(config, "$prefix.$k", "")
            return s("url").takeIf { it.isNotBlank() }?.let { DbTarget(it, s("user"), s("password")) }
        }
    }
}

/**
 * The catalogue: `docwh.pipeline.catalog.db.*` → [PostgresAssetCatalog] on `docwh_catalogue`
 * (Flyway `classpath:db/catalog`); unset → [InMemoryAssetCatalog], with a WARN — nothing registered survives a restart.
 */
internal fun catalogOf(config: Config): AssetCatalog {
    val target =
        DbTarget.of(config, "docwh.pipeline.catalog.db") ?: run {
            log.warn("docwh.pipeline.catalog.db.url is not set: the asset catalogue is in memory (lost on restart)")
            return InMemoryAssetCatalog()
        }
    val ds = target.pool("docwh-catalogue")
    Flyway
        .configure()
        .dataSource(ds)
        .locations("classpath:db/catalog")
        .load()
        .migrate()
    return PostgresAssetCatalog(Database.connect(ds))
}

/** The running processing loop: what the gRPC/REST surface reads and registers through. */
class Processing(
    val state: ProcessingState,
    val planner: Planner,
    val dispatcher: WorkItemDispatcher,
    val lifecycle: RunLifecycle,
    val artefacts: ArtefactSweeper,
    /** What the dispatcher holds work on, and RegisterAsset warns about: one value for both. */
    val readiness: WarehouseReadiness,
    val jobs: List<Job>,
)

/** main's processing loop and RegisterAsset ([wire]); [processingFailure] is why the loop did not start. */
class Wiring(
    val processing: Processing?,
    val processingFailure: String?,
    val registration: RegisterAssetService?,
)

/**
 * The processing loop and RegisterAsset of a loaded [pack], as `main` wires them — one function, so a spec reaches
 * the production wiring. A loop that cannot start ([startProcessing] throws: the stage unavailable, a
 * migration) keeps the pod up with `/ready` 503 and the reason, not a crash-loop whose reason only the previous
 * container's log has. RegisterAsset holds on the loop's [Processing.readiness]; with no loop it
 * refuses before it reads one. No loaded pack: neither.
 */
fun wire(
    config: Config,
    pack: PackState,
    registrySync: RegistrySync?,
    martSync: MartSync?,
    http: HttpClient,
    storeBase: String,
    catalog: AssetCatalog,
    stage: Stage,
    meters: MeterRegistry,
    scope: CoroutineScope,
): Wiring {
    val loaded = (pack as? PackState.Loaded)?.pack ?: return Wiring(null, null, null)
    var failure: String? = null
    val processing =
        try {
            startProcessing(config, loaded, registrySync, martSync, http, storeBase, catalog, stage, meters, scope)
        } catch (e: Exception) {
            log.error("the processing loop did not start — /ready is 503 until a restart starts it: {}", e.message, e)
            failure = "${e::class.simpleName}: ${e.message?.lineSequence()?.firstOrNull().orEmpty()}"
            null
        }
    val registration =
        RegisterAssetService(
            pack,
            catalog,
            stage.store,
            processing?.state,
            processing?.planner,
            processing?.dispatcher,
            processing?.readiness ?: WarehouseReadiness.READY,
        )
    return Wiring(processing, failure, registration)
}

/**
 * What the dispatcher and RegisterAsset wait for: the pack's types ([RegistrySync] SYNCED) and, when
 * the pack has marts, its marts ([MartSync] SYNCED) — a split before its mart exists fails `notebook_not_found`. A null [martSync] (a pack without marts) holds nothing.
 */
internal fun warehouseReadiness(
    registrySync: RegistrySync?,
    martSync: MartSync?,
): WarehouseReadiness =
    WarehouseReadiness(
        typesReady = { registrySync?.state == RegistrySync.State.SYNCED },
        martsReady = { martSync == null || martSync.state == MartSync.State.SYNCED },
        martsState = { martSync?.state?.name ?: "none" },
    )

/**
 * Starts the processing loop for a loaded [pack] — never on a [stage] that has no S3 client (a recovered or retried split would fail for good, leaving its plan
 * PLAN_FAILED): the `pipeline` DB (`docwh.pipeline.pipeline.db.*`,
 * [migratePipeline]: pgmq's vendored install, then `classpath:db/pipeline`), the queues of every feed's graph and of the hosted kinds
 * (`ensureQueue`, idempotent), then four loops — the completion consumer, the hosted worker (`split`), the
 * dispatcher's tick (subject debounce, held steps) and the queue meters. Null — and no loop — when the DB is not set.
 */
internal fun startProcessing(
    config: Config,
    pack: Pack,
    registrySync: RegistrySync?,
    martSync: MartSync?,
    http: HttpClient,
    storeBase: String,
    catalog: AssetCatalog,
    stage: Stage,
    meters: MeterRegistry,
    scope: CoroutineScope,
): Processing? {
    stage.failure?.let { error("the stage has no S3 client, so nothing is processed until a restart fixes it: $it") }
    val target =
        DbTarget.of(config, "docwh.pipeline.pipeline.db") ?: run {
            log.warn(
                "docwh.pipeline.pipeline.db.url is not set: the pack is loaded but nothing is planned (RegisterAsset refuses)",
            )
            return null
        }
    val token = configOr(config, "docwh.pipeline.store.service-token", "")
    if (token.isBlank()) {
        log.error(
            "docwh.pipeline.store.service-token is not set: every warehouse write of the pipeline will be refused",
        )
    }
    val ds = target.pool("docwh-pipeline", PIPELINE_SCHEMA)
    migratePipeline(ds)
    val state = ExposedProcessingState(Database.connect(ds), ds)
    val store = HttpStoreClient(http, storeBase, token)
    val debounce =
        if (config.hasPath("docwh.pipeline.subjects.debounce")) {
            config.getDuration("docwh.pipeline.subjects.debounce")
        } else {
            Duration.ofSeconds(30)
        }
    val maxDeliveries =
        if (config.hasPath("docwh.pipeline.max-deliveries")) {
            config.getInt("docwh.pipeline.max-deliveries")
        } else {
            DEFAULT_MAX_DELIVERIES
        }
    val planner = Planner(pack, store, debounce)
    val metrics = PipelineMetrics(meters)
    val readiness = warehouseReadiness(registrySync, martSync)
    val dispatcher = WorkItemDispatcher(pack, planner, readiness, metrics, maxDeliveries)
    val hosted =
        HostedWorker(
            state,
            pack,
            mapOf(
                Planner.SPLIT_KIND to SplitKind(catalog, stage.store, store).hosted(),
                Planner.EMBED_KIND to
                    EmbedKind(
                        store,
                        catalog,
                        HttpEmbeddingsClient(
                            http,
                            gatewayBaseOf(config),
                            configOr(config, "docwh.pipeline.llmgateway.api-key", ""),
                        ),
                        if (config.hasPath(
                                "docwh.pipeline.embed.dimensions",
                            )
                        ) {
                            config.getInt("docwh.pipeline.embed.dimensions")
                        } else {
                            1536
                        },
                        configOr(config, "docwh.pipeline.embed.model-version", "1"),
                    ),
                Planner.COMPILE_KIND to compileKind(config, http, storeBase, token, store, catalog),
            ),
            maxDeliveries,
        )
    unkeptLimits(pack, compileCostOf(config)).forEach {
        log.warn(
            "{} has a cost limit, and there are no prices or no cap on output tokens: every run of it will fail",
            it,
        )
    }
    val queues = (pack.feeds.values.flatMap { it.queues() } + hosted.queues() + Queues.DONE).distinct()
    state.ensureQueues(queues)
    log.info(
        "processing: {} queues, debounce {}, max deliveries {}, {} hosted families",
        queues.size,
        debounce,
        maxDeliveries,
        hosted.queues().size / 2,
    )
    val consumer =
        CompletionConsumer(
            state,
            pack,
            planner,
            dispatcher,
            metrics,
            maxDeliveries,
            lineage = LineageRecorder(state, catalog),
            store = store,
        )
    val lifecycle = RunLifecycle(pack, planner, dispatcher, state, store)
    val hotDays =
        if (config.hasPath("docwh.pipeline.artefacts.hot-days")) {
            config.getLong("docwh.pipeline.artefacts.hot-days")
        } else {
            ArtefactSweeper.DEFAULT_HOT_DAYS
        }
    val cold = stage.cold(configOr(config, "docwh.pipeline.artefacts.cold-bucket", ArtefactSweeper.DEFAULT_BUCKET))
    val artefacts = ArtefactSweeper(state, cold, hotDays)
    recordVersions(state, pack)
    // recovery: a lost (or partly lost) pipeline DB is rebuilt from the catalogue and the warehouse, before the loops start
    runCatching { Recovery(pack, planner, dispatcher, state, store, catalog).run() }
        .onFailure { log.error("recovery failed: {}", it.message, it) }
    runCatching { lifecycle.finishAborts() }
        .onFailure { log.error("finishing the aborted jobs failed: {}", it.message, it) }
    // a pack reload: what changed since the current plans ran becomes a job, JOB_ESTIMATED (never run unapproved)
    runCatching { lifecycle.detectChanges() }.onFailure { log.error("change detection failed: {}", it.message, it) }
    val jobs =
        listOf(
            consumer.start(scope),
            hosted.start(scope),
            scope.launch {
                while (isActive) {
                    try {
                        dispatcher.tick(state)
                        lifecycle.advance()
                    } catch (e: Exception) {
                        log.error("dispatcher tick failed: {}", e.message, e)
                    }
                    delay(TICK_MS)
                }
            },
            metrics.start(scope, state, queues),
            artefacts.start(scope),
        )
    return Processing(state, planner, dispatcher, lifecycle, artefacts, readiness, jobs)
}

/**
 * Every manifest and the registry of the loaded [pack], kept by hash: a step queued before a
 * pack change carries the old version hash, and `GET /v1/processors/{family}?versionHash=` / `GET /v1/registry/{v}`
 * must still answer it. Insert-only: a hash names its content.
 */
internal fun recordVersions(
    state: ProcessingState,
    pack: Pack,
) {
    state.tx {
        pack.processors.values.forEach {
            putProcessorVersion(it.family, it.versionHash, PackProtos.processorJson(it))
        }
        putRegistryVersion(pack.registry.version, PackProtos.registryJson(pack.registry))
    }
}

/**
 * The compile family: the gateway's chat tier (`docwh.pipeline.llmgateway.model`, default `fast`, never a
 * model name) with its request timeout ([llmGatewayOf]), the token budget (`docwh.pipeline.compile.token-budget`,
 * 0 = none), pages through `/load/pages`. Internal for its spec (the configured timeout reaches the kind).
 */
internal fun compileKind(
    config: Config,
    http: HttpClient,
    storeBase: String,
    token: String,
    store: StoreClient,
    catalog: AssetCatalog,
): CompileKind {
    val llm = llmGatewayOf(config, http)
    val cost = compileCostOf(config)
    val budget =
        if (config.hasPath(
                "docwh.pipeline.compile.token-budget",
            )
        ) {
            config.getInt("docwh.pipeline.compile.token-budget")
        } else {
            0
        }
    return CompileKind(
        store,
        catalog,
        HttpCorpusPageWriter(http, storeBase, token),
        WikiCompiler(llm, tokenBudget = budget),
        ContradictionDetector(llm),
        cost = cost,
    )
}

/**
 * The prices of the compile's model and the cap on an answer's tokens, for `budget.max_cost_per_run_usd` of the compile
 * family; each empty by default. One price without the other, or a value that is no number, is refused at boot.
 */
internal fun compileCostOf(config: Config): CompileCost {
    fun <T : Any> read(
        path: String,
        parse: (String) -> T?,
    ): T? =
        configOr(config, path, "").trim().takeIf { it.isNotEmpty() }?.let {
            requireNotNull(parse(it)) { "$path is not a number (was '$it')" }
        }

    val inPerM = read(PRICE_IN, String::toDoubleOrNull)
    val outPerM = read(PRICE_OUT, String::toDoubleOrNull)
    require((inPerM == null) == (outPerM == null)) { "$PRICE_IN and $PRICE_OUT are set together, or neither" }
    return CompileCost(
        if (inPerM != null && outPerM != null) ModelPrices(inPerM, outPerM) else null,
        read(MAX_OUTPUT_TOKENS, String::toIntOrNull),
    )
}

/** The compile families of [pack] whose cost limit this deployment cannot keep: each fails before its first call. */
internal fun unkeptLimits(
    pack: Pack,
    cost: CompileCost,
): List<String> =
    pack.processors.values
        .filter { it.manifest.kind == Planner.COMPILE_KIND && it.manifest.budget?.maxCostPerRunUsd != null }
        .map { it.family }
        .takeIf { cost.prices == null || cost.maxOutputTokens == null }
        .orEmpty()

private const val PRICE_IN = "docwh.pipeline.llmgateway.price-in-per-m"
private const val PRICE_OUT = "docwh.pipeline.llmgateway.price-out-per-m"
private const val MAX_OUTPUT_TOKENS = "docwh.pipeline.compile.max-output-tokens"

/**
 * The compile's chat client: the gateway's tier, its key, and the call's own request timeout
 * (`docwh.pipeline.llmgateway.request-timeout`, default 120 s), which [http]'s 15 s bound would otherwise cap.
 */
internal fun llmGatewayOf(
    config: Config,
    http: HttpClient,
): HttpLlmGatewayClient =
    HttpLlmGatewayClient(
        http,
        gatewayBaseOf(config),
        configOr(config, "docwh.pipeline.llmgateway.model", "fast"),
        configOr(config, "docwh.pipeline.llmgateway.api-key", ""),
        if (config.hasPath(LLM_REQUEST_TIMEOUT)) {
            requestTimeoutOf(config)
        } else {
            HttpLlmGatewayClient.DEFAULT_REQUEST_TIMEOUT
        },
    )

/**
 * The request timeout must be written with its unit. HOCON reads a bare number as milliseconds, both a
 * NUMBER (`= 1200`) and a STRING (`= "1200"`, and so every value from the environment:
 * `DOCWH_PIPELINE_LLM_GATEWAY_REQUEST_TIMEOUT=1200`), so `1200` meant as seconds is 1.2 s and every compile degrades
 * (the same failure as a missing timeout). A floor cannot tell the two apart; only the missing unit can.
 */
private fun requestTimeoutOf(config: Config): kotlin.time.Duration {
    val value = config.getValue(LLM_REQUEST_TIMEOUT)
    val written = value.unwrapped().toString()
    require(value.valueType() != ConfigValueType.NUMBER && !UNITLESS.matches(written)) {
        "$LLM_REQUEST_TIMEOUT needs its unit (was '$written'), e.g. 120s"
    }
    return config.getDuration(LLM_REQUEST_TIMEOUT).toKotlinDuration()
}

private val UNITLESS = Regex("""\s*[0-9]+(\.[0-9]+)?\s*""")

private const val LLM_REQUEST_TIMEOUT = "docwh.pipeline.llmgateway.request-timeout"

/**
 * The `pipeline` DB's own tables live in schema `pipeline`: a worker host writes `pipeline.run_artefacts` in its
 * `done` transaction (docproc's runner) — and, since V6, stages a run's sections in `pipeline.run_sections`
 * before its warehouse load — and a lost pipeline DB is a dropped schema. pgmq keeps its `pgmq` schema.
 * The pool's connections have `search_path = pipeline` ([DbTarget.pool]).
 */
const val PIPELINE_SCHEMA = "pipeline"

private const val PGMQ_SCHEMA = "pgmq"

/**
 * Flyway over the `pipeline` DB — two histories, so either schema can be lost alone: pgmq's vendored
 * install first, its history `pgmq.flyway_pgmq_history` (a pgmq installed under the old single history — no history
 * of its own, `pgmq.meta` there — is baselined at its V2, not installed twice); then `db/pipeline` into
 * [PIPELINE_SCHEMA], its history there (the V2 row an old single history holds is no longer a local migration, and is
 * ignored). A dropped `pipeline` schema migrates again from V1 over the surviving queues — `V3__queues.sql`'s
 * `pgmq.create` is idempotent.
 */
fun migratePipeline(ds: javax.sql.DataSource) {
    Flyway
        .configure()
        .dataSource(ds)
        .schemas(PGMQ_SCHEMA)
        .defaultSchema(PGMQ_SCHEMA)
        .table("flyway_pgmq_history")
        .locations(PgmqMigrations.LOCATION)
        .baselineOnMigrate(true)
        .baselineVersion("2")
        .load()
        .migrate()
    Flyway
        .configure()
        .dataSource(ds)
        .schemas(PIPELINE_SCHEMA)
        .defaultSchema(PIPELINE_SCHEMA)
        .locations("classpath:db/pipeline")
        .ignoreMigrationPatterns("*:missing")
        .load()
        .migrate()
}

private const val TICK_MS = 2_000L
