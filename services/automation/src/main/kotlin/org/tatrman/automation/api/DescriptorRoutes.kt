// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.auth.principal
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Approvable
import org.tatrman.automation.bundle.Approvables
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.LoadedRecipe
import org.tatrman.automation.bundle.ManifestRecipe
import org.tatrman.automation.bundle.ManifestFingerprints
import org.tatrman.automation.bundle.ManifestVerdictSchema
import org.tatrman.automation.bundle.NeededApprovals
import org.tatrman.automation.bundle.Registry
import org.tatrman.automation.bundle.RegistryCell
import org.tatrman.automation.bundle.Staleness
import org.tatrman.automation.bundle.MetadataHandshake
import org.tatrman.automation.engine.DeploymentDefinitions
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.DeploymentIdentity
import org.tatrman.automation.identity.GrantMap
import org.tatrman.automation.identity.RunAs
import org.tatrman.automation.identity.caller
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttr.metadata.model.WorldDeployment
import java.time.Duration

/**
 * `GET /automation/` (AU contracts §1.1): what is served, and what may run where. The shape is frozen at S0.2 —
 * fields a later stage fills are present now as `null` / empty (`approved` until P2, `connectors` until S3.1),
 * so the Studio contract reads one shape throughout. [modelDrift] (T6) = Metadata serves another commit of the
 * model than the served bundle's (null = not known). With `?bundle=<id>`, [bundle] names the caller's exact
 * preview and its lists describe that preview. [served] still names the shared served bundle. [workflows] has the
 * deployments of workflows and of single recipes; [deployments] and [recipes] are of programs. [pieces] has everything
 * that is approved by itself, also what no deployment reaches.
 */
@Serializable
data class Descriptor(
    val served: ServedBundle?,
    val latest: LatestCommit?,
    val previews: List<PreviewDescriptor>,
    /** Only when it is true: the lookup gave no answer about a preview of the caller's own, which [previews] is without. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val previewsIncomplete: Boolean = false,
    val recipes: List<RecipeDescriptor>,
    val programs: List<ProgramDescriptor>,
    val deployments: List<DeploymentDescriptor>,
    val workflows: List<WorkflowDeploymentDescriptor>,
    val pieces: List<PieceDescriptor>,
    val connectors: List<JsonObject>,
    val registry: List<RegistryCell>,
    val modelDrift: Boolean?,
    val warnings: List<String>,
    val paused: Boolean,
    val version: String,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val bundle: String? = null,
)

@Serializable
data class LatestCommit(
    val commit: String,
)

@Serializable
data class PreviewDescriptor(
    val branch: String,
    val bundle: String,
    val commit: String,
    val idleSince: String,
)

@Serializable
data class RecipeDescriptor(
    val name: String,
    val mode: String?,
    val kinds: List<String>,
    val fingerprints: ManifestFingerprints,
    val verdictEntity: String?,
    val approved: Fingerprint2?,
)

@Serializable
data class Fingerprint2(
    val text: String,
    val values: String,
)

@Serializable
data class ProgramDescriptor(
    val name: String,
    val recipe: String?,
    val port: String?,
    val mode: String?,
    val asOf: String?,
    val schedule: String?,
    val deliver: JsonElement?,
    val fingerprint: String,
    /** S3.4: `/automation/programs/<p>/manifest`, or null when the program has no manifest (D-209). */
    val manifest: String?,
)

@Serializable
data class DeploymentDescriptor(
    val name: String,
    val program: String?,
    val process: String?,
    val target: String,
    val targetType: String?,
    val runAs: String,
    val trigger: String?,
    val dryRun: Boolean,
    val debug: Boolean,
    val enabled: Boolean,
    val stale: Boolean,
    val granted: Boolean,
    val fingerprint: String,
)

