// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import org.slf4j.LoggerFactory
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.GrantDecl
import org.tatrman.automation.identity.IdentityDecl
import org.tatrman.automation.identity.RoleDecl
import org.tatrman.automation.identity.Who
import org.tatrman.automation.identity.WorkflowGrantDecl
import org.tatrman.automation.workflow.ambiguous
import org.tatrman.ttr.metadata.model.AutomationDuration
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.GrantObject
import org.tatrman.ttr.metadata.model.GrantWho
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.metadata.model.RoleMembership
import org.tatrman.ttr.metadata.model.RunAsRef
import org.tatrman.ttr.metadata.model.WorkflowRunAs
import org.tatrman.ttr.metadata.model.World
import org.tatrman.ttr.metadata.model.WorldSchema
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.source.BuiltinStockSource
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LoadWarning
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.source.ModelStorage
import org.tatrman.ttr.metadata.source.StorageFile
import org.tatrman.ttr.semantics.RemovedConstructs
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import org.tatrman.automation.identity.RunAsRef as GrantRunAs

/**
 * `/refresh`'s load (AU-server S0.2 T2; contracts §1.1, D-47, D-62): a checked-out commit → the `ttr-metadata`
 * snapshot of `model/` + `automation/` (the generated `catalog/<recipe>.ttrm` of every recipe bundle rides the
 * automation root's walk) → one [LoadedPiece] per `automation/<p>/<p>.bundle/manifest.json` ([PieceReader]) → the
 * [Bundle] value. Any refusal collects every finding
 * before it throws [BundleInvalidException] (`422 bundle-invalid { diagnostics }`), so one refresh names them all.
 *
 * **What refuses a commit:** what [PieceReader] finds in a bundle of the version this service reads (one of another
 * version is a warning; nothing of it is loaded, nor a deployment that runs it); a deployment naming an unknown program, a program
 * without a recipe bundle, or a target that is not a declared executor of its world; two worlds
 * declaring one deployment name; a commit without an author (no deployer, D-90); and every load error of the
 * automation half —
 * a file under `automation/`, a `model world` file, an automation-validator or `ttr/automation-*` / `ttr/states-*`
 * finding (a malformed grant or deployment is DROPPED by `ttr-metadata` and reported, so it refuses here: a
 * deployment must never vanish silently). The model's other issues are warnings: Metadata serves that model and
 * owns its diagnostics. The package-layout codes are never findings — the hartland convention (one flat package
 * per area, `layout = "off"`) declares packages that differ from the directory by design.
 */
