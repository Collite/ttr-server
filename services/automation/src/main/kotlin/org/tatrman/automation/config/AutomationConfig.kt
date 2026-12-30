// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.config

import com.typesafe.config.Config
import com.typesafe.config.ConfigValueFactory
import org.tatrman.automation.identity.ClientCredential
import org.tatrman.automation.llm.LlmConfig
import org.tatrman.automation.runner.ProcedureRoute
import java.net.URI
import java.time.Duration

data class DoorConfig(
    val queryUrl: String,
    val metadataUrl: String,
    val sidecarUrl: String?,
    /** Exact logical world/storage → Query world (also configured in Query's QUERY_WORLDS). */
    val routes: Map<String, String> = emptyMap(),
    /**
     * AUTOMATION_DOOR_WRITE_ROUTES (amendment 2026-11-03): `world/storage` → the Query world alias the writer's
     * `row_writes` go to. Never falls back to [routes] or a default: an unrouted storage fails `storage-unmapped`.
     */
    val writeRoutes: Map<String, String> = emptyMap(),
    /**
     * AUTOMATION_DOOR_PROCEDURE_ROUTES: `world/connection` of the model → where its procedures are called. Never falls
     * back to [routes] or [writeRoutes]: a call without an entry is not made.
     */
    val procedureRoutes: Map<String, ProcedureRoute> = emptyMap(),
    /** S3.1 (D-169): iris-bff, for `POST /automation/query`'s Golem lane; unset = that lane answers `502 golem-unavailable`. */
    val irisUrl: String? = null,
)

/** The calls of a workflow's steps. */
data class CallsConfig(
    /** How often a read, or a write with a key, may be sent when neither its step nor its operation says. */
    val defaultRetry: Int = 3,
) {
    init {
        require(defaultRetry > 0) { "automation.calls.defaultRetry must be positive" }
    }
}

/** The results that clients are sent. */
data class CallbacksConfig(
    /** How long after a run's end its result is still tried. */
    val window: Duration = Duration.ofHours(24),
    /**
     * The credentials that may leave the service with a callback, as `TTR_CONN_<NAME>`. The model names both the address and
     * the credential, so the installation says which of its own may be sent.
     */
    val credentials: Set<String> = emptySet(),
) {
    init {
        require(window in Duration.ofHours(1)..Duration.ofHours(MAX_HOURS)) {
            "automation.callbacks.windowHours must be from 1 to $MAX_HOURS"
        }
    }

    private companion object {
        const val MAX_HOURS = 720L
    }
}

/** Where the verdicts of a workflow's decisions are written. */
enum class VerdictSink {
    /** Into the model's verdict tables, through `query`. */
    DOOR,

    /** Into the service's own ledger. */
    DIRECT,
    ;

    internal companion object {
        fun of(text: String): VerdictSink =
            entries.firstOrNull { it.name.lowercase() == text }
                ?: throw IllegalArgumentException("automation.verdicts.sink must be door or direct, not $text")
    }
}

/** S3.1 `POST /automation/query`: the row limit (default, ceiling) and `table`'s `max_table_rows`. */
data class QueryConfig(
    val defaultLimit: Int = 1000,
    val maxLimit: Int = 10_000,
    val maxTableRows: Int = 500,
)

/**
 * Bearer verification and the identities' token exchange (§7). [tokenUrl] defaults to the JWKS URL's
 * sibling — Keycloak serves `…/protocol/openid-connect/certs` and `…/token` side by side. [authorMap] is
 * `AUTOMATION_AUTHOR_MAP` parsed: commit author (e-mail or name) → principal. [refreshRoles] are the realm roles
 * that may refresh the served bundle with `POST /automation/refresh` (the CI's service principal and operators:
 * `role.ops`, S4.3).
 */
data class AuthConfig(
    val jwksUrl: String,
    val issuer: String,
    val audience: String?,
    val tokenUrl: String,
    val authorMap: Map<String, String>,
    val refreshRoles: Set<String> = setOf(DEFAULT_REFRESH_ROLE),
) {
    companion object {
        const val DEFAULT_REFRESH_ROLE = "ops"
    }
}

/**
 * The automation repo (§8): [path] = where `model/` and `automation/` sit in the work tree; [pollSeconds] = the
 * refresh poll (0 = off; the CI call and the manual `POST /refresh` remain); [checkoutDir] = the clones' root;
 * [metadataSource] = the Metadata source id serving this repo's model, for the drift handshake (unset = any source).
 */
data class BundleGitConfig(
    val url: String?,
    val branch: String,
    val path: String,
    val token: String?,
    val pollSeconds: Long = 0,
    val checkoutDir: String = "/tmp/automation-bundles",
    val metadataSource: String? = null,
)