/** A deployment of a workflow or of a single recipe, with everything that must be approved for a run of it. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WorkflowDeploymentDescriptor(
    val deployment: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val workflow: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val recipe: String? = null,
    val runAs: String,
    /** `gates_writes`, or null when it takes no user. */
    val user: String?,
    /** How long a run may take, ISO-8601: the service's own when the deployment names none. */
    val deadline: String,
    val enabled: Boolean,
    val dryRun: Boolean,
    /** By route the name of the parameter that says how many are reviewed. */
    val review: Map<String, String>,
    val asks: List<AskedApproval>,
)

/**
 * One approval as admission asks for it. [served] is written only when it is false: the bundle does not serve this piece
 * as its user names it. A piece that is not there at all has no [fingerprint].
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class AskedApproval(
    val objectKind: String,
    @SerialName("object") val obj: String,
    val kind: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val fingerprint: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val served: Boolean = true,
)

/** Something that is approved by itself, on [fingerprint]. By whom and when stands with the approvals. */
@Serializable
data class PieceDescriptor(
    val objectKind: String,
    @SerialName("object") val obj: String,
    val kind: String,
    val fingerprint: String,
    val approved: Boolean,
)

/** `GET /automation/recipes/{r}`: the manifest's recipe object, its approvals (P2) and the verdict schema. */
@Serializable
data class RecipeDetail(
    val bundle: String,
    val recipe: ManifestRecipe,
    val approvals: List<JsonObject>,
    val verdictSchema: ManifestVerdictSchema?,
)

/** `GET /automation/deployments/{d}`: the deployment, which fingerprints lack an approval, its runs (S1.1 / S3.2). */
@Serializable
data class DeploymentDetail(
    val deployment: DeploymentDescriptor,
    val registry: RegistryCell,
    val unapproved: List<String>,
    val lastRun: JsonObject?,
    val nextRun: String?,
    val coverage: Map<String, org.tatrman.automation.bundle.CoverageKind> = emptyMap(),
    val processDefinitionId: String?,
)

/**
 * `POST /automation/refresh` → 200. [changed] = false when the commit was already loaded (a no-op). [warnings] name what of
 * the commit is not loaded.
 */
@Serializable
data class RefreshResponse(
    val bundle: String,
    val commit: String,
    val changed: Boolean,
    val warnings: List<String>,
)

const val RUN_API_VERSION = "v1"

/**
 * What the descriptor routes read: the registry of bundles and the rules that judge a deployment for a caller.
 * [refreshRoles] are the realm roles that may refresh the served bundle with `POST /refresh`
 * (`automation.auth.refreshRoles`), [previewRefreshRoles] those that may refresh a preview.
 */
class DescriptorSources(
    val bundles: Bundles,
    val registry: Registry,
    val approvals: ApprovalReader,
    val tokens: ServiceTokens,
    val metadata: MetadataHandshake?,
    val paused: () -> Boolean,
    val refreshRoles: Set<String>,
    /** Of a run whose deployment names no deadline. */
    val defaultDeadline: Duration,
    val deploymentDefinitions: DeploymentDefinitions? = null,
    val previewRefreshRoles: Set<String> = refreshRoles,
    /** Says whose roles these are. */
    val gate: RoleGate,
)

/** Brings this replica to the bundle all replicas serve, before any route of this one runs; for a verified caller only. */
fun Route.followingBundle(bundles: Bundles) =
    install(
        createRouteScopedPlugin("FollowingBundle") {
            on(AuthenticationChecked) { call ->
                if (call.principal<Caller>(AUTOMATION_AUTH) != null) withContext(Dispatchers.IO) { bundles.follow() }
            }
        },
    )