open class BundleLoader(
    private val authorMap: AuthorMap,
    private val clock: Clock,
    /** The longest a step's call may take; a new commit with a step that may take longer is refused. */
    longestStep: Duration,
    /** Every place that keeps process files. A file under a key that one of them holds with other content is refused. */
    held: List<HeldFiles>,
    /** `callbacks.credentials`: a client whose credential is not among them is loaded, and not called back. */
    private val callbackCredentials: Set<String> = emptySet(),
) {
    private val reader = PieceReader(longestStep, held)

    /** A [stored] bundle was judged when it was new: a lower limit since then must not strand the runs pinned to it. */
    open fun load(
        checkout: Checkout,
        kind: BundleKind,
        stored: Boolean = false,
    ): Bundle {
        val modelRoot = checkout.root.resolve(MODEL_DIR)
        val automationRoot = checkout.root.resolve(AUTOMATION_DIR)
        val findings = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (!automationRoot.isDirectory()) findings += "no `$AUTOMATION_DIR/` directory at ${checkout.commit.take(12)}"

        val recipes = recipes(automationRoot, findings)
        val read = reader.read(automationRoot, recipes.keys, findings, warnings, limited = !stored)
        val snapshots =
            listOf(MODEL_DIR to modelRoot, AUTOMATION_DIR to automationRoot)
                .filter { (_, root) -> root.isDirectory() }
                .map { (id, root) -> FileBasedSource(id, 100, without(read.passedOver.keys, id, root)).load() }
        val result =
            ModelReconciler(ModelDescriptor(id = "automation", name = "automation"))
                .reconcile(listOf(BuiltinStockSource().load()) + snapshots)
        val worldFiles =
            snapshots
                .flatMap {
                    it.loadedFiles
                }.filter { it.schemaCode == "world" }
                .map { it.storageFile.path }
        // ModelReconciler already carries every source's errors in result.errors (review-247 N3).
        for (e in result.errors) {
            if (LAYOUT_CODES.any { e.message.startsWith(it) }) continue
            if (isAutomationFinding(e, automationRoot, worldFiles)) {
                findings += render(e, checkout.root)
            } else {
                warnings +=
                    render(e, checkout.root)
            }
        }
        val model = reconciled(automationRoot, result.model)

        val automation = model.schemas["automation"] as? AutomationSchema ?: AutomationSchema()
        val pieces = read.pieces.mapValues { (_, piece) -> withLlmTexts(piece, automation, findings) }
        val packages =
            result.files.associate { it.storageFile.path to (it.declaredPackage ?: it.computedPackage) }
        if (!stored) {
            findings += UsedPieces(model, packages, pieces).findings()
            findings += VerdictEntities.findings(checkout.root, result.files, recipes, pieces)
        }
        val worlds = (model.schemas["world"] as? WorldSchema)?.worlds?.values.orEmpty()
        val programs = automation.programs.associateBy { it.qname.name }

        val declared = mutableSetOf<String>()
        val deployments = linkedMapOf<String, org.tatrman.ttr.metadata.model.WorldDeployment>()
        val deploymentWorlds = linkedMapOf<String, String>()
        val scopes = linkedMapOf<String, WorldScope>()
        for (w in worlds) {
            val scope = scope(w, automation)
            for (role in scope.grants.mapNotNull { (it.who as? Who.Role)?.name }.distinct()) {
                if (scope.roles.any { it.name == role && it.keycloakGroups.isEmpty() }) {
                    warnings +=
                        "world ${scope.name}: grant role.$role: def role $role declares no keycloak_group, " +
                        "so it authorizes no grant (D-138)"
                }
            }
            scopes[scope.name] = scope
            for (d in w.deployments) {
                val name = d.qname.name
                if (!declared.add(name)) findings += "deployment $name: declared by two worlds"
                checkDeployment(d, w, recipes.keys + read.recipeNames, programs, findings)
                val passedOver = programs[d.program]?.recipe?.takeIf { it in read.passedOver }
                if (passedOver != null) {
                    warnings += "deployment $name: program ${d.program}'s recipe $passedOver is not loaded; nor is it"
                    continue
                }
                programs[d.program]?.recipe?.takeIf { it in read.pieces }?.let {
                    warnings +=
                        "deployment $name: program ${d.program}'s recipe $it cannot be evaluated by this Server yet"
                }
                deployments[name] = d
                deploymentWorlds[name] = scope.name
            }
        }
        findings += workflowMembers(scopes.values, declared, read.pieces, warnings)
        val rates = ReviewRates(automation.parameters) { shown(it, checkout.root) }
        val workflowDeployments = scopes.values.flatMap { w -> w.workflowDeployments.map { w.name to it } }
        if (!stored) {
            findings += workflowDeployments.flatMap { (_, d) -> rates.problems(d) + ReviewedRoutes.problems(d, pieces) }
        }
        val reviewRates = workflowDeployments.associate { (_, d) -> d.qname.name to rates.of(d) }
        for (piece in read.pieces.values) {
            for (step in piece.steps) {
                model.ambiguous(step.operation)?.let {
                    warnings += "workflow ${piece.name}: the step ${step.path} cannot be performed: $it"
                }
            }
        }
        for (p in programs.values) {
            val recipe = p.recipe
            if (recipe != null && recipe !in recipes && recipe !in read.recipeNames) {
                warnings += "program ${p.qname.name}: recipe $recipe has no bundle yet"
            }
        }

        val author =
            try {
                checkout.author ?: authorMap.principalOf(checkout.authorEmail, checkout.authorName)
            } catch (e: IllegalArgumentException) {
                findings += "commit ${checkout.commit.take(12)} has no author (name or e-mail): no deployer (D-90)"
                null
            }
        if (findings.isNotEmpty() || author == null) throw BundleInvalidException(findings)
        return ApprovalDependencies
            .prepare(
                Bundle(
                    id = "${kind.wire}:${checkout.branch}@${checkout.commit.take(12)}",
                    kind = kind,
                    branch = checkout.branch,
                    commit = checkout.commit,
                    author = author,
                    modelFp = modelFingerprint(modelRoot),
                    loadedAt = clock.instant(),
                    model = model,
                    recipes = recipes,
                    pieces = pieces,
                    passedOver = read.passedOver.keys,
                    unread = read.unread,
                    programs = programs,
                    deployments = deployments,
                    deploymentWorlds = deploymentWorlds,
                    worlds = scopes,
                    programFps = programs.mapValues { Fingerprints.program(it.value) },
                    deploymentFps =
                        deployments.mapValues { Fingerprints.deployment(it.value) } +
                            workflowDeployments.associate { (world, d) ->
                                val name = d.qname.name
                                name to Fingerprints.deployment(world, d, reviewRates.getValue(name))
                            },
                    reviewRates = reviewRates,
                    warnings = warnings,
                    deployedProcesses =
                        if (kind ==
                            BundleKind.SERVED
                        ) {
                            DeployedProcesses.read(checkout.root, worlds).filterKeys(deployments::containsKey)
                        } else {
                            emptyMap()
                        },
                    packages = packages,
                ),
            ).also {
                log.info(
                    "automation: loaded {} — {} piece(s), {} program(s), {} deployment(s), {} warning(s)",
                    it.id,
                    it.pieces.size,
                    it.programs.size,
                    it.deployments.size,
                    warnings.size,
                )
                read.passedOver.values.forEach { why -> log.warn("automation: {}", why) }
            }
    }

    /** The recipe with what the model says of its LLM calls. */
    private fun withLlmTexts(
        piece: LoadedPiece,
        automation: AutomationSchema,
        findings: MutableList<String>,
    ): LoadedPiece {
        val recipe = piece.recipe?.takeIf { it.recipe.llmCalls.isNotEmpty() } ?: return piece
        val problems = mutableListOf<String>()
        val texts = Typings.texts(recipe, automation, problems)
        findings += problems.map { "bundle ${piece.name}: $it" }
        return LoadedPiece(piece.manifest, piece.bpmn, recipe.with(texts))
    }

    /** What is wrong with the clients and the deployments of workflows; [declared] are the deployments' names so far. */
    private fun workflowMembers(
        worlds: Collection<WorldScope>,
        declared: MutableSet<String>,
        pieces: Map<String, LoadedPiece>,
        warnings: MutableList<String>,
    ): List<String> {
        val findings = mutableListOf<String>()
        for (d in worlds.flatMap { it.workflowDeployments }) {
            val name = d.qname.name
            if (!declared.add(name)) findings += "deployment $name: declared twice"
            val deadline = d.deadline
            if (deadline != null && duration(deadline) == null) {
                findings += "deployment $name: its deadline cannot be read here: ${deadline.amount} ${deadline.unit}"
            }
            val kind = if (d.workflow != null) PieceManifest.WORKFLOW else PieceManifest.RECIPE
            val piece = d.workflow ?: d.recipe
            if (pieces[piece]?.manifest?.kind != kind) {
                warnings += "deployment $name: the $kind $piece is not loaded; it cannot be asked for"
            }
        }
        for (client in worlds.flatMap { it.clients }.filter { it.delivery == "callback" }) {
            val credential = client.callbackCredential ?: continue
            if (credential in callbackCredentials) continue
            warnings += "client ${client.qname.name}: its credential $credential is not in callbacks.credentials; " +
                "its callbacks are not sent"
        }
        // A token names its client by this id alone, so the id must lead to one client.
        findings +=
            worlds
                .flatMap { it.clients }
                .groupBy { it.keycloakClient }
                .filterValues { it.size > 1 }
                .map { (id, clients) -> "the client $id is declared twice (${clients.joinToString { it.qname.name }})" }
        return findings
    }

    /** The recipes of the commit that can be evaluated. This service reads none yet. */
    protected open fun recipes(
        automationRoot: Path,
        findings: MutableList<String>,
    ): Map<String, LoadedRecipe> = emptyMap()

    /** The model the bundle is made of. No text can declare a program, its deployment or its grant any more. */
    protected open fun reconciled(
        automationRoot: Path,
        model: Model,
    ): Model = model

    /** The definitions under [root], less those in the bundles of [names]. */
    private fun without(
        names: Set<String>,
        id: String,
        root: Path,
    ): ModelStorage {
        val all = LocalFsStorage(id, root)
        if (id != AUTOMATION_DIR || names.isEmpty()) return all
        val left = names.map { root.resolve(it).resolve("$it.bundle") }
        return object : ModelStorage by all {
            override fun listFiles(
                includePatterns: List<String>,
                excludePatterns: List<String>,
            ): List<StorageFile> =
                all.listFiles(includePatterns, excludePatterns).filter { file ->
                    left.none { root.resolve(file.path).startsWith(it) }
                }
        }
    }

    private fun checkDeployment(
        d: org.tatrman.ttr.metadata.model.WorldDeployment,
        world: World,
        recipeNames: Set<String>,
        programs: Map<String, org.tatrman.ttr.metadata.model.AutomationProgram>,
        findings: MutableList<String>,
    ) {
        val name = d.qname.name

        // Grammar 0.22: every deployment names one program and an explicitly declared executor.
        fun runnable(
            p: String,
            via: String,
        ) {
            if (p !in programs) {
                findings += "deployment $name: ${via}program $p is not declared"
                return
            }
            programs[p]?.recipe?.let { r ->
                if (r !in recipeNames) findings += "deployment $name: ${via}program $p's recipe $r has no bundle"
            }
        }
        runnable(d.program, "")
        val executors = world.executors.map { it.qname.name }
        if (!RemovedConstructs.isNativeTarget(d.target, executors) && d.target !in executors) {
            findings +=
                "deployment $name: target ${d.target} is not an executor of world ${world.qname.name}"
        }
    }

    private fun isAutomationFinding(
        e: LoadWarning,
        automationRoot: Path,
        worldFiles: List<String>,
    ): Boolean =
        e.sourceId == AUTOMATION_DIR ||
            e.sourceId == AUTOMATION_VALIDATOR ||
            AUTOMATION_CODES.any { e.message.startsWith(it) } ||
            e.file.startsWith(automationRoot.toString()) ||
            e.file in worldFiles

    /** The path of [file] in the checkout at [root]. */
    private fun shown(
        file: String,
        root: Path,
    ): String = runCatching { Path.of(file).relativeTo(root).toString() }.getOrDefault(file)

    private fun render(
        e: LoadWarning,
        root: Path,
    ): String {
        val file = shown(e.file, root).ifBlank { e.sourceId }
        val at = if (e.line > 0) ":${e.line}" else ""
        // Core's model validator names CUT-nnn; expose the same cut under its public recipe diagnostic id.
        val message =
            if (e.message.startsWith(RemovedConstructs.CODE) ||
                e.message.startsWith("ttr/automation-deployment-dropped")
            ) {
                e.message.replace(CUT_CODE) { "TTRP-${it.value}" }
            } else {
                e.message
            }
        return "$file$at: $message"
    }

    companion object {
        const val MODEL_DIR = "model"
        const val AUTOMATION_DIR = "automation"
        private const val AUTOMATION_VALIDATOR = "automation-validator"
        private val LAYOUT_CODES = listOf("ttr/package-declaration-mismatch", "ttr/package-prefix-divergence")
        private val AUTOMATION_CODES = listOf("ttr/automation-", "ttr/states-")
        private val CUT_CODE = Regex("(?<!TTRP-)\\bCUT-\\d{3}\\b")
        private val log = LoggerFactory.getLogger(BundleLoader::class.java)

        /** sha256 over the model root's files, path and content, in path order — what the bundle was built against. */
        fun modelFingerprint(modelRoot: Path): String {
            if (!modelRoot.isDirectory()) return Fingerprints.sha256("")
            val text =
                Files.walk(modelRoot).use { s ->
                    s
                        .filter { Files.isRegularFile(it) && it.name.substringAfterLast('.') in setOf("ttr", "ttrm") }
                        .sorted()
                        .toList()
                        .joinToString("\n") { "${it.relativeTo(modelRoot)}\n${it.readText()}" }
                }
            return Fingerprints.sha256(text)
        }

        /** What [w] declares for its deployments: its processes, identities, grants and executors. */
        fun scope(
            w: World,
            automation: AutomationSchema,
        ): WorldScope =
            WorldScope(
                name = w.qname.name,
                identities = identities(w),
                grants = grants(w),
                roles =
                    automation.roles.map { role ->
                        val resolve = role.property("resolve") as? AutoValue.Tagged
                        val group = (role.membership as? RoleMembership.KeycloakGroup)?.group
                        RoleDecl(
                            name = role.qname.name,
                            keycloakGroups =
                                if (resolve?.tag == "keycloak_group" &&
                                    group != null
                                ) {
                                    setOf(group.removePrefix("/"))
                                } else {
                                    emptySet()
                                },
                            resolveKind = resolve?.tag,
                        )
                    },
                clients = w.clients,
                workflowDeployments = w.workflowDeployments,
                workflowGrants =
                    w.workflowGrants.map {
                        val kind =
                            when (it.on) {
                                GrantObject.WORKFLOW -> PieceManifest.WORKFLOW
                                GrantObject.RECIPE -> PieceManifest.RECIPE
                            }
                        WorkflowGrantDecl(who(it.who), it.name, runAs(it.runAs), kind)
                    },
                executors = w.executors.mapNotNull { x -> x.extendsRef?.let { x.qname.name to it } }.toMap(),
            )

        fun identities(w: World): List<IdentityDecl> =
            w.identities.mapNotNull { i ->
                val principal = i.principal ?: return@mapNotNull null
                val credential = i.credential ?: return@mapNotNull null
                IdentityDecl(i.qname.name, principal, credential)
            }

        fun grants(w: World): List<GrantDecl> =
            w.grants.map { g ->
                GrantDecl(
                    who = who(g.who),
                    program = g.program ?: GrantDecl.ANY_PROGRAM,
                    runAs = runAs(g.runAs),
                )
            }

        private fun who(who: GrantWho): Who =
            when (who) {
                is GrantWho.Role -> Who.Role(who.name)
                is GrantWho.User -> Who.User(who.name)
                is GrantWho.Identity -> Who.Identity(who.name)
                GrantWho.Anyone -> Who.Anyone
            }

        /** Null for a unit this service does not know, and for no time at all. */
        fun duration(d: AutomationDuration): Duration? {
            val millis = MILLIS[d.unit]?.let { BigDecimal(d.amount.toString()) * it } ?: return null
            return runCatching { Duration.ofMillis(millis.toBigInteger().longValueExact()) }
                .getOrNull()
                ?.takeIf { it > Duration.ZERO }
        }

        private val MILLIS =
            mapOf(
                "milliseconds" to BigDecimal.ONE,
                "seconds" to BigDecimal(1_000),
                "minutes" to BigDecimal(60_000),
                "hours" to BigDecimal(3_600_000),
                "days" to BigDecimal(86_400_000),
            )

        fun runAs(r: RunAsRef): GrantRunAs =
            when (r) {
                RunAsRef.Caller -> GrantRunAs.Caller
                RunAsRef.Author -> GrantRunAs.Author
                is RunAsRef.Identity -> GrantRunAs.Named(r.name)
            }

        fun runAs(r: WorkflowRunAs): GrantRunAs =
            when (r) {
                WorkflowRunAs.Caller -> GrantRunAs.Caller
                WorkflowRunAs.Author -> GrantRunAs.Author
                WorkflowRunAs.OnBehalfOf -> GrantRunAs.OnBehalfOf
                is WorkflowRunAs.Identity -> GrantRunAs.Named(r.name)
            }
    }
}
