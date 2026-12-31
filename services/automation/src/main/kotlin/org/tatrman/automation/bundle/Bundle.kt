// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.identity.GrantDecl
import org.tatrman.automation.identity.IdentityDecl
import org.tatrman.automation.identity.RoleDecl
import org.tatrman.automation.identity.WorkflowGrantDecl
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.WorkflowDeployment
import org.tatrman.ttr.metadata.model.WorldClient
import org.tatrman.ttr.metadata.model.WorldDeployment
import java.nio.file.Path
import java.time.Instant

/** What a bundle is to the registry (D-111): the one the deployments run, or a branch loaded beside it. */
enum class BundleKind(
    val wire: String,
) {
    SERVED("served"),
    PREVIEW("preview"),
}

/**
 * One checked-out commit of the automation repo: [root] holds `model/` and `automation/` (the config's
 * `bundle.git.path` under the work tree). The author is the commit's — the deployer of D-90.
 */
data class Checkout(
    val root: Path,
    val branch: String,
    val commit: String,
    val authorName: String?,
    val authorEmail: String?,
    /** The deployer's principal, when another replica has already derived it. */
    val author: String? = null,
)

/**
 * A recipe bundle as loaded (`automation/<r>/<r>.bundle/`): its manifest, the recipe block, and every island
 * statement read into memory, keyed by the file name the manifest gives (`islands/overdue.rows.sql`).
 * [manifestFile] is `manifest.json` exactly as the commit holds it, read once beside the parse (S3.4, D-209): the
 * parse is lenient and drops what this Server does not read, so a client that needs the whole manifest (the Studio's
 * Flow tab) gets these bytes, never a re-print. Null only for a recipe built outside [BundleLoader] (specs).
 */
data class LoadedRecipe(
    val name: String,
    val manifest: RecipeManifest,
    val recipe: ManifestRecipe,
    val statements: Map<String, String>,
    val coverage: ApprovalDependencies.Checked = ApprovalDependencies.unprepared(),
    val manifestFile: ManifestFile? = null,
)

/**
 * A `manifest.json`'s raw bytes, never decoded and re-encoded, and their strong ETag value (`sha256:<hex>`,
 * unquoted), computed once at load (S3.4, D-209; review-301 ⚑A). Equal by content.
 */
class ManifestFile(
    val bytes: ByteArray,
) {
    val etag: String = Fingerprints.sha256(bytes)

    override fun equals(other: Any?): Boolean = other is ManifestFile && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "ManifestFile(${bytes.size} bytes, $etag)"
}

/**
 * What one world declares for its own deployments: the validator resolves a deployment's identity and
 * executor references within its world (review-114), so the Server never looks them up across worlds — two worlds
 * may each declare an `automation_decider` with its own credential. [executors]: executor name → its type id
 * (`n8n` → `n8n_l1`); the Server is an explicitly declared `native` executor.
 */
data class WorldScope(
    val name: String,
    val identities: List<IdentityDecl>,
    val grants: List<GrantDecl>,
    val executors: Map<String, String>,
    val roles: List<RoleDecl>,
    /** The applications that may ask for runs. */
    val clients: List<WorldClient> = emptyList(),
    val workflowDeployments: List<WorkflowDeployment> = emptyList(),
    val workflowGrants: List<WorkflowGrantDecl> = emptyList(),
)

/**
 * The served view of one commit — immutable; `/refresh` swaps whole bundles, never parts (D-47). [model] is the
 * `ttr-metadata` snapshot of `model/` + `automation/` (the generated `catalog/<recipe>.ttrm` of every recipe bundle
 * included); the typed lists below are read out of it. Deployment names are unique across the worlds (a clash
 * refuses the commit); [deploymentWorlds] names each one's world, and [worlds] holds what each world declares.
 * [programFps]/[deploymentFps] are D-60's program and deployment fingerprints ([Fingerprints]); a recipe's two are
 * in its manifest. [author] is the deployer's principal (the commit author through `AUTOMATION_AUTHOR_MAP`).
 * [warnings] are the load findings that do not refuse the bundle (the model's own issues are Metadata's to serve).
 */
