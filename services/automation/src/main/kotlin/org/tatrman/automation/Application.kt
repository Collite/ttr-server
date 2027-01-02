// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import org.tatrman.automation.api.HealthSources
import org.tatrman.automation.api.ServedBundle
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.DescriptorSources
import org.tatrman.automation.api.DecisionReaders
import org.tatrman.automation.api.bodiesUpTo
import org.tatrman.automation.api.PieceReaders
import org.tatrman.automation.api.RoleGate
import org.tatrman.automation.api.graphRoutes
import org.tatrman.automation.api.approvalRoutes
import org.tatrman.automation.api.ruleTableRoutes
import org.tatrman.automation.api.instanceRoutes
import org.tatrman.automation.api.caseRoutes
import org.tatrman.automation.api.checkRoutes
import org.tatrman.automation.api.descriptorRoutes
import org.tatrman.automation.api.directCallsClosed
import org.tatrman.automation.api.directRoutes
import org.tatrman.automation.api.healthRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.pauseRoutes
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.bundle.launchPreviewEviction
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.ExecutorType
import org.tatrman.automation.bundle.GitBundleSource
import org.tatrman.automation.bundle.GrpcMetadataStatus
import org.tatrman.automation.bundle.HeldFiles
import org.tatrman.automation.bundle.Registry
import org.tatrman.automation.bundle.MetadataHandshake
import org.tatrman.automation.bundle.StudioChangePreviewAuthority
import org.tatrman.automation.bundle.previewCaContext
import org.tatrman.automation.approvals.ApprovalRows
import org.tatrman.automation.approvals.PieceApprovals
import org.tatrman.automation.checks.CasePerformers
import org.tatrman.automation.checks.Checks
import org.tatrman.automation.checks.GoldenScore
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.automation.config.VerdictSink
import org.tatrman.automation.delivery.Callbacks
import org.tatrman.automation.engine.DeploymentDefinitions
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.VerdictTable
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.api.opsRoutes
import org.tatrman.automation.api.runImportRoutes
import org.tatrman.automation.api.followingBundle
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.refusingWhile
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.api.reviewRoutes
import org.tatrman.automation.api.whyRoutes
import org.tatrman.automation.workflow.Admission
import org.tatrman.automation.workflow.AdmissionRefusals
import org.tatrman.automation.workflow.CallDefaults
import org.tatrman.automation.workflow.DecideStep
import org.tatrman.automation.workflow.Decisions
import org.tatrman.automation.workflow.Typist
import org.tatrman.automation.llm.LlmGateway
import org.tatrman.automation.workflow.DirectCalls
import org.tatrman.automation.workflow.Performers
import org.tatrman.automation.workflow.ProcedureCall
import org.tatrman.automation.workflow.QueryCall
import org.tatrman.automation.workflow.ServedAdmission
import org.tatrman.automation.workflow.ServedWorkflows
import org.tatrman.automation.workflow.ServicePerformers
import org.tatrman.automation.workflow.KeptRows
import org.tatrman.automation.workflow.RunCases
import org.tatrman.automation.workflow.Instances
import org.tatrman.automation.workflow.Reviews
import org.tatrman.automation.workflow.WhyNot
import org.tatrman.automation.workflow.WorkflowEngine
import org.tatrman.automation.workflow.WorkflowRuns
import org.tatrman.automation.workflow.Workflows
import org.tatrman.automation.workflow.workflows
import org.tatrman.automation.runner.GrpcQueryRun
import org.tatrman.automation.api.devRoutes
import org.tatrman.automation.api.durableRunRoutes
import org.tatrman.automation.api.queryRoutes
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.ledger.StagingRetention
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.protocol.ProtocolRetention
import org.tatrman.automation.query.IrisGolem
import org.tatrman.automation.query.NoGolem
import org.tatrman.automation.query.QueryLimits
import org.tatrman.automation.query.QueryStep
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.RunStatusReader
import org.tatrman.automation.runner.Upkeep
import org.tatrman.automation.staging.StagingSweeper
import org.tatrman.automation.staging.StagingStores
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.obs.AdHocTelemetry
import org.tatrman.automation.obs.AutomationTelemetry
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import shared.ktor.KtorConfigFactory
import shared.ktor.KtorServerBootstrap
import shared.ktor.installKtorServerBase
import shared.ktor.serveUntilStopped
import shared.libs.db.common.DatabaseConnection
import shared.otel.OtelEndpointConfig
import shared.otel.createOpenTelemetrySdk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import io.ktor.events.EventDefinition
import io.ktor.server.engine.EmbeddedServer
import javax.sql.DataSource

