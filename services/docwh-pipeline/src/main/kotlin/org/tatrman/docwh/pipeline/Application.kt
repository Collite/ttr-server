// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.grpc.ServerInterceptors
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.artefacts.ColdArtefacts
import org.tatrman.docwh.pipeline.artefacts.S3ColdArtefacts
import org.tatrman.docwh.pipeline.http.OperatorAuth
import org.tatrman.docwh.pipeline.http.assetContentRoutes
import org.tatrman.docwh.pipeline.http.assetRoutes
import org.tatrman.docwh.pipeline.http.operatorRoutes
import org.tatrman.docwh.pipeline.clients.HttpStoreClient
import org.tatrman.docwh.pipeline.clients.MartSync
import org.tatrman.docwh.pipeline.clients.pipelineHttpClient
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import org.tatrman.docwh.pipeline.auth.HttpJwksProvider
import org.tatrman.docwh.pipeline.auth.RsaJwksSignatureVerifier
import org.tatrman.docwh.pipeline.clients.RegistrySync
import org.tatrman.docwh.pipeline.grpc.PipelineServiceImpl
import org.tatrman.docwh.pipeline.grpc.ServiceTokenInterceptor
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.manifest.KindHosts
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.stage.AssetContent
import org.tatrman.docwh.pipeline.stage.SeaweedAssetStore
import org.tatrman.docwh.pipeline.stage.StageStore
import org.tatrman.docwh.pipeline.stage.UnavailableStage
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import java.net.URI
import java.util.concurrent.TimeUnit
import shared.ktor.serveUntilStopped

private val log = LoggerFactory.getLogger("org.tatrman.docwh.pipeline.Application")

/**
 * Bootstrap: the mounted pack, the durable catalogue, the processing loop on the `pipeline`
 * DB (planner, dispatcher, completion consumer, the hosted kinds split · embed · compile, recovery of a lost pipeline DB, the artefact
 * sweep), gRPC `PipelineService` on 7281 and Ktor on 7280 (the probes and the operator REST mirror).
 */
fun main() {
    val config = ConfigFactory.load()
    val httpPort = config.getInt("docwh.pipeline.http.port")
    val grpcPort = config.getInt("docwh.pipeline.grpc.port")

    val meterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    // a stage whose S3 client cannot be built keeps the pod up (/ready 503 with the reason)
    val stage = stageOf(config)
    // The durable catalogue on docwh_catalogue (in memory when docwh.pipeline.catalog.db.url is unset)
    val catalog = catalogOf(config)

    val storeBase =
        "http://${config.getString("docwh.pipeline.store.host")}:${config.getInt("docwh.pipeline.store.port")}"
    // every call bounded at 15 s, the compile chat alone at docwh.pipeline.llmgateway.request-timeout
    val http = pipelineHttpClient()
    Runtime.getRuntime().addShutdownHook(Thread { http.close() })

    // The mounted pack (manifests · type registry · graphs); its types go to the warehouse.
    val pack = PackState.boot(configOr(config, "docwh.pipeline.pack.path", ""), codeVersionsOf(config))
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val registrySync =
        (pack as? PackState.Loaded)?.let { loaded ->
            RegistrySync(http, storeBase, configOr(config, "docwh.pipeline.store.service-token", "")).also {
                it.start(background, loaded.pack.registry)
            }
        }
    // The pack's marts (marts.yaml) into the warehouse: created when missing, profiles written
    val martSync =
        (pack as? PackState.Loaded)?.pack?.takeIf { it.marts.isNotEmpty() }?.let { p ->
            MartSync(http, storeBase, configOr(config, "docwh.pipeline.store.service-token", ""), p.name).also {
                it.start(background, p.marts)
            }
        }

    // The processing loop and RegisterAsset ([wire]; a loop that cannot start keeps the pod up)
    val wiring = wire(config, pack, registrySync, martSync, http, storeBase, catalog, stage, meterRegistry, background)
    val processing = wiring.processing

    // One Store client for the operator's door: the callers' mart reads and the withdrawal's call
    val operatorStore = HttpStoreClient(http, storeBase, configOr(config, "docwh.pipeline.store.service-token", ""))
    val operations =
        Operations(
            pack,
            catalog,
            wiring.registration,
            processing?.state,
            processing?.lifecycle,
            processing?.planner,
            processing?.dispatcher,
            processing?.artefacts,
            store = operatorStore,
        )
    // The operator REST's callers: the service token, or a Keycloak bearer (marts via the store's ACLs)
    val auth =
        OperatorAuth(
            configOr(config, "docwh.pipeline.store.service-token", ""),
            operatorAuthenticator(config),
            operatorStore,
            adminRole = operatorAdminRole(config),
        )
    val service = PipelineServiceImpl(operations)
    // The gRPC lifecycle writes need the service token; with none configured they are refused
    val serviceToken = configOr(config, "docwh.pipeline.store.service-token", "")
    if (serviceToken.isBlank()) {
        log.warn("docwh.pipeline.store.service-token is not set: the gRPC door refuses every lifecycle write")
    }
    val grpcServer =
        NettyServerBuilder
            .forPort(grpcPort)
            .permitKeepAliveTime(20, TimeUnit.SECONDS)
            .permitKeepAliveWithoutCalls(true)
            .maxInboundMessageSize(33554432) // 32 MiB; matches charon/metadata
            .addService(ServerInterceptors.intercept(service, ServiceTokenInterceptor(serviceToken)))
            .build()
    Runtime.getRuntime().addShutdownHook(Thread { grpcServer.shutdownNow() })
    grpcServer.start()
    log.info("docwh-pipeline gRPC server started on :{}", grpcPort)

    embeddedServer(Netty, port = httpPort, host = "0.0.0.0", module = {
        module(
            meterRegistry,
            pack,
            registrySync,
            operations,
            auth,
            wiring.processingFailure,
            martSync,
            stage.failure,
            assetContent = stage.store,
        )
    }).serveUntilStopped()
}