data class Bundle(
    val id: String,
    val kind: BundleKind,
    val branch: String,
    val commit: String,
    val author: String,
    val modelFp: String,
    val loadedAt: Instant,
    val model: Model,
    val recipes: Map<String, LoadedRecipe>,
    val programs: Map<String, AutomationProgram>,
    val deployments: Map<String, WorldDeployment>,
    val deploymentWorlds: Map<String, String>,
    val worlds: Map<String, WorldScope>,
    val programFps: Map<String, String>,
    val deploymentFps: Map<String, String>,
    val warnings: List<String>,
    /** Complete reconciled loader package map, including injected stdlib; never inferred from paths. */
    val packages: Map<String, String> = emptyMap(),
    /** Entity list pinned once alongside the loaded coverage results. */
    val entities: List<org.tatrman.ttr.metadata.model.Entity> = emptyList(),
    val deployedProcesses: Map<String, DeployedProcess> = emptyMap(),
    /** For each deployment of a workflow or a recipe the rates of its `review`, by the route ([ReviewRates]). */
    val reviewRates: Map<String, Map<String, String>> = emptyMap(),
    /** The pieces of the bundle, by name; [recipes] is not filled from them. */
    val pieces: Map<String, LoadedPiece> = emptyMap(),
    /** The bundles of the commit that are of a version this service does not read; nothing of them is in here. */
    val passedOver: Set<String> = emptySet(),
    /**
     * Every bundle of the commit that this service does not read, for its version or for its kind, by the piece that it is
     * of, `recipe:still_blocked`: the checksum of its manifest, which has those of all its files.
     */
    val unread: Map<String, String> = emptyMap(),
    private val preparation: BundlePreparation = BundlePreparation(model, packages, loadedAt),
) {
    // Data-class copies may replace the model/package map. Never carry their old cached outcomes forward.
    internal val prepared by lazy {
        if (preparation.matches(
                model,
                packages,
                loadedAt,
            )
        ) {
            preparation
        } else {
            BundlePreparation(model, packages, loadedAt)
        }
    }

    /** What must be approved for a run of each workflow, beside its deployment. */
    val approvalsOf: Map<String, List<NeededApproval>> =
        pieces
            .filterValues { it.manifest.kind == PieceManifest.WORKFLOW }
            .mapValues { NeededApprovals.of(it.value, pieces) }

    internal fun withSharedPreparation(): Bundle = copy(preparation = prepared)

    /** The world that declares [deployment]. */
    fun worldOf(deployment: WorldDeployment): WorldScope? = deploymentWorlds[deployment.qname.name]?.let { worlds[it] }

    /** The executor type a deployment's `target:` runs on: `native`, or its world's executor's `extends:`. */
    fun targetType(deployment: WorldDeployment): String? = worldOf(deployment)?.executors?.get(deployment.target)

    /** Grammar 0.22: a deployment runs one program; processes belong to the engine. */
    fun programsOf(deployment: WorldDeployment): List<String> = listOf(deployment.program)

    companion object {
        const val NATIVE = "native"
    }
}

/** `422 bundle-invalid`: the refresh refused the commit; [diagnostics] say why, one finding each. */
class BundleInvalidException(
    val diagnostics: List<String>,
) : RuntimeException("bundle invalid: ${diagnostics.size} finding(s): ${diagnostics.take(3).joinToString("; ")}") {
    /** As it is answered for the bundle at [commit]. */
    fun refusal(commit: String) =
        AutomationException(
            ErrorCode.BUNDLE_INVALID,
            "the bundle at ${commit.take(12)} is invalid (${diagnostics.size} finding(s))",
            buildJsonObject { put("diagnostics", JsonArray(diagnostics.map { JsonPrimitive(it) })) },
        )
}
