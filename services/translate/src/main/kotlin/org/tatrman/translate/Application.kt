// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.tatrman.meta.v1.GetQueryRequest
import org.tatrman.meta.v1.GetQueryResponse
import org.tatrman.meta.v1.GetSnapshotRequest
import org.tatrman.meta.v1.GetStatusRequest
import org.tatrman.meta.v1.MetadataServiceGrpcKt
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.protobuf.services.ProtoReflectionServiceV1
import shared.logging.IncomingCallLoggingInterceptor
import shared.logging.OutgoingCallLoggingInterceptor
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.BootFixtureModel
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.model.ModelHandleProvider
import org.tatrman.translate.model.StaticModelHandleProvider
import shared.ktor.KtorConfigFactory
import shared.ktor.KtorServerBootstrap
import shared.ktor.installKtorServerBase
import shared.ktor.serveUntilStopped
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import shared.otel.OtelEndpointConfig
import shared.otel.createOpenTelemetrySdk
import java.util.concurrent.TimeUnit

private val log = LoggerFactory.getLogger("org.tatrman.translate.Application")

/**
 * Representative warm-up query against the boot fixture (`dbo.customer`). Mirrors the
 * hot paths a real pattern query hits — INNER JOIN (with a colliding key name),
 * MIN/SUM aggregates, CAST(text→float), unary minus, `||` concat + SUBSTRING + LIKE,
 * GROUP BY, ORDER BY DESC + row limit — so priming it warms the parse AND unparse halves.
 */
internal val WARMUP_SQL =
    """
    SELECT MIN(a.id) AS mn,
           SUM(CAST(a.name AS FLOAT)) AS s,
           -SUM(CAST(a.name AS FLOAT)) AS neg
    FROM customer a
    JOIN customer b ON a.id = b.id
    WHERE (a.name LIKE a.name || '%' OR a.name LIKE '%' || a.name || '%')
      AND SUBSTRING(a.name, 1, 1) = 'A'
    GROUP BY a.id
    ORDER BY SUM(CAST(a.name AS FLOAT)) DESC
    OFFSET 0 ROWS FETCH NEXT 30 ROWS ONLY
    """.trimIndent()

/**
 * Prime Calcite once at startup. The ~40-50s first-parse cost is JVM-level
 * (class-load + JIT + Janino codegen + planner/rule static init) and
 * model-independent, so we warm against the boot fixture. Best-effort: any
 * failure is logged and swallowed — the worst case is the old cold-start.
 */
private suspend fun warmUpCalcite() {
    val started = System.currentTimeMillis()
    try {
        withContext(Dispatchers.Default) {
            val translator = Translator(BootFixtureModel.handle())
            when (
                val parsed =
                    translator.parseToRelNode(
                        WARMUP_SQL,
                        Language.SQL,
                        SchemaCode.DB,
                        sourceSchema = SchemaCode.DB,
                    )
            ) {
                is ParseResult.Success ->
                    translator.unparseFromRelNode(parsed.plan, Language.SQL, SqlDialect.MSSQL, optimize = true)
                is ParseResult.Failure ->
                    log.warn("Calcite warm-up parse returned failure (non-fatal): {} — {}", parsed.code, parsed.message)
            }
        }
        log.info(
            "Calcite warm-up complete in {} ms — first real query should be warm",
            System.currentTimeMillis() - started,
        )
    } catch (e: Exception) {
        log.warn(
            "Calcite warm-up failed after {} ms (non-fatal); first real query pays cold-start",
            System.currentTimeMillis() - started,
            e,
        )
    }
}

fun main() {
    val config = ConfigFactory.load()
    val serverConfig = KtorConfigFactory.fromConfig(config, "translate", 7275)
    KtorServerBootstrap.createServer(serverConfig) { module(config) }.serveUntilStopped()
}