private val log = LoggerFactory.getLogger("org.tatrman.automation.Application")

private const val SERVICE = "automation"
private const val DEFAULT_PORT = 7131

/** How often runs left open, staged outputs and old history are looked at. */
private val UPKEEP_EVERY = Duration.ofSeconds(15)

/** How long the files of a bundle stay after it was last served or used. */
private val BUNDLE_FILES_KEPT = Duration.ofDays(1)

/** For the answers being written when the port closes; the runs have ended by then. */
private const val STOP_GRACE_MILLIS = 1_000L
private const val STOP_TIMEOUT_MILLIS = 5_000L

/** What a stop may take beside the longest step. The chart gives Kubernetes the same. */
private val STOP_BEYOND_THE_STEPS = Duration.ofSeconds(30)

fun main() = serve(ConfigFactory.load())

fun serve(
    config: Config,
    workflowsOf: (Bundles, Performers, Performers) -> Workflows = ::ServedWorkflows,
    admissionOf: (Admission) -> Admission = { it },
) {
    // Ktor's own hook closes the port first. Here it stays open until the steps in flight have ended: a client that still
    // comes is told to go to another replica, and one that waits can read its run.
    System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
    val serverConfig = KtorConfigFactory.fromConfig(config, SERVICE, DEFAULT_PORT)
    var running: Application? = null
    lateinit var server: EmbeddedServer<*, *>
    val stop =
        Once {
            try {
                running?.let { it.monitor.raise(Draining, it) }
            } catch (e: Throwable) {
                log.error("automation: the drain failed; stopping without it", e)
            } finally {
                server.stop(STOP_GRACE_MILLIS, STOP_TIMEOUT_MILLIS)
            }
        }
    val within =
        AutomationConfig
            .load(config)
            .workflow.longestStep
            .plus(STOP_BEYOND_THE_STEPS)
    server =
        KtorServerBootstrap.createServer(serverConfig) {
            EndOfMemory.install(EndOfMemory(within, stop::run))
            EndOfMemory.hearEndedThreads()
            module(config, workflowsOf, admissionOf)
            running = this
        }
    Runtime.getRuntime().addShutdownHook(Thread(stop::run, "stop"))
    server.serveUntilStopped(within = within, beforeTheEnd = { EndOfMemory.ofProcess?.awaitExit() })
}

/**
 * The stop of the process: at a signal and when the memory has run out, whichever comes first. The other waits until it has
 * ended, for the process ends as soon as the hook does.
 */
internal class Once(
    private val stop: () -> Unit,
) {
    private var begun = false

    @Synchronized fun run() {
        if (begun) return
        begun = true
        stop()
    }
}

/** The process stops and HTTP still answers; whoever subscribes returns when its work has ended. */
val Draining = EventDefinition<Application>()

/**
 * The bootstrap (AU-server S0.1): config (fails at load on a missing required key) → OTel → the ledger's
 * database + Flyway ([migrateLedger]) → bearer
 * check (S0.3: every route under `/automation` but `/automation/health` answers 401 without a verified token) →
 * Ktor with the preview runtime and durable readers → the served bundle loaded in the background (S0.2), then
 * polled. Several replicas may serve one ledger.
 * There is no scheduler (D-142): the process engine's timers open runs.
 */