/** Authenticated: mounted under the bearer check — the caller is known to every route here. */
fun Route.descriptorRoutes(sources: DescriptorSources) {
    get("/automation/") {
        val caller = call.caller()
        val id = call.request.queryParameters["bundle"]
        val preview = id?.let { withContext(Dispatchers.IO) { sources.bundles.previewFor(it, caller) } }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(describe(sources, caller, preview))
    }
    get("/automation/recipes/{r}") {
        val bundle = sources.bundles.served
        val r = call.parameters["r"].orEmpty()
        val recipe = bundle?.recipes?.get(r) ?: throw AutomationException(ErrorCode.RECIPE, "no recipe $r is served")
        call.respond(
            RecipeDetail(
                bundle.id,
                recipe.recipe,
                approvals = emptyList(),
                verdictSchema = recipe.recipe.verdictSchema,
            ),
        )
    }
    get("/automation/deployments/{d}") {
        val bundle = sources.bundles.served
        val d = call.parameters["d"].orEmpty()
        val deployment =
            bundle?.deployments?.get(d) ?: throw AutomationException(ErrorCode.DEPLOYMENT, "no deployment $d is served")
        val staleness = withContext(Dispatchers.IO) { Staleness.of(bundle, d, sources.approvals) }
        val caller = call.caller()
        call.respond(
            DeploymentDetail(
                deployment =
                    deploymentOf(
                        bundle,
                        deployment,
                        runAsByWorld(bundle, sources),
                        caller,
                        staleness.stale,
                    ),
                registry = sources.registry.cell(bundle, deployment),
                unapproved = staleness.unapproved,
                coverage = staleness.coverage,
                lastRun = null,
                nextRun = null,
                processDefinitionId =
                    bundle.deployedProcesses[d]?.let {
                        sources.deploymentDefinitions?.idOf(
                            it,
                            caller.token,
                        )
                    },
            ),
        )
    }
    programRoutes(sources.bundles)
    post("/automation/refresh") {
        // A refresh swaps what every deployment runs, and a preview clones a branch: an operator's or the CI's call,
        // not any verified caller's. A preview is that person's for whom the client asks.
        val asker = sources.gate.asker(call)
        val branches =
            call.request.queryParameters
                .getAll("branch")
                .orEmpty()
        // The served branch may be named, and is then no preview.
        val roles = if (branches.all(sources.bundles::serves)) sources.refreshRoles else sources.previewRefreshRoles
        if (asker.roles.none { it in roles }) {
            throw AutomationException(
                ErrorCode.REFRESH_FORBIDDEN,
                "${asker.principal} may not refresh: it needs one of the roles ${roles.sorted()}",
            )
        }
        if (branches.size > 1) throw AutomationException(ErrorCode.BRANCH_NOT_ALLOWED, "supply one Change branch")
        val outcome = sources.bundles.refresh(branches.singleOrNull(), asker)
        call.respond(
            RefreshResponse(outcome.bundle.id, outcome.bundle.commit, outcome.changed, outcome.bundle.warnings),
        )
    }
}

suspend fun describe(
    sources: DescriptorSources,
    caller: Caller,
    preview: Bundle? = null,
): Descriptor {
    val bundles = sources.bundles
    val served = bundles.served
    val bundle = preview ?: served
    val pieces = bundle?.let(Approvables::of).orEmpty()
    // Once per request, not per deployment: the approvals in one query, a RunAs per world.
    val approvals =
        bundle?.let {
            withContext(Dispatchers.IO) {
                val names = it.recipes.keys + it.programs.keys + it.deployments.keys + pieces.map(Approvable::name)
                sources.approvals.snapshot(names)
            }
        } ?: sources.approvals
    val runAs = bundle?.let { runAsByWorld(it, sources) }.orEmpty()
    val visible = bundles.visiblePreviews(caller)
    return Descriptor(
        served = served?.let { ServedBundle(it.id, it.commit, it.modelFp, it.loadedAt.toString()) },
        latest = bundles.latestCommit?.let { LatestCommit(it) },
        previews =
            visible.previews.map {
                PreviewDescriptor(it.bundle.branch, it.bundle.id, it.bundle.commit, it.lastUsedAt.toString())
            },
        previewsIncomplete = visible.incomplete,
        recipes =
            bundle
                ?.recipes
                ?.values
                ?.map { recipeOf(it) }
                .orEmpty(),
        programs =
            bundle
                ?.programs
                ?.values
                ?.map { programOf(bundle, it) }
                .orEmpty(),
        deployments =
            bundle
                ?.deployments
                ?.values
                ?.map { d ->
                    deploymentOf(bundle, d, runAs, caller, Staleness.of(bundle, d.qname.name, approvals).stale)
                }.orEmpty(),
        workflows = bundle?.let { workflowsOf(it, sources.defaultDeadline) }.orEmpty(),
        pieces =
            pieces.map {
                val approved = approvals.approved(it.kind, it.name, it.fingerprint)
                PieceDescriptor(it.objectKind, it.name, it.kind, it.fingerprint, approved)
            },
        connectors = emptyList(),
        registry = bundle?.let { sources.registry.grid(it) }.orEmpty(),
        modelDrift = served?.let { sources.metadata?.drift(it.commit) },
        warnings = bundle?.warnings.orEmpty(),
        paused = withContext(Dispatchers.IO) { sources.paused() },
        version = RUN_API_VERSION,
        bundle = preview?.id,
    )
}