fun Application.module(config: Config) {
    installKtorServerBase(KtorConfigFactory.fromConfig(config, "translate", 7275))

    // OTel SDK init: configures OTLP trace/metric/log exporters AND installs the bridge
    // into the Logback OpenTelemetryAppender so all SLF4J logs are forwarded to OTLP → Alloy → Loki.
    createOpenTelemetrySdk(
        OtelEndpointConfig(
            serviceName = "translate",
            protocol = System.getenv("TRANSLATE_OTEL_PROTOCOL") ?: "grpc",
        ),
    )

    val useFixture =
        config.hasPath("translate.use-fixture-model") && config.getBoolean("translate.use-fixture-model")

    // Production: a MetadataServiceModelHandleProvider that asks the metadata service's GetSnapshot
    // (ETag-skip) at every call that does not name the model it holds, and polls it besides. Until the
    // first model is loaded every call is refused. Tests / no Metadata reachable: the static boot
    // fixture (translate.use-fixture-model = true).
    var metadataChannel: ManagedChannel? = null
    var getQueryFn: (suspend (GetQueryRequest) -> GetQueryResponse)? = null
    val modelProvider: ModelHandleProvider =
        if (useFixture) {
            log.warn("Translate booting with fixture model (translate.use-fixture-model = true)")
            StaticModelHandleProvider(BootFixtureModel.handle())
        } else {
            val host = config.getString("metadata.host")
            val port = config.getInt("metadata.port")
            val pollSeconds =
                if (config.hasPath(
                        "metadata.poll-interval-seconds",
                    )
                ) {
                    config.getInt("metadata.poll-interval-seconds")
                } else {
                    600
                }
            val channel =
                ManagedChannelBuilder
                    .forAddress(host, port)
                    .usePlaintext()
                    .keepAliveTime(30, TimeUnit.SECONDS)
                    .keepAliveTimeout(10, TimeUnit.SECONDS)
                    .keepAliveWithoutCalls(true)
                    .intercept(OutgoingCallLoggingInterceptor())
                    .build()
            metadataChannel = channel
            val snapshotDeadlineSeconds =
                if (config.hasPath("metadata.snapshot-deadline-seconds")) {
                    config.getInt("metadata.snapshot-deadline-seconds")
                } else {
                    30
                }
            val initialRetrySeconds =
                if (config.hasPath("metadata.initial-retry-seconds")) {
                    config.getInt("metadata.initial-retry-seconds")
                } else {
                    5
                }
            val stub = MetadataServiceGrpcKt.MetadataServiceCoroutineStub(channel)
            getQueryFn = { req: GetQueryRequest -> stub.withDeadlineAfter(10, TimeUnit.SECONDS).getQuery(req) }
            log.info(
                "Translate using Metadata at {}:{} (poll every {}s, snapshot deadline {}s, initial retry {}s)",
                host,
                port,
                pollSeconds,
                snapshotDeadlineSeconds,
                initialRetrySeconds,
            )

            fun csvSet(key: String): Set<String> =
                config
                    .getString(key)
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()

            val unparsedLimitSeconds =
                if (config.hasPath("metadata.unparsed-limit-seconds")) {
                    config.getInt("metadata.unparsed-limit-seconds")
                } else {
                    120
                }

            MetadataServiceModelHandleProvider(
                getSnapshot = { req: GetSnapshotRequest ->
                    stub.withDeadlineAfter(snapshotDeadlineSeconds.toLong(), TimeUnit.SECONDS).getSnapshot(req)
                },
                getStatus = {
                    stub.withDeadlineAfter(5, TimeUnit.SECONDS).getStatus(GetStatusRequest.getDefaultInstance())
                },
                refreshIntervalMs = pollSeconds * 1_000L,
                initialRetryIntervalMs = initialRetrySeconds * 1_000L,
                unparsedLimitMs = unparsedLimitSeconds * 1_000L,
                endpoint = "$host:$port",
                placedPackages = csvSet("translate.placed-packages"),
                placedEntities = csvSet("translate.placed-entities"),
            ).also { it.start(this) }
        }

    val translatorService =
        TranslatorServiceImpl(
            modelProvider,
            getQuery = getQueryFn,
            refuseUnconditionedBareJoins =
                !config.hasPath("translate.refuse-unconditioned-bare-joins") ||
                    config.getBoolean("translate.refuse-unconditioned-bare-joins"),
        )

    val grpcPort = config.getInt("grpc.port")
    val maxMessageSize = config.getInt("grpc.max-message-size-bytes")
    val reflectionEnabled =
        config.hasPath("grpc.reflection-enabled") && config.getBoolean("grpc.reflection-enabled")
    val grpcServer =
        NettyServerBuilder
            .forPort(grpcPort)
            // Tolerate clients' keepalive (30s pings, incl. idle) instead of GOAWAY too_many_pings.
            .permitKeepAliveTime(20, TimeUnit.SECONDS)
            .permitKeepAliveWithoutCalls(true)
            .maxInboundMessageSize(maxMessageSize)
            .intercept(IncomingCallLoggingInterceptor())
            .addService(translatorService)
            .apply { if (reflectionEnabled) addService(ProtoReflectionServiceV1.newInstance()) }
            .build()

    launch {
        grpcServer.start()
        log.info("Translate gRPC server started on port {} (reflection={})", grpcPort, reflectionEnabled)
        grpcServer.awaitTermination()
    }

    // Prime Calcite at startup so the FIRST real query doesn't eat the ~40-50s
    // cold-start (class-load + JIT + Janino codegen + planner/rule static init).
    // That cost is JVM-level and model-independent, so we warm against the
    // always-available boot fixture with a query that exercises the hot paths
    // (join + aggregate + cast + ||/SUBSTRING/LIKE + sort/limit), then unparse
    // it to MSSQL to warm the RelToSql half too. Backgrounded so it never blocks
    // server start or readiness.
    launch { warmUpCalcite() }

    routing {
        get("/health") { call.respond(buildJsonObject { put("status", "UP") }) }
        modelRoutes(modelProvider, grpcPort)
    }

    monitor.subscribe(ApplicationStopping) {
        log.info("Shutting down translate gRPC server")
        (modelProvider as? MetadataServiceModelHandleProvider)?.stop()
        metadataChannel?.shutdown()?.awaitTermination(5, TimeUnit.SECONDS)
        grpcServer.shutdown()
    }
}