/**
 * The stage, and [failure] when its S3 client ([s3]) cannot be built: [store] then refuses with it, and processing
 * does not start.
 */
class Stage(
    val store: StageStore,
    private val s3: S3Client?,
    val failure: String?,
) {
    /** The artefact sweep's cold [bucket] on the same client; [startProcessing] asks only a stage that has one. */
    fun cold(bucket: String): ColdArtefacts =
        S3ColdArtefacts(s3 ?: error("the stage has no S3 client: $failure"), bucket)
}

/**
 * The stage on `docwh.pipeline.seaweed.*`: a client the config cannot build — [seaweedCredentials]'s
 * one key without the other — is an [UnavailableStage] that refuses with the reason, never a throw out of `main`.
 */
internal fun stageOf(config: Config): Stage {
    val bucket = config.getString("docwh.pipeline.seaweed.bucket")
    return try {
        val s3 = buildS3Client(config)
        Stage(SeaweedAssetStore(s3, bucket), s3, null)
    } catch (e: IllegalArgumentException) {
        val reason = e.message ?: e.javaClass.simpleName
        log.error(
            "the stage has no S3 client — /ready is 503 and the stage refuses until the config is fixed: {}",
            reason,
        )
        Stage(UnavailableStage(reason), null, reason)
    }
}

internal fun buildS3Client(config: Config): S3Client {
    val endpoint = config.getString("docwh.pipeline.seaweed.endpoint")
    val region =
        if (config.hasPath(
                "docwh.pipeline.seaweed.region",
            )
        ) {
            config.getString("docwh.pipeline.seaweed.region")
        } else {
            "us-east-1"
        }
    val accessKey =
        if (config.hasPath(
                "docwh.pipeline.seaweed.access-key",
            )
        ) {
            config.getString("docwh.pipeline.seaweed.access-key")
        } else {
            ""
        }
    val secretKey =
        if (config.hasPath(
                "docwh.pipeline.seaweed.secret-key",
            )
        ) {
            config.getString("docwh.pipeline.seaweed.secret-key")
        } else {
            ""
        }
    val builder =
        S3Client
            .builder()
            .region(Region.of(region))
            .endpointOverride(URI.create(endpoint))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .credentialsProvider(seaweedCredentials(accessKey, secretKey))
    return builder.build()
}

/**
 * The stage's S3 credentials: both keys blank is the unauthenticated gateway (the clusters' SeaweedFS, as Charon
 * reads it), so requests go unsigned. One key without the other is a misconfiguration, refused at boot. Blank keys
 * used to fall to the AWS SDK's default chain, which finds nothing in a pod: every RegisterAsset with content failed
 * `INTERNAL: Unable to load credentials`.
 */