/** [refreshRoles]: the realm roles that may refresh a preview; by default those of [AuthConfig]. */
data class PreviewsConfig(
    val allowedBranches: List<String>,
    val idleEvictHours: Long,
    val authority: ChangePreviewAuthorityConfig? = null,
    val max: Int = 16,
    val refreshRoles: Set<String> = setOf(AuthConfig.DEFAULT_REFRESH_ROLE),
) {
    init {
        require(max > 0) { "automation.bundle.previews.max must be positive" }
    }
}

data class ChangePreviewAuthorityConfig(
    val endpoint: URI,
    val repositoryId: String,
    val credential: ClientCredential,
    val tokenUrl: String,
    val caFile: String? = null,
    val tokenCaFile: String? = null,
) {
    companion object {
        fun load(
            origin: String?,
            repositoryId: String?,
            credential: String?,
            tokenUrl: String?,
            caFile: String? = null,
            tokenCaFile: String? = null,
        ): ChangePreviewAuthorityConfig? {
            if (
                origin == null &&
                repositoryId == null &&
                credential == null &&
                tokenUrl == null &&
                caFile == null &&
                tokenCaFile == null
            ) {
                return null
            }
            val url = requireNotNull(origin?.let { URI.create(it) }) { "preview authority URL is required" }
            require(
                url.scheme in setOf("http", "https") &&
                    url.host != null &&
                    url.userInfo == null &&
                    url.query == null &&
                    url.fragment == null &&
                    url.path in setOf("", "/"),
            ) { "preview authority URL must be a service origin" }
            require(caFile == null || (caFile.isNotBlank() && url.scheme == "https")) {
                "preview authority caFile requires a nonblank path and an HTTPS origin"
            }
            require(tokenCaFile == null || tokenCaFile.isNotBlank()) {
                "preview authority tokenCaFile requires a nonblank path"
            }
            require(repositoryId != null && repositoryId.matches(Regex("[1-9][0-9]*"))) {
                "preview authority repositoryId must be a positive decimal repository ID"
            }
            val client =
                requireNotNull(credential?.let { ClientCredential.parse(it) }) {
                    "preview authority requires a dedicated client credential"
                }
            val tokenEndpoint = tokenUrl?.let { runCatching { URI(it) }.getOrNull() }
            require(
                tokenEndpoint != null &&
                    tokenEndpoint.scheme.equals("https", ignoreCase = true) &&
                    tokenEndpoint.host != null &&
                    tokenEndpoint.rawUserInfo == null &&
                    (tokenEndpoint.port == -1 || tokenEndpoint.port in 1..65535) &&
                    tokenEndpoint.rawPath.length > 1 &&
                    tokenEndpoint.rawQuery == null &&
                    tokenEndpoint.rawFragment == null,
            ) {
                "automation.bundle.previews.authority.tokenUrl must be an HTTPS endpoint with a path and no user info, query or fragment"
            }
            return ChangePreviewAuthorityConfig(
                url.resolve("/internal/change-preview/authorize"),
                repositoryId,
                client,
                tokenEndpoint.toString(),
                caFile,
                tokenCaFile,
            )
        }
    }
}

/** Raw immutable staging; credentials stay in the Redis URL or the AWS provider chain. */
data class StagingConfig(
    val kind: String,
    val path: String?,
    val url: String?,
    val bucket: String? = null,
    val prefix: String = "automation/staging",
    val region: String = "us-east-1",
    val anonymous: Boolean = false,
    /** What is written to `redis` goes by itself after this time, when the service's own clean-up did not come to it. */
    val expiryHours: Long = 72,
    /** The largest output a step may stage, in any kind of store. */
    val maxOutputBytes: Long = 16L * 1024 * 1024,
) {
    init {
        require(
            kind in setOf("local", "redis", "seaweed"),
        ) { "automation.staging.kind must be local, redis or seaweed" }
        require(prefix.split('/').all { it.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*")) && it != ".." }) {
            "automation.staging.prefix must be a nonempty relative namespace"
        }
        require(expiryHours > 0) { "automation.staging.expiryHours must be positive" }
        require(maxOutputBytes > 0) { "automation.staging.maxOutputBytes must be positive" }
        if (kind == "local") {
            require(!path.isNullOrBlank()) { "automation.staging.path is required for local storage" }
        } else {
            val uri = runCatching { java.net.URI(requireNotNull(url)) }.getOrNull()
            require(
                uri != null &&
                    uri.host != null &&
                    uri.fragment == null &&
                    uri.query == null &&
                    (uri.port == -1 || uri.port in 1..65535),
            ) { "invalid automation.staging.url" }
            if (kind == "redis") {
                require(
                    uri.scheme in setOf("redis", "rediss") &&
                        uri.path.orEmpty().matches(Regex("(/[0-9]+)?")),
                ) {
                    "automation.staging.url must be a redis/rediss URL with an optional database number"
                }
            } else {
                require(
                    uri.scheme in
                        setOf(
                            "http",
                            "https",
                        ) &&
                        uri.userInfo == null &&
                        uri.path.orEmpty() in setOf("", "/"),
                ) {
                    "automation.staging.url must be an HTTP(S) S3 endpoint without credentials or a path"
                }
                require(
                    bucket != null && bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) && ".." !in bucket,
                ) {
                    "automation.staging.bucket is required for seaweed storage"
                }
                require(region.matches(Regex("[a-z0-9-]+"))) { "invalid automation.staging.region" }
            }
        }
    }

    // Redis URLs may contain credentials. Never include the URL in bootstrap diagnostics.
    override fun toString(): String =
        "StagingConfig(kind=$kind, path=$path, url=${if (url == null) null else "<configured>"}, " +
            "bucket=$bucket, prefix=$prefix, region=$region, anonymous=$anonymous, " +
            "expiryHours=$expiryHours, maxOutputBytes=$maxOutputBytes)"
}