private fun workflowsOf(
    bundle: Bundle,
    defaultDeadline: Duration,
): List<WorkflowDeploymentDescriptor> =
    bundle.worlds.values
        .flatMap { it.workflowDeployments }
        .map { d ->
            WorkflowDeploymentDescriptor(
                deployment = d.qname.name,
                workflow = d.workflow,
                recipe = d.recipe,
                runAs = BundleLoader.runAs(d.runAs).wire,
                user = if (d.userGatesWrites) "gates_writes" else null,
                deadline = (d.deadline?.let(BundleLoader::duration) ?: defaultDeadline).toString(),
                enabled = d.enabled,
                dryRun = d.dryRun,
                review = d.review.toMap(),
                asks =
                    NeededApprovals.ofDeployment(d, bundle).map {
                        AskedApproval(
                            objectKind = Approvables.objectKind(it, bundle),
                            obj = it.name,
                            kind = it.kind,
                            fingerprint = it.fingerprint.ifEmpty { null },
                            served = it.served,
                        )
                    },
            )
        }

private fun recipeOf(r: LoadedRecipe): RecipeDescriptor =
    RecipeDescriptor(
        name = r.name,
        mode = r.recipe.mode,
        kinds = r.recipe.kinds,
        fingerprints = r.recipe.fingerprints,
        verdictEntity = r.recipe.verdictSchema?.entity,
        approved = null,
    )

private fun programOf(
    bundle: Bundle,
    p: AutomationProgram,
): ProgramDescriptor =
    ProgramDescriptor(
        name = p.qname.name,
        recipe = p.recipe,
        port = p.port,
        mode = p.mode,
        asOf = p.asOf,
        schedule = null,
        deliver = null,
        fingerprint = bundle.programFps.getValue(p.qname.name),
        manifest = manifestLink(bundle, p),
    )

/** Each world's identity rules: its own grants and identities (review-114 — never another world's). */
private fun runAsByWorld(
    bundle: Bundle,
    sources: DescriptorSources,
): Map<String, RunAs> =
    bundle.worlds.mapValues { (_, w) -> RunAs(GrantMap(w.grants, w.identities, w.roles), w.identities, sources.tokens) }

private fun deploymentOf(
    bundle: Bundle,
    d: WorldDeployment,
    runAsByWorld: Map<String, RunAs>,
    caller: Caller,
    stale: Boolean,
): DeploymentDescriptor {
    val runAs = bundle.worldOf(d)?.let { runAsByWorld[it.name] }
    val granted =
        runAs != null &&
            bundle.programsOf(d).all { program ->
                runAs.granted(
                    caller,
                    DeploymentIdentity(d.qname.name, program, BundleLoader.runAs(d.runAs), bundle.author),
                )
            }
    return DeploymentDescriptor(
        name = d.qname.name,
        program = d.program,
        process = null,
        target = d.target,
        targetType = bundle.targetType(d),
        runAs = Fingerprints.runAsWire(d.runAs),
        trigger = null,
        dryRun = d.dryRun,
        debug = d.debug,
        enabled = d.enabled,
        stale = stale,
        granted = granted,
        fingerprint = bundle.deploymentFps.getValue(d.qname.name),
    )
}