internal fun seaweedCredentials(
    accessKey: String,
    secretKey: String,
): AwsCredentialsProvider {
    require(accessKey.isBlank() == secretKey.isBlank()) {
        "docwh.pipeline.seaweed: set both access-key and secret-key, or neither (an unauthenticated gateway)"
    }
    return if (accessKey.isBlank()) {
        AnonymousCredentialsProvider.create()
    } else {
        StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey))
    }
}

/** `docwh.pipeline.hosts.<host>.code-version` by host (`""` when unset) — part of every version hash. */
internal fun codeVersionsOf(config: Config): Map<String, String> =
    KindHosts.HOSTS.associateWith { configOr(config, "docwh.pipeline.hosts.\"$it\".code-version", "") }

/**
 * The operator REST's Keycloak bearer, configured as iris-bff's: `docwh.pipeline.auth.verify-signature`
 * (true in production — JWKS-verified RS256, `iss`/`aud` when set; false = decoded with `exp` enforced, local only, a
 * WARN), `jwks-uri` (or derived from `keycloak-issuer`), `audience`.
 */
internal fun operatorAuthenticator(config: Config): BearerAuthenticator {
    val verify =
        config.hasPath("docwh.pipeline.auth.verify-signature") &&
            config.getBoolean("docwh.pipeline.auth.verify-signature")
    val issuer = configOr(config, "docwh.pipeline.auth.keycloak-issuer", "").ifBlank { null }
    val audience = configOr(config, "docwh.pipeline.auth.audience", "").ifBlank { null }
    val jwks =
        configOr(config, "docwh.pipeline.auth.jwks-uri", "").ifBlank {
            issuer?.let { "${it.trimEnd('/')}/protocol/openid-connect/certs" }
        }
    if (!verify) {
        log.warn(
            "docwh.pipeline.auth.verify-signature is false: operator bearers are decoded, not verified (local only)",
        )
    } else if (jwks == null) {
        log.error(
            "docwh.pipeline.auth.verify-signature is true but no jwks-uri / keycloak-issuer: every bearer is refused",
        )
    }
    return BearerAuthenticator(
        verifySignature = verify,
        signatureVerifier =
            jwks
                ?.takeIf {
                    verify
                }?.let { RsaJwksSignatureVerifier(HttpJwksProvider(it), issuer = issuer, audience = audience) },
    )
}

/** `http://<docwh.pipeline.llmgateway.host>:<port>` (the gateway's in-cluster service). */
internal fun gatewayBaseOf(config: Config): String =
    "http://${configOr(config, "docwh.pipeline.llmgateway.host", "llm-gateway")}:" +
        (
            if (config.hasPath(
                    "docwh.pipeline.llmgateway.port",
                )
            ) {
                config.getInt("docwh.pipeline.llmgateway.port")
            } else {
                8080
            }
        )

/** The realm role that sees every mart (`docwh.pipeline.auth.admin-role`); unset or blank is [OperatorAuth.ADMIN_ROLE]. */
internal fun operatorAdminRole(config: Config): String =
    configOr(config, "docwh.pipeline.auth.admin-role", OperatorAuth.ADMIN_ROLE).ifBlank { OperatorAuth.ADMIN_ROLE }

internal fun configOr(
    config: Config,
    path: String,
    default: String,
): String = if (config.hasPath(path)) config.getString(path) else default

/**
 * The probes. `/ready` is 503 while the mounted pack is refused — the slug, the file and the reason are in
 * the body — so a bad pack never replaces a serving pod. It is 503 too when a loaded pack has pack types and
 * its warehouse registry sync has failed for good ([RegistrySync.State.REFUSED]) or cannot run (DISABLED: no service
 * token): the dispatcher would hold every family producing a pack type for ever. While the sync is still retrying
 * (PENDING) it stays 200, so a docwh-store outage does not block a rollout; a pack with no pack types holds nothing
 * and is 200 whatever the sync says. It is 503 when the processing loop failed to start ([processingFailure]: a
 * migration, recovery), and when the stage has no S3 client ([stageFailure]: one Seaweed key
 * without the other), with the reason. With no pack set (v1) it is 200. `/status` names the pack, its
 * feeds and registry, and both syncs' states, in every case, and the stage's failure.
 */