/**
 * S3.2 (contracts §8, `automation.engine.*`): the process engine's REST base (`…/engine-rest`) for the answer-run
 * check (D-159, `GET /history/task`), an optional PEM CA bundle that signs its TLS certificate, and the Keycloak
 * client the engine calls as (D-150) — the principal whose `run_as: caller` opens are `403 identity · token-exchange`.
 * No [url] = an answer open cannot be verified and answers `503 engine-unreachable`.
 */
data class EngineConfig(
    val url: String? = null,
    val ca: String? = null,
    val clientId: String = "process-engine",
    val timeout: Duration = Duration.ofSeconds(5),
)

/**
 * The embedded workflow engine (`automation.engine.*`, beside the outside engine's keys) and the request API. [replica]
 * owns the locks of the jobs this process runs: the pod's name, unique among the live replicas.
 */
data class WorkflowConfig(
    val replica: String,
    val threads: Int = 10,
    /** Threads beside [threads] that keep the runs' deadlines; 0 turns them off, for specs only. */
    val deadlineThreads: Int = 2,
    val deadlineEvery: Duration = Duration.ofMillis(500),
    val lockTime: Duration = Duration.ofSeconds(30),
    val lockRenew: Duration = Duration.ofSeconds(10),
    val acquireWait: Duration = Duration.ofSeconds(1),
    val acquireMaxWait: Duration = Duration.ofSeconds(5),
    val defaultDeadline: Duration = Duration.ofMinutes(2),
    /** The longest a step's call may take. What waits for steps, or must outlast one, is reckoned from it. */
    val longestStep: Duration = Duration.ofSeconds(120),
    /** How long the database may leave a statement without an answer before its connection is given up as dead. */
    val databaseSilence: Duration = longestStep.plusSeconds(30),
    /** A decision whose parts hold at most so many bytes together in the heap is small, and is made beside any other. */
    val smallBytes: Long = 2L shl 20,
    /** What the parts of one decision may hold in the heap, in percent of the largest heap. More fails the step. */
    val maxHeldShare: Int = 55,
) {
    /** What the parts of one decision may hold, of a largest heap of [heap] bytes. */
    fun maxHeldBytes(heap: Long): Long = heap / 100 * maxHeldShare

    init {
        require(smallBytes >= 0) { "automation.decide.smallBytes must not be negative" }
        require(maxHeldShare in 1..100) { "automation.decide.maxHeldShare is a percentage from 1 to 100" }
        require(longestStep > Duration.ZERO) { "automation.engine.longestStepSeconds must be positive" }
        require(databaseSilence >= Duration.ofSeconds(1)) { "a database may be silent for a second at least" }
        require(replica.isNotBlank()) { "automation.engine.replica must not be blank" }
        require(threads in 1..256) { "automation.engine.threads must be in 1..256" }
        require(deadlineThreads in 0..16) { "automation.engine.deadlineThreads must be in 0..16" }
        require(deadlineEvery > Duration.ZERO) { "automation.engine.deadlineEveryMs must be positive" }
        require(lockRenew > Duration.ZERO && lockRenew < lockTime) {
            "automation.engine.lockRenewSeconds must be positive and below lockSeconds"
        }
        require(acquireWait > Duration.ZERO && acquireWait <= acquireMaxWait) {
            "automation.engine.acquireWaitMs must be positive and at most acquireMaxWaitMs"
        }
        require(defaultDeadline > Duration.ZERO) { "automation.requests.defaultDeadline must be positive" }
    }

    internal companion object {
        /** An absent key takes the default above. */
        fun load(c: Config): WorkflowConfig {
            val d = WorkflowConfig(replicaName(c))

            fun long(
                path: String,
                default: Long,
            ) = if (c.hasPath(path)) c.getLong(path) else default
            return WorkflowConfig(
                replica = d.replica,
                threads = if (c.hasPath("engine.threads")) c.getInt("engine.threads") else d.threads,
                deadlineThreads =
                    if (c.hasPath("engine.deadlineThreads")) c.getInt("engine.deadlineThreads") else d.deadlineThreads,
                deadlineEvery = Duration.ofMillis(long("engine.deadlineEveryMs", d.deadlineEvery.toMillis())),
                lockTime = Duration.ofSeconds(long("engine.lockSeconds", d.lockTime.seconds)),
                lockRenew = Duration.ofSeconds(long("engine.lockRenewSeconds", d.lockRenew.seconds)),
                acquireWait = Duration.ofMillis(long("engine.acquireWaitMs", d.acquireWait.toMillis())),
                acquireMaxWait = Duration.ofMillis(long("engine.acquireMaxWaitMs", d.acquireMaxWait.toMillis())),
                defaultDeadline =
                    if (c.hasPath("requests.defaultDeadline")) {
                        c.getDuration("requests.defaultDeadline")
                    } else {
                        d.defaultDeadline
                    },
                longestStep = Duration.ofSeconds(long("engine.longestStepSeconds", d.longestStep.seconds)),
                smallBytes = long("decide.smallBytes", d.smallBytes),
                maxHeldShare = long("decide.maxHeldShare", d.maxHeldShare.toLong()).toInt(),
            )
        }

        private fun replicaName(c: Config): String =
            (if (c.hasPath("engine.replica")) c.getString("engine.replica") else "").ifBlank {
                java.net.InetAddress
                    .getLocalHost()
                    .hostName
            }
    }
}