fun Application.module(
    config: Config,
    workflowsOf: (Bundles, Performers, Performers) -> Workflows = ::ServedWorkflows,
    admissionOf: (Admission) -> Admission = { it },
    loaderOf: (AutomationConfig, Clock, List<HeldFiles>) -> BundleLoader = ::bundleLoader,
) {
    val automation = AutomationConfig.load(config)
    val previewAuthority =
        automation.previews.authority?.let { authority ->
            val tokenTls = authority.tokenCaFile?.let { previewCaContext(it, "preview authority tokenCaFile") }
            val authorityTls = authority.caFile?.let { previewCaContext(it, "preview authority caFile") }
            val credential = authority.credential
            val tokenName = "change-preview-authority"
            val serviceTokens =
                ServiceTokens.keycloak(
                    mapOf(tokenName to "${credential.clientId}:${credential.secret}"),
                    authority.tokenUrl,
                    strictEndpoint = true,
                    tlsContext = tokenTls,
                )
            StudioChangePreviewAuthority(
                authority.endpoint,
                authority.repositoryId,
                { serviceTokens.token(tokenName) },
                tlsContext = authorityTls,
            )
        }
    log.info("automation: {}", automation)
    installKtorServerBase(KtorConfigFactory.fromConfig(config, SERVICE, DEFAULT_PORT))

    val openTelemetry =
        createOpenTelemetrySdk(
            OtelEndpointConfig(serviceName = SERVICE, protocol = System.getenv("AUTOMATION_OTEL_PROTOCOL") ?: "grpc"),
            enabled = config.hasPath("telemetry.enabled") && config.getBoolean("telemetry.enabled"),
        )

    val staging = StagingStores.open(automation.staging)
    monitor.subscribe(ApplicationStopped) { staging.close() }

    val db = DatabaseConnection(automation.db).also { it.init() }
    val migrated = migrateLedger(db)
    log.info("automation: ledger migrated ({} migration(s) applied)", migrated)

    val clock = Clock.offset(Clock.systemUTC(), automation.clockSkew)
    // The telemetry first: the ledger and the registry count into it (§10).
    val telemetry = AutomationTelemetry(openTelemetry)
    val ledger =
        Ledger(
            defaultBudget = automation.budgets.batchDefault,
            clock = clock,
            protocolHistory = Duration.ofDays(automation.retention.protocolDays),
            abandoned = telemetry::abandoned,
            terminalRun = telemetry::runEnded,
        )
    val ledgerBundles = LedgerBundles()
    val writerDdl =
        org.tatrman.automation.writer.Ddl.configured(
            db.getDataSource(),
            automation.pgSchemas,
            automation.pgDoorRole,
        )
    lateinit var workflowEngine: WorkflowEngine
    val inEngine = HeldFiles { _, key -> workflowEngine.held(key) }
    val bundles =
        Bundles(
            servedBranch = automation.bundleGit.branch,
            previewsConfig = automation.previews,
            source = GitBundleSource(automation.bundleGit, Path.of(automation.bundleGit.checkoutDir)),
            loader = loaderOf(automation, clock, listOf(ledgerBundles, inEngine)),
            book = ledgerBundles,
            clock = clock,
            refreshed = telemetry::refreshed,
            prepare = writerDdl::refresh,
            deploy = { bundle -> bundle.workflows().forEach(workflowEngine::deploy) },
            previewAuthority = previewAuthority,
            refreshRoles = automation.previews.refreshRoles,
        )
    val pause = Pause(db.getDataSource(), automation.paused)
    val draining = AtomicBoolean()
    val sources = LedgerHealthSources(ledger, pause, bundles, draining::get) { workflowEngine.working() }

    if (automation.auth.audience == null) {
        log.warn(
            "automation: auth.audience is not set — a token the realm issued to ANY client is accepted; " +
                "set it once the realm has this service's client",
        )
    }
    directCallsClosed(automation.auth.audience)?.let { log.warn("automation: {}", it) }
    val callers =
        CallerVerifier(
            JwksBearerVerifier(
                HttpJwksKeySource(automation.auth.jwksUrl),
                issuer = automation.auth.issuer,
                audience = automation.auth.audience,
            ),
        )
    install(Authentication) { AutomationBearerProvider.register(this, callers) }
    val metadataStatus = GrpcMetadataStatus(automation.door.metadataUrl)
    val tokens = ServiceTokens.keycloak(automation.connections, automation.auth.tokenUrl)
    val opened = OpenedDoor(automation, tokens)
    val door = opened.door
    val llm = automation.llm?.let { it to LlmGateway(it) }
    val typist =
        llm?.let { (asks, gateway) ->
            Typist(gateway, asks.callsAtOnce, asks.maxCallsPerStep, automation.calls.defaultRetry)
        }
    val decisions =
        Decisions(
            door,
            automation.query.maxLimit,
            automation.staging.maxOutputBytes,
            automation.workflow.maxHeldBytes(Runtime.getRuntime().maxMemory()),
            typist = typist,
        )
    val performers =
        ServicePerformers(
            QueryCall(
                door,
                automation.door.routes.keys
                    .toSet(),
                staging,
                automation.query.maxLimit,
            ),
            CallDefaults(automation.calls.defaultRetry, automation.workflow.longestStep),
            DecideStep(
                decisions,
                staging,
                automation.workflow.longestStep,
                if (automation.verdictSink == VerdictSink.DIRECT) {
                    null
                } else {
                    VerdictTable(
                        door,
                        db.getDataSource(),
                        automation.door.writeRoutes.keys,
                        automation.query.maxLimit,
                    )
                },
            ),
            ProcedureCall(door, automation.door.procedureRoutes),
            automation.workflow.maxRounds,
            automation.workflow.maxHeldBytes(Runtime.getRuntime().maxMemory()),
            typist,
        )
    val checking =
        CasePerformers(
            staging,
            CallDefaults(automation.calls.defaultRetry, automation.workflow.longestStep),
            automation.checks,
            automation.workflow.maxRounds,
            automation.workflow.maxHeldBytes(Runtime.getRuntime().maxMemory()),
        )
    val workflows = workflowsOf(bundles, performers, checking)
    // It stops the start when the database does not suit it.
    workflowEngine = WorkflowEngine(automation.db, db.getDataSource(), workflows, automation.workflow, pause)
    val callbacks =
        Callbacks(
            db.getDataSource(),
            bundles::clients,
            automation.connections,
            automation.callbacks,
        )
    val callbacksRead = telemetry.callbacks(callbacks::open)
    val checks =
        Checks(
            db.getDataSource(),
            bundles,
            workflowEngine,
            checking,
            automation.checks,
            ledgerBundles,
            llm?.let { (asks, gateway) ->
                GoldenScore(gateway, asks.callsAtOnce, automation.calls.defaultRetry, automation.checks)
            },
            automation.version,
        )
    // Durable readers and descriptors still need dependencies during HTTP drain; close them only afterwards.
    monitor.subscribe(ApplicationStopped) {
        // Before the database goes: a request that still comes is refused, not answered with its failure.
        draining.set(true)
        try {
            opened.close()
        } finally {
            try {
                metadataStatus.close()
            } finally {
                try {
                    workflowEngine.close()
                } finally {
                    db.close()
                }
            }
        }
    }
    refusingWhile(draining::get)
    monitor.subscribe(ApplicationStopping) { draining.set(true) }
    monitor.subscribe(Draining) {
        draining.set(true)
        callbacks.stopTaking()
        // First: a case that it started now would wait for another replica.
        checks.close()
        workflowEngine.drain()
    }
    workflowEngine.start()
    checks.start()
    callbacks.start(this)
    // Before the database closes; the calls under way end first.
    monitor.subscribe(ApplicationStopping) {
        callbacksRead.close()
        checks.close()
        runBlocking(Dispatchers.Default) { callbacks.stop() }
    }
    val served = { bundles.served }
    val admission = admissionOf(ServedAdmission(served, performers, ledgerBundles, callers, bundles::previewAt))
    val workflowRuns =
        WorkflowRuns(
            admission,
            workflowEngine,
            db.getDataSource(),
            automation.workflow.defaultDeadline,
            callers,
            automation.version,
        )
    val directCalls =
        DirectCalls(
            served,
            performers,
            workflowEngine,
            db.getDataSource(),
            automation.workflow.defaultDeadline,
            automation.version,
        )
    val refusals = AdmissionRefusals(db.getDataSource())
    val queryStep =
        QueryStep(
            served,
            door,
            automation.door.irisUrl?.let { IrisGolem(it) } ?: NoGolem,
            ledger,
            tokens,
            automation.door.routes.keys
                .toSet(),
            QueryLimits(
                automation.query.defaultLimit,
                automation.query.maxLimit,
                automation.query.maxTableRows,
                automation.budgets.syncDefault,
            ),
            clock,
            attempts = AdHocTelemetry(telemetry.tracer),
        )
    val sweeper = StagingSweeper(StagingRetention(automation.retention, clock), staging)
    val protocols = ProtocolRetention(db.getDataSource(), clock, automation.retention.protocolDays)
    protocols.begin()
    val protocolsRead = telemetry.protocolsDue(protocols::due)
    val upkeep =
        Upkeep(
            UPKEEP_EVERY,
            mapOf(
                "abandoned runs" to { ledger.abandonExpiredRuns() },
                "waiting runs" to { ledger.failWaitingRuns() },
                "staged outputs" to { sweeper.sweep() },
                "refusal locations" to { ledger.purgeExpiredRefusalLocations() },
                "refused requests" to { protocols.whenItStands(refusals::purge) },
                "runs of checks" to { checks.forget(protocols::whenItStands) },
                "bundle files" to { ledgerBundles.deleteUnusedFiles(clock.instant().minus(BUNDLE_FILES_KEPT)) },
                // The last one: it may take seconds.
                "protocols" to { protocols.pass() },
            ),
        ).start(this)
    // Before the database closes; a pass in hand ends first.
    monitor.subscribe(ApplicationStopping) {
        protocolsRead.close()
        runBlocking(Dispatchers.Default) { upkeep.cancelAndJoin() }
    }

    // One for both routes: what either loads is in the same memory.
    val keptRows = KeptRows(workflowEngine::tryLargePlace)
    val gate = RoleGate(served, callers)
    val decisionReaders = DecisionReaders(automation.ops.roles, gate)

    install(StatusPages) {
        installAutomationErrors()
        installRequestErrors()
    }
    routing {
        healthRoutes(sources)
        authenticate(AUTOMATION_AUTH) {
            bodiesUpTo(automation.maxRequestBytes) { caller, path, code ->
                refusals.record(caller, AdmissionRefusals.Asked(workflow = path), code)
            }
            followingBundle(bundles)
            durableRunRoutes(
                RunStatusReader(ledger),
                ProtocolRecorder(ledger),
                automation.budgets.displayRows,
                automation.ops.roles,
                gate,
            )
            whyRoutes(
                WhyNot(
                    db.getDataSource(),
                    bundles::bundle,
                    decisions,
                    automation.workflow.longestStep,
                    staging,
                    keptRows,
                ),
                ProtocolRecorder(ledger),
                decisionReaders,
            )
            devRoutes(automation.devRoutes, gate, Approver(served, ledgerBundles, clock::instant), served)
            queryRoutes(queryStep, served, ledger, pause::holds)
            requestRoutes(workflowRuns, pause::holds)
            caseRoutes(
                RunCases(db.getDataSource(), staging, automation.staging.maxOutputBytes, keptRows),
                ProtocolRecorder(ledger),
                decisionReaders,
            )
            // Whoever approves has to see what of; of a run only what its own readers may.
            val pieceReaders =
                PieceReaders(
                    bundles,
                    db.getDataSource(),
                    automation.ops.roles + automation.ops.approveRoles,
                    gate,
                    decisionReaders,
                )
            graphRoutes(pieceReaders)
            ruleTableRoutes(pieceReaders)
            instanceRoutes(Instances(db.getDataSource()), automation.ops.roles, gate)
            checkRoutes(
                checks,
                automation.checks.roles,
                automation.checks.roles + automation.ops.approveRoles,
                gate,
            )
            val approvalRows = ApprovalRows(db.getDataSource())
            approvalRoutes(
                PieceApprovals(bundles, ledgerBundles, ledgerBundles, approvalRows, checks, clock::instant),
                approvalRows,
                pieceReaders,
                automation.ops.approveRoles,
                gate,
            )
            directRoutes(directCalls, automation.auth.audience, automation.rawEnabled, pause::holds)
            reviewRoutes(Reviews(db.getDataSource()), automation.ops.reviewRoles, gate)
            pauseRoutes(pause, automation.ops.pauseRoles, gate)
            opsRoutes(automation.ops, gate)
            runImportRoutes(automation.ops, bundles, ledger)
            descriptorRoutes(
                DescriptorSources(
                    bundles = bundles,
                    registry = Registry(ExecutorType.builtin()),
                    approvals = ledgerBundles,
                    tokens = tokens,
                    metadata = MetadataHandshake(metadataStatus, automation.bundleGit.metadataSource),
                    paused = pause::holds,
                    refreshRoles = automation.auth.refreshRoles,
                    defaultDeadline = automation.workflow.defaultDeadline,
                    deploymentDefinitions =
                        automation.engine.url?.let {
                            DeploymentDefinitions(
                                it,
                                automation.engine.ca,
                                automation.engine.timeout,
                            )
                        },
                    previewRefreshRoles = automation.previews.refreshRoles,
                    gate = gate,
                ),
            )
        }
    }

    // The served bundle: at start what the other replicas serve, or the repository's latest commit when there is none (a
    // failure leaves nothing served, the service up); then by the poll, the CI call on merge and the manual POST
    // /refresh (D-74), here or on another replica. No repo configured = nothing is loaded from git.
    if (automation.bundleGit.url != null) {
        launchPreviewEviction(bundles)
        launchPoll(automation.bundleGit.pollSeconds, { bundles.start() }, { bundles.refresh() })
    }
}