fun Application.module(
    meterRegistry: PrometheusMeterRegistry,
    pack: PackState = PackState.None,
    registrySync: RegistrySync? = null,
    operations: Operations? = null,
    auth: OperatorAuth? = null,
    processingFailure: String? = null,
    martSync: MartSync? = null,
    stageFailure: String? = null,
    assetContent: AssetContent? = null,
) {
    install(ContentNegotiation) { json() }
    routing {
        // The REST mirror (RegisterAsset multipart + the operator surface)
        if (operations != null && auth != null) {
            assetRoutes(operations, auth)
            operatorRoutes(operations, auth)
            // the asset's bytes, under the same callers and marts
            assetContent?.let { assetContentRoutes(operations, auth, it, meterRegistry) }
        }
        get("/health") { call.respond(buildJsonObject { put("status", "UP") }) }
        get("/ready") {
            if (pack is PackState.Refused) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    buildJsonObject {
                        put("status", "DOWN")
                        put("pack", packJson(pack, registrySync, martSync))
                    },
                )
                return@get
            }
            if (stageFailure != null) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    buildJsonObject {
                        put("status", "DOWN")
                        put("pack", packJson(pack, registrySync, martSync))
                        put("seaweed", buildJsonObject { put("error", stageFailure) })
                    },
                )
                return@get
            }
            if (processingFailure != null) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    buildJsonObject {
                        put("status", "DOWN")
                        put("pack", packJson(pack, registrySync, martSync))
                        put("processing", buildJsonObject { put("error", processingFailure) })
                    },
                )
                return@get
            }
            if (pack is PackState.Loaded && registrySync != null && registryBlocks(pack, registrySync)) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    buildJsonObject {
                        put("status", "DOWN")
                        put("pack", packJson(pack, registrySync, martSync))
                        put(
                            "registrySync",
                            buildJsonObject {
                                put("state", registrySync.state.name)
                                put("detail", registrySync.detail)
                            },
                        )
                    },
                )
                return@get
            }
            if (martSync != null && martSync.state in setOf(MartSync.State.REFUSED, MartSync.State.DISABLED)) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    buildJsonObject {
                        put("status", "DOWN")
                        put("pack", packJson(pack, registrySync, martSync))
                        put(
                            "martSync",
                            buildJsonObject {
                                put("state", martSync.state.name)
                                put("detail", martSync.detail)
                            },
                        )
                    },
                )
                return@get
            }
            call.respond(
                buildJsonObject {
                    put("status", "UP")
                    put("pack", packJson(pack, registrySync, martSync))
                },
            )
        }
        get("/status") {
            call.respond(
                buildJsonObject {
                    put("service", "docwh-pipeline")
                    put("path", "pack + processing loop")
                    put("pack", packJson(pack, registrySync, martSync))
                    stageFailure?.let { put("seaweed", buildJsonObject { put("error", it) }) }
                },
            )
        }
        get("/metrics") { call.respondText(meterRegistry.scrape(), ContentType.Text.Plain) }
    }
}

/** The pack has types the warehouse must hold, and the sync that would put them there has stopped without them. */
private fun registryBlocks(
    pack: PackState.Loaded,
    sync: RegistrySync,
): Boolean =
    pack.pack.registry.packTypes
        .isNotEmpty() &&
        sync.state in setOf(RegistrySync.State.REFUSED, RegistrySync.State.DISABLED)

private fun packJson(
    pack: PackState,
    registrySync: RegistrySync?,
    martSync: MartSync?,
): JsonObject =
    buildJsonObject {
        when (pack) {
            PackState.None -> put("state", "none")
            is PackState.Loaded -> {
                put("state", "loaded")
                put("name", pack.pack.name)
                put("version", pack.pack.version)
                put("registry", pack.pack.registry.version)
                putJsonArray("feeds") {
                    pack.pack.feeds.keys
                        .forEach { add(it) }
                }
                put("warnings", pack.pack.warnings.size)
                registrySync?.let {
                    put("warehouseTypes", it.state.name.lowercase())
                    put("warehouseDetail", it.detail)
                }
                martSync?.let {
                    put("warehouseMarts", it.state.name.lowercase())
                    put("warehouseMartsDetail", it.detail)
                }
            }
            is PackState.Refused -> {
                put("state", "refused")
                put("path", pack.path)
                put("slug", pack.refusal.slug)
                pack.refusal.file?.let { put("file", it) }
                put("detail", pack.refusal.detail)
            }
        }
    }