/**
 * The keys of the service's own pool with what ends a connection that died without a word: on this side a statement that
 * waits longer than [WorkflowConfig.databaseSilence], on the database's side a transaction as long idle, whose locks
 * would otherwise stand for hours. The ledger's transactions wait for nothing but the database.
 */
fun Config.boundedBy(workflow: WorkflowConfig): Config {
    val seconds = ConfigValueFactory.fromAnyRef(workflow.databaseSilence.seconds)
    return withValue("socketTimeoutSeconds", seconds).withValue("idleInTransactionSeconds", seconds)
}

data class RetentionConfig(
    val stagingHours: Long,
    val graceHours: Long,
    val protocolDays: Long,
) {
    init {
        require(protocolDays in 1L..36_500L) { "automation.retention.protocolDays must be in 1..36500" }
    }
}

data class BudgetsConfig(
    val syncDefault: Duration,
    val batchDefault: Duration,
    val displayRows: Int,
    val detailLimit: Int,
)

data class OpsConfig(
    val roles: Set<String> = emptySet(),
    val readerSubjects: Set<String> = emptySet(),
    val importDeployments: Map<String, Set<String>> = emptyMap(),
    /** Who may pause the service by the route; nobody when it is empty. */
    val pauseRoles: Set<String> = emptySet(),
) {
    init {
        require((roles + readerSubjects + importDeployments.keys).all { it.isNotBlank() && it == it.trim() }) {
            "automation.ops roles and subjects must be nonblank and trimmed"
        }
        require(
            importDeployments.values.all { names ->
                names.isNotEmpty() &&
                    names.all { it.isNotBlank() && it == it.trim() }
            },
        ) {
            "automation.ops.importDeployments must map each subject to nonblank deployment names"
        }
    }

    internal companion object {
        fun load(c: Config): OpsConfig {
            if (!c.hasPath("ops")) return OpsConfig()
            val ops = c.getConfig("ops")
            val imports = ops.getConfig("importDeployments")
            return OpsConfig(
                ops.getStringList("roles").toSet(),
                ops.getStringList("readerSubjects").toSet(),
                imports.root().keys.associateWith {
                    imports
                        .getStringList(
                            com.typesafe.config.ConfigUtil
                                .joinPath(it),
                        ).toSet()
                },
                if (ops.hasPath("pauseRoles")) AutomationConfig.names(ops.getString("pauseRoles")) else emptySet(),
            )
        }
    }
}