private fun bundleLoader(
    automation: AutomationConfig,
    clock: Clock,
    held: List<HeldFiles>,
) = BundleLoader(
    AuthorMap(automation.auth.authorMap),
    clock,
    automation.workflow.longestStep,
    held,
    automation.callbacks.credentials,
)

/**
 * Flyway over schema `automation` (its history table lives there too); answers how many migrations ran.
 *
 * Replicas start together, and Flyway lets one of them migrate at a time. Its lock belongs to the session here, not to
 * a transaction as by default. In one long transaction under the pool's REPEATABLE READ, the replica that waits would go
 * on seeing the database as it was at its first try, and would run the other's migrations once more. With this lock
 * Flyway also needs only one connection, and commits a migration together with its row in the history.
 */
fun migrateLedger(db: DatabaseConnection): Int = migrateLedger(db.getDataSource())

fun migrateLedger(dataSource: DataSource): Int =
    Flyway
        .configure()
        .dataSource(dataSource)
        .schemas("automation")
        .configuration(mapOf("flyway.postgresql.transactional.lock" to "false"))
        .load()
        .migrate()
        .migrationsExecuted

/** The start load, and then the poll [every] so many seconds; none when that is not above zero. */
internal fun CoroutineScope.launchPoll(
    every: Long,
    start: suspend () -> Unit,
    refresh: suspend () -> Unit,
    wait: suspend (Long) -> Unit = ::rest,
) = launch(Dispatchers.IO) {
    onePass { refreshQuietly(start) }
    while (isActive && every > 0) {
        pause(every * 1000, wait)
        onePass { refreshQuietly(refresh) }
    }
}