/**
 * The service's configuration (AU contracts §8), typed from `automation.*` of HOCON. [load] fails on the first
 * read when a required key is missing — `db.host`, `door.queryUrl`, `door.metadataUrl`, `auth.jwksUrl`,
 * `auth.issuer` — and
 * names every missing key at once, so a misconfigured pod dies at start with the whole list, not one key per
 * restart. [db] stays a raw [Config]: it is `DatabaseConnection`'s shape (type/host/port/database/user/password).
 *
 * [connections] are the named identities' and connectors' credentials (`automation.connections.<NAME>`, the
 * `TTR_CONN_<NAME>` env) — values never logged.
 */
data class AutomationConfig(
    val db: Config,
    val door: DoorConfig,
    val auth: AuthConfig,
    val bundleGit: BundleGitConfig,
    val previews: PreviewsConfig,
    val staging: StagingConfig,
    val retention: RetentionConfig,
    val budgets: BudgetsConfig,
    val paused: Boolean,
    val policiesFragment: String?,
    val clockSkew: Duration,
    val connections: Map<String, String>,
    val pgDoorRole: String? = null,
    /** Explicit logical world → physical schema on the service-owned automation database. */
    val pgSchemas: Map<String, String> = emptyMap(),
    /**
     * S2.9a (D-249): logical world → the zone an `expect` row's `due` date is computed in (`as_of`'s local date plus
     * the duration). An unmapped world is UTC.
     */
    val worldZones: Map<String, java.time.ZoneId> = emptyMap(),
    /**
     * `AUTOMATION_DEV_ROUTES`: mounts `POST /automation/dev/approvals`, default off. It still requires `role.ops`.
     */
    val devRoutes: Boolean = false,
    val query: QueryConfig = QueryConfig(),
    val engine: EngineConfig = EngineConfig(),
    val ops: OpsConfig = OpsConfig(),
    val workflow: WorkflowConfig = WorkflowConfig(replica = "automation"),
    val calls: CallsConfig = CallsConfig(),
    val callbacks: CallbacksConfig = CallbacksConfig(),
    val verdictSink: VerdictSink = VerdictSink.DOOR,
    /** Whether a procedure that no model names can be called. */
    val rawEnabled: Boolean = true,
    /** Null where no gateway is set up: no recipe can ask an LLM. */
    val llm: LlmConfig? = null,
    /** The release this process is of, as its image names it. */
    val version: String = "dev",
    /** How many processes serve this ledger together. The chart sets it; a process cannot count the others. */
    val replicas: Int = 1,
    /** `grpc.max-message-size-bytes`: the largest message taken from `query`, and the largest sent to it. */
    val maxMessageBytes: Int = 33_554_432,
) {
    init {
        require(maxMessageBytes > 0) { "$MAX_MESSAGE_SIZE must be positive" }
        require(replicas > 0) { "automation.replicas must be positive" }
        require(replicas == 1 || staging.kind != "local") {
            "automation.staging.kind = local keeps a run's rows in one replica's own directory; with " +
                "automation.replicas = $replicas it must be redis or seaweed"
        }
        require(staging.kind != "redis" || staging.expiryHours > retention.stagingHours) {
            "automation.staging.expiryHours (${staging.expiryHours}) must be longer than " +
                "automation.retention.stagingHours (${retention.stagingHours})"
        }
        require(auth.audience != null || ops == OpsConfig()) { "automation.ops requires automation.auth.audience" }
    }

    companion object {
        const val ROOT = "automation"

        /** Beside [ROOT], under the name that the other services have it. */
        const val MAX_MESSAGE_SIZE = "grpc.max-message-size-bytes"
        val REQUIRED = listOf("db.host", "door.queryUrl", "door.metadataUrl", "auth.jwksUrl", "auth.issuer")
        const val CONNECTION_ENV_PREFIX = "TTR_CONN_"

        fun load(
            root: Config,
            env: Map<String, String> = System.getenv(),
        ): AutomationConfig {
            val c = root.getConfig(ROOT)
            val missing = REQUIRED.filter { !c.hasPath(it) || c.getString(it).isBlank() }
            require(missing.isEmpty()) {
                "automation config: missing required keys ${missing.joinToString { "$ROOT.$it" }}"
            }
            return AutomationConfig(
                db = c.getConfig("db").boundedBy(WorkflowConfig.load(c)),
                door =
                    DoorConfig(
                        queryUrl = c.getString("door.queryUrl"),
                        metadataUrl = c.getString("door.metadataUrl"),
                        sidecarUrl = c.optString("door.sidecarUrl"),
                        routes = doorRoutes(c.optString("door.routes")),
                        writeRoutes =
                            doorRoutes(
                                env["AUTOMATION_DOOR_WRITE_ROUTES"]?.ifBlank { null } ?: c.optString(
                                    "door.writeRoutes",
                                ),
                            ),
                        procedureRoutes =
                            procedureRoutes(
                                env["AUTOMATION_DOOR_PROCEDURE_ROUTES"]?.ifBlank { null } ?: c.optString(
                                    "door.procedureRoutes",
                                ),
                            ),
                        irisUrl = env["AUTOMATION_DOOR_IRIS_URL"]?.ifBlank { null } ?: c.optString("door.irisUrl"),
                    ),
                auth =
                    AuthConfig(
                        jwksUrl = c.getString("auth.jwksUrl"),
                        issuer = c.getString("auth.issuer"),
                        audience = c.optString("auth.audience"),
                        tokenUrl = c.optString("auth.tokenUrl") ?: siblingTokenUrl(c.getString("auth.jwksUrl")),
                        authorMap = authorMap(c.optString("auth.authorMap")),
                        refreshRoles = refreshRoles(c.optString("auth.refreshRoles")),
                    ),
                bundleGit =
                    BundleGitConfig(
                        url = c.optString("bundle.git.url"),
                        branch = c.getString("bundle.git.branch"),
                        path = c.getString("bundle.git.path"),
                        token = c.optString("bundle.git.token"),
                        pollSeconds =
                            if (c.hasPath(
                                    "bundle.git.pollSeconds",
                                )
                            ) {
                                c.getLong("bundle.git.pollSeconds")
                            } else {
                                0
                            },
                        checkoutDir = c.optString("bundle.git.checkoutDir") ?: "/tmp/automation-bundles",
                        metadataSource = c.optString("bundle.metadataSource"),
                    ),
                previews =
                    PreviewsConfig(
                        allowedBranches = c.getStringList("bundle.previews.allowedBranches"),
                        idleEvictHours = c.getLong("bundle.previews.idleEvictHours"),
                        max = c.getInt("bundle.previews.max"),
                        authority =
                            ChangePreviewAuthorityConfig.load(
                                c.optString("bundle.previews.authority.url"),
                                c.optString("bundle.previews.authority.repositoryId"),
                                c.optString("bundle.previews.authority.credential"),
                                c.optString("bundle.previews.authority.tokenUrl"),
                                c.stringOrNull("bundle.previews.authority.caFile"),
                                c.stringOrNull("bundle.previews.authority.tokenCaFile"),
                            ),
                        refreshRoles =
                            names(c.optString("previews.refreshRoles").orEmpty())
                                .ifEmpty { refreshRoles(c.optString("auth.refreshRoles")) },
                    ),
                staging =
                    StagingConfig(
                        kind = c.getString("staging.kind"),
                        path = c.optString("staging.path"),
                        url = c.optString("staging.url"),
                        bucket = c.optString("staging.bucket"),
                        prefix = c.optString("staging.prefix") ?: "automation/staging",
                        region = c.optString("staging.region") ?: "us-east-1",
                        anonymous = c.hasPath("staging.anonymous") && c.getBoolean("staging.anonymous"),
                        expiryHours = c.getLong("staging.expiryHours"),
                        maxOutputBytes = c.getLong("staging.maxOutputBytes"),
                    ),
                retention =
                    RetentionConfig(
                        stagingHours = c.getLong("retention.stagingHours"),
                        graceHours = c.getLong("retention.graceHours"),
                        protocolDays = c.getLong("retention.protocolDays"),
                    ),
                budgets =
                    BudgetsConfig(
                        syncDefault = c.getDuration("budgets.syncDefault"),
                        batchDefault = c.getDuration("budgets.batchDefault"),
                        displayRows = c.getInt("budgets.displayRows"),
                        detailLimit = c.getInt("budgets.detailLimit"),
                    ),
                paused = c.getBoolean("paused"),
                policiesFragment = c.optString("policies.fragment"),
                clockSkew = if (c.hasPath("clock.skew")) c.getDuration("clock.skew") else Duration.ZERO,
                connections = connections(c, env),
                pgDoorRole = env["AUTOMATION_PG_DOOR_ROLE"]?.ifBlank { null } ?: c.optString("pgDoorRole"),
                pgSchemas = pgSchemas(env["AUTOMATION_PG_SCHEMAS"] ?: c.optString("pgSchemas")),
                worldZones = worldZones(env["AUTOMATION_WORLD_ZONES"] ?: c.optString("worldZones")),
                devRoutes = c.hasPath("devRoutes") && c.getBoolean("devRoutes"),
                verdictSink =
                    if (c.hasPath("verdicts.sink")) VerdictSink.of(c.getString("verdicts.sink")) else VerdictSink.DOOR,
                rawEnabled = !c.hasPath("raw.enabled") || c.getBoolean("raw.enabled"),
                llm =
                    LlmConfig.of(
                        c.optString("llm.gatewayUrl"),
                        c.optString("llm.gatewayKey"),
                        c.optString("llm.costCenter"),
                        c.optString("llm.completionsPath"),
                        if (c.hasPath("llm.callsAtOnce")) c.getInt("llm.callsAtOnce") else 4,
                        if (c.hasPath("llm.maxCallsPerStep")) c.getInt("llm.maxCallsPerStep") else 500,
                    ),
                version = if (c.hasPath("version")) c.getString("version") else "dev",
                calls = CallsConfig(if (c.hasPath("calls.defaultRetry")) c.getInt("calls.defaultRetry") else 3),
                callbacks =
                    CallbacksConfig(
                        Duration.ofHours(
                            if (c.hasPath("callbacks.windowHours")) c.getLong("callbacks.windowHours") else 24,
                        ),
                        // With or without the prefix: the chart's `credentials` name them without.
                        names(c.optString("callbacks.credentials").orEmpty())
                            .map { CONNECTION_ENV_PREFIX + it.removePrefix(CONNECTION_ENV_PREFIX) }
                            .toSet(),
                    ),
                query =
                    QueryConfig(
                        defaultLimit = if (c.hasPath("query.defaultLimit")) c.getInt("query.defaultLimit") else 1000,
                        maxLimit = if (c.hasPath("query.maxLimit")) c.getInt("query.maxLimit") else 10_000,
                        maxTableRows = if (c.hasPath("query.maxTableRows")) c.getInt("query.maxTableRows") else 500,
                    ).also {
                        require(
                            it.defaultLimit in 1..it.maxLimit && it.maxTableRows > 0,
                        ) { "automation config: invalid query limits" }
                    },
                engine =
                    EngineConfig(
                        url = env["AUTOMATION_ENGINE_URL"]?.ifBlank { null } ?: c.optString("engine.url"),
                        ca = env["AUTOMATION_ENGINE_CA"]?.ifBlank { null } ?: c.optString("engine.ca"),
                        clientId =
                            env["AUTOMATION_ENGINE_CLIENT_ID"]?.ifBlank { null } ?: c.optString("engine.clientId")
                                ?: "process-engine",
                        timeout =
                            if (c.hasPath(
                                    "engine.timeout",
                                )
                            ) {
                                c.getDuration("engine.timeout")
                            } else {
                                Duration.ofSeconds(5)
                            },
                    ).also {
                        require(
                            !it.timeout.isNegative && !it.timeout.isZero,
                        ) { "automation config: invalid engine.timeout" }
                    },
                ops = OpsConfig.load(c),
                workflow = WorkflowConfig.load(c),
                replicas = if (c.hasPath("replicas")) c.getInt("replicas") else 1,
                maxMessageBytes = if (root.hasPath(MAX_MESSAGE_SIZE)) root.getInt(MAX_MESSAGE_SIZE) else 33_554_432,
            )
        }

        /** Explicit aliases only; duplicate keys must not silently redirect a storage to another database. */
        internal fun doorRoutes(raw: String?): Map<String, String> {
            val routes = linkedMapOf<String, String>()
            val name = Regex("[A-Za-z_][A-Za-z_0-9.-]*")
            raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { pair ->
                val parts = pair.split('=')
                require(parts.size == 2) { "automation.door.routes requires world/storage=query-world pairs" }
                val key = parts[0].trim()
                val alias = parts[1].trim()
                val path = key.split('/')
                require(path.size == 2 && path.all { name.matches(it) } && name.matches(alias)) {
                    "automation.door.routes requires world/storage=query-world pairs"
                }
                require(key !in routes) { "automation.door.routes repeats $key" }
                routes[key] = alias
            }
            return routes
        }

        internal fun procedureRoutes(raw: String?): Map<String, ProcedureRoute> {
            val routes = linkedMapOf<String, ProcedureRoute>()
            val name = "[A-Za-z_0-9][A-Za-z_0-9.-]*"
            val shape = Regex("($name/$name)\\s*=\\s*($name)/($name)")
            for (entry in raw
                .orEmpty()
                .split(',')
                .map(String::trim)
                .filter(String::isNotEmpty)) {
                val (key, world, connection) =
                    requireNotNull(shape.matchEntire(entry)) {
                        "automation.door.procedureRoutes requires world/connection=query-world/connection-id entries"
                    }.destructured
                require(routes.put(key, ProcedureRoute(world, connection)) == null) {
                    "automation.door.procedureRoutes repeats $key"
                }
            }
            return routes
        }

        internal fun pgSchemas(raw: String?): Map<String, String> {
            val result = linkedMapOf<String, String>()
            val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")
            for (pair in raw
                .orEmpty()
                .split(',')
                .map(String::trim)
                .filter(String::isNotEmpty)) {
                val parts = pair.split('=').map(String::trim)
                require(parts.size == 2 && parts.all { identifier.matches(it) && it.length <= 63 }) {
                    "automation.pgSchemas requires world=schema pairs"
                }
                val (world, schema) = parts
                require(world !in result) { "automation.pgSchemas repeats world $world" }
                require(schema !in result.values) { "automation.pgSchemas shares schema $schema across worlds" }
                require(
                    schema !in setOf("automation", "engine", "pgmq", "information_schema") && !schema.startsWith("pg_"),
                ) {
                    "automation.pgSchemas names a reserved schema"
                }
                result[world] = schema
            }
            return result
        }

        /**
         * `world=Zone` pairs (`demo=Europe/Prague`); a zone must be a region id or `UTC`, never a fixed offset —
         * neither an offset id (`+01:00`, `GMT+1`) nor a region whose rules are one (`Etc/GMT+1`, `Etc/UTC`).
         */
        internal fun worldZones(raw: String?): Map<String, java.time.ZoneId> {
            val result = linkedMapOf<String, java.time.ZoneId>()
            val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")
            for (pair in raw
                .orEmpty()
                .split(',')
                .map(String::trim)
                .filter(String::isNotEmpty)) {
                val parts = pair.split('=').map(String::trim)
                require(parts.size == 2 && identifier.matches(parts[0]) && parts[0].length <= 63) {
                    "automation.worldZones requires world=zone pairs"
                }
                val (world, name) = parts
                require(world !in result) { "automation.worldZones repeats world $world" }
                val zone =
                    runCatching { java.time.ZoneId.of(name) }
                        .getOrNull()
                        ?.takeIf {
                            it.id == "UTC" ||
                                it !is java.time.ZoneOffset &&
                                '/' in it.id &&
                                !it.rules.isFixedOffset
                        }
                require(zone != null) { "automation.worldZones names an unknown zone for world $world" }
                result[world] = zone
            }
            return result
        }

        /** Keycloak's token endpoint beside its JWKS: `…/openid-connect/certs` → `…/openid-connect/token`. */
        internal fun siblingTokenUrl(jwksUrl: String): String {
            require(jwksUrl.endsWith("/certs")) {
                "automation config: auth.tokenUrl is not set and auth.jwksUrl ($jwksUrl) does not end in /certs"
            }
            return jwksUrl.removeSuffix("/certs") + "/token"
        }

        /** `a@x.org=svc-a, Jana Nová=jana` → the map; a pair without `=` is a configuration error, named. */
        internal fun authorMap(raw: String?): Map<String, String> =
            raw
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .associate { pair ->
                    val at = pair.indexOf('=')
                    require(at > 0 && at < pair.length - 1) {
                        "automation config: auth.authorMap entry '$pair' is not author=principal"
                    }
                    pair.substring(0, at).trim() to pair.substring(at + 1).trim()
                }

        /** `ops, release-ci` → the set; unset or blank → `ops`. An empty set would let nobody refresh by hand. */
        internal fun refreshRoles(raw: String?): Set<String> =
            names(raw.orEmpty()).ifEmpty { setOf(AuthConfig.DEFAULT_REFRESH_ROLE) }

        /** Names separated by commas. */
        internal fun names(raw: String): Set<String> =
            raw
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()

        /** HOCON's `automation.connections` first, the `TTR_CONN_<NAME>` env over it. */
        private fun connections(
            c: Config,
            env: Map<String, String>,
        ): Map<String, String> {
            val fromHocon =
                if (c.hasPath("connections")) {
                    c.getConfig("connections").entrySet().associate { it.key to it.value.unwrapped().toString() }
                } else {
                    emptyMap()
                }
            val fromEnv =
                env
                    .filterKeys { it.startsWith(CONNECTION_ENV_PREFIX) && it.length > CONNECTION_ENV_PREFIX.length }
                    .mapKeys { it.key.removePrefix(CONNECTION_ENV_PREFIX) }
            return fromHocon + fromEnv
        }

        private fun Config.optString(path: String): String? = stringOrNull(path)?.ifBlank { null }

        private fun Config.stringOrNull(path: String): String? = if (hasPath(path)) getString(path) else null
    }

    /** Never prints [connections]' values, the bundle token or the gateway's key. */
    override fun toString(): String =
        "AutomationConfig(door=$door, auth=$auth, bundleGit=${bundleGit.copy(
            token = bundleGit.token?.let { "***" },
        )}, " +
            "previews=$previews, staging=$staging, engine=$engine, retention=$retention, budgets=$budgets, " +
            "paused=$paused, policiesFragment=$policiesFragment, clockSkew=$clockSkew, devRoutes=$devRoutes, " +
            "llm=$llm, connections=${connections.keys})"
}