/**
 * The start load and the poll: a failed refresh is logged, never thrown — an exception escaping here would end the
 * poll loop for the life of the pod. [Bundles] has already marked a served-branch failure for health.
 */
internal suspend fun refreshQuietly(refresh: suspend () -> Unit) {
    try {
        refresh()
    } catch (e: AutomationException) {
        EndOfMemory.tell(e)
        log.warn("automation: refresh — {} {}", e.code.code, e.message)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        EndOfMemory.tell(e)
        // An Error too: it would end the poll. There may be no memory to report it, and what the report ends with, which can
        // be this same error, is let go.
        try {
            log.error("automation: refresh failed; the poll goes on{}", e.databaseError(), e)
        } catch (_: Throwable) {
            // Not runCatching: it needs memory itself, for its result.
        }
    }
}

/** The health report's reads, over the ledger and the bundle registry. */
private class LedgerHealthSources(
    private val ledger: Ledger,
    private val pause: Pause,
    private val bundles: Bundles,
    private val stopping: () -> Boolean,
    private val engineWorks: () -> Boolean,
) : HealthSources {
    override fun draining(): Boolean = stopping()

    override fun dbReachable(): Boolean = ledger.ping()

    override fun working(): Boolean = engineWorks()

    override fun abandoned(): Long = ledger.countAbandoned()

    override fun follow() = bundles.follow()

    override fun served(): ServedBundle? =
        bundles.served?.let {
            ServedBundle(it.id, it.commit, it.modelFp, it.loadedAt.toString())
        }

    override fun refreshFailed(): Boolean = bundles.refreshFailed

    override fun paused(): Boolean = pause.holds()

    override fun pausedByInstallation(): Boolean = pause.static
}

internal fun queryRun(automation: AutomationConfig) = GrpcQueryRun(automation.door.queryUrl, automation.maxMessageBytes)

/** The door as the configuration has it, with the two connections it opens to `query`. */
internal class OpenedDoor(
    automation: AutomationConfig,
    tokens: ServiceTokens,
) : AutoCloseable {
    private val writes = queryRun(automation)
    private val reads = queryRun(automation)

    val door =
        QueryDoor(
            writes,
            automation.door.routes.toMap(),
            tokens,
            automation.door.writeRoutes,
            automation.door.procedureRoutes,
            reads,
        )

    override fun close() {
        try {
            writes.close()
        } finally {
            reads.close()
        }
    }
}
