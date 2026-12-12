// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.*
import org.tatrman.automation.identity.*
import org.tatrman.automation.ledger.*
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.ttr.metadata.model.AutomationDuration
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttrp.resolve.AutomationScope
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** AU contracts §1.2. Optional exported fingerprints must match their current values. */
@Serializable
data class OpenRequest(
    val deployment: String,
    val port: JsonObject,
    val asOf: String? = null,
    val bundle: String? = null,
    val dryRun: Boolean? = null,
    val idempotencyKey: String? = null,
    val origin: String? = null,
    val recipeFingerprint: String? = null,
    val recipeValuesFingerprint: String? = null,
    val programFingerprint: String? = null,
    val deploymentFingerprint: String? = null,
    /** S3.2 (D-150/D-159): the engine run this open belongs to; an answer run is verified before Open. */
    val engine: EngineRef? = null,
)

@Serializable
data class OpenResponse(
    val runId: String,
    val replayed: Boolean,
    val status: String? = null,
    val location: String? = null,
    val protocolRef: String? = null,
    /** The dryRun the ledger stored (a deployment can force it true): ⚑AU-EXP-5 on `201`, D-195 (D) on `200`/`202`. */
    val dryRun: Boolean? = null,
    /** S3.5 (contract 3): an answer run's decision, on its `201` and on every replay. */
    val answer: AnswerOutcome? = null,
)

data class OpenResult(
    val httpStatus: Int,
    val response: OpenResponse,
    /** Only a successful new claim may create an executor. Replays and live handles never run again. */
    val context: RunContext? = null,
)

/**
 * Open validates an immutable bundle snapshot before its atomic ledger claim. It does no reads through the door.
 * §1.2 `dryRun` is only true-ward: a request or a `dry_run: true` deployment makes the run dry; otherwise it is an
 * `auto` run whose batch applies at close (S2.2). A replay `asOf` needs `debug` or a dry run.
 * A governed run requires approvals. D-299 permits draft parameter values only on a caller-owned debug dry run.
 * S3.2: a windowed program's open resolves its window from [watermark] (D-143); an engine-run open carries the
 * [EngineRun] that [EngineRuns] verified before Open (D-159); the engine client ([engineClient], D-150) cannot run
 * a deployment as its caller (`403 identity · token-exchange`: the instance's initiator is not the engine).
 */
class Open(
    private val served: () -> Bundle?,
    private val approvals: ApprovalReader,
    private val tokens: ServiceTokens,
    private val claim: (RunOpen) -> Claim,
    private val protocolRef: (UUID) -> String?,
    private val paused: () -> Boolean,
    private val syncDefault: Duration,
    private val batchDefault: Duration,
    private val clock: Clock = Clock.systemUTC(),
    private val detailLimit: Int = 200,
    private val doorRoutes: Set<String> = emptySet(),
    private val watermark: (String, List<String>) -> Instant = { _, _ -> Watermark.EPOCH },
    /** `automation.engine.clientId` — required, so no construction site can silently enforce a literal (N6). */
    private val engineClient: String,
    private val previewBundle: ((String, Caller) -> PreviewAccess)? = null,
    private val foreignWorkerAvailable: Boolean = false,
) {
    fun open(
        recipeName: String,
        request: OpenRequest,
        caller: Caller,
        verified: EngineRun? = null,
    ): OpenResult {
        val engine = engineRun(request.engine, verified)
        // S3.5 (D-230): a verified answer decides at Open through [AnswerRuns]; it is never an ordinary run of the recipe.
        check(engine?.ref?.answeredBy == null) { "an answer run decides at Open (AnswerRuns), never through Open.open" }
        refuseIfPaused()
        val served = served()
        val previewAccess =
            request.bundle?.let { id ->
                if (request.dryRun != true || request.engine != null) {
                    throw AutomationException(ErrorCode.BUNDLE, "a preview needs an explicit debug dry run")
                }
                previewBundle?.invoke(id, caller)
                    ?: throw AutomationException(ErrorCode.BUNDLE, "preview opens are not supported here")
            }
        val preview = previewAccess?.bundle
        val bundle = preview ?: served
        val recipe =
            bundle?.recipes?.get(recipeName)
                ?: throw AutomationException(ErrorCode.RECIPE, "no recipe $recipeName is served")
        val d =
            bundle.deployments[request.deployment]
                ?: throw AutomationException(ErrorCode.DEPLOYMENT, "no deployment ${request.deployment} is served")
        if (!d.enabled) throw AutomationException(ErrorCode.DISABLED, "deployment ${request.deployment} is disabled")
        val programName =
            bundle.programsOf(d).singleOrNull { bundle.programs[it]?.recipe == recipeName }
                ?: portRefused("deployment does not select exactly one program for recipe $recipeName")
        val executionBundle =
            if (preview != null) {
                if (!d.debug) throw AutomationException(ErrorCode.BUNDLE, "a preview needs an enabled debug deployment")
                requirePreviewBaseline(served, preview, recipe, programName, request.deployment)
            } else {
                bundle
            }
        val program = executionBundle.programs.getValue(programName)
        val executionRecipe = executionBundle.recipes.getValue(recipeName)
        val baselineValues = if (preview != null) executionRecipe.recipe.fingerprints.values else null
        val world = executionBundle.worldOf(d) ?: error("loaded deployment has no world")
        val identity =
            RunAs(GrantMap(world.grants, world.identities, world.roles), world.identities, tokens).resolve(
                caller,
                DeploymentIdentity(
                    request.deployment,
                    programName,
                    BundleLoader.runAs(d.runAs),
                    executionBundle.author,
                ),
                if (d.debug) DebugAs.CALLER else null,
            )
        if (identity.runAs == RunAsRef.Caller && caller.isEngine(engineClient)) {
            // D-158: the engine's own bearer is no person's — running "as the caller" would mean as the instance's
            // initiator, which needs token exchange (TTR Security, v1 refuses).
            throw AutomationException(
                ErrorCode.IDENTITY,
                "the process engine cannot run a deployment as its caller",
                buildJsonObject { put("reason", IdentityRefusal.TOKEN_EXCHANGE.wire) },
            )
        }
        (recipe.foreignDry ?: executionRecipe.foreignDry)?.let { plan ->
            if (!foreignWorkerAvailable ||
                preview != null ||
                request.dryRun != true ||
                engine != null ||
                world.name != plan.world.qname.substringAfterLast('.')
            ) {
                throw AutomationException(ErrorCode.BUNDLE, "v4 execution requires a served dry run and a worker")
            }
        }
        val coverage = recipe.coverage
        coverage.refusal?.let { reason ->
            throw AutomationException(
                ErrorCode.RECIPE_STALE,
                reason,
                buildJsonObject {
                    put("differs", JsonArray(listOf(JsonPrimitive("text"))))
                    // Invalid coverage cannot establish an approved text, even if a ledger row matches the manifest.
                    putJsonObject("approved") { put("text", JsonNull) }
                    putJsonObject("current") { put("text", recipe.recipe.fingerprints.text) }
                    put("reason", reason)
                    put("coverage", requireNotNull(coverage.coverage).wire)
                },
            )
        }
        val executionCoverage = executionRecipe.coverage
        val pinnedActions = executionCoverage.actions
        val fps = recipe.recipe.fingerprints
        val programFp = bundle.programFps.getValue(programName)
        val deploymentFp = bundle.deploymentFps.getValue(request.deployment)
        val current =
            mapOf(
                "text" to fps.text,
                "values" to fps.values,
                "program" to programFp,
                "deployment" to deploymentFp,
            )
        val supplied =
            mapOf(
                "text" to request.recipeFingerprint,
                "values" to request.recipeValuesFingerprint,
                "program" to request.programFingerprint,
                "deployment" to request.deploymentFingerprint,
            )
        stale(
            current,
            supplied
                .filter { (kind, value) ->
                    value != null && value != current[kind]
                }.keys
                .toList(),
            supplied,
        )
        val draftValues = baselineValues != null && baselineValues != fps.values
        run {
            val snapshot = approvals.snapshot(listOf(recipeName, programName, request.deployment))
            val objects =
                mapOf(
                    "text" to ("recipe" to recipeName),
                    "values" to ("values" to recipeName),
                    "program" to ("program" to programName),
                    "deployment" to ("deployment" to request.deployment),
                )
            val missing =
                current.keys.filter { kind ->
                    val (approvalKind, obj) = objects.getValue(kind)
                    !snapshot.approved(approvalKind, obj, current.getValue(kind))
                }
            val latest = objects.mapValues { (_, pair) -> snapshot.latestApproved(pair.first, pair.second) }
            if (baselineValues != null && !snapshot.approved("values", recipeName, baselineValues)) {
                stale(current + ("values" to baselineValues), listOf("values"), latest)
            }
            // D-185 / D-137: a text fp moved only by a toolchain bump is a rebuild, not a new approval — the latest
            // approved text row was given under another (recorded) toolchain and the current values are approved.
            val served = recipe.manifest.toolchain
            val rebuild =
                "text" in missing &&
                    "values" !in missing &&
                    served.isNotBlank() &&
                    snapshot.latestToolchain("recipe", recipeName).let { it != null && it != served }
            stale(
                current,
                if (draftValues) missing - "values" else missing,
                latest,
                if (rebuild) listOf("text") else emptyList(),
            )
        }
        val requested = OpenPort.resolve(executionBundle, recipe, program, request.port)
        val dry = request.dryRun == true || d.dryRun
        if (!dry && !d.debug && request.asOf != null && request.asOf != "now") {
            throw AutomationException(ErrorCode.AS_OF, "a replay asOf needs a debug deployment or a dry run")
        }
        val (asOf, asOfFromClock) = resolveAsOf(program, request.asOf, requested.eventAt)
        val port =
            requested.window?.let {
                requested.copy(
                    bounds =
                        window(
                            recipe,
                            programName,
                            it,
                            asOf,
                            asOfFromClock,
                            request.asOf ?: program.asOf ?: "run",
                        ),
                )
            } ?: requested
        val bindings =
            RecipeBindings.resolve(recipe.recipe, asOf, overrides(recipe, program)).let { resolved ->
                val bounds = port.bounds ?: return@let resolved
                // review-280 F5: a recipe parameter of the reserved names is the author's mistake, refused as such.
                val reserved = listOf(WINDOW_FROM, WINDOW_TO).filter { it in resolved }
                if (reserved.isNotEmpty()) {
                    throw AutomationException(
                        ErrorCode.PORT,
                        "recipe parameters $WINDOW_FROM/$WINDOW_TO are reserved on a window open",
                        buildJsonObject { put("reserved", JsonArray(reserved.map(::JsonPrimitive))) },
                    )
                }
                resolved +
                    mapOf(
                        WINDOW_FROM to BoundValue("datetime", bounds.from),
                        WINDOW_TO to BoundValue("datetime", bounds.to),
                    )
            }
        require(bindings.keys.none { it.startsWith("_au_port_") }) { "reserved port binding prefix in recipe" }
        val effectiveParameters = recipe.recipe.parameters.associate { it.name to bindings.getValue(it.name) }
        val sync = program.budgetSync?.duration() ?: syncDefault
        val batch = program.budgetBatch?.duration() ?: batchDefault
        require(!sync.isNegative && !sync.isZero) { "invalid sync budget" }
        val fulfilment = pinnedActions.values.any { AutomationScope.needsObligationLookup(it) }
        if (fulfilment && "er.entity.obligation" !in recipe.recipe.objectsRead) {
            throw AutomationException(ErrorCode.OUT_OF_SCOPE_READ, "obligation lookup requires declared ER scope")
        }
        val context =
            RunContext(
                UUID(0, 0),
                recipe,
                world.name,
                bundle.modelFp,
                identity,
                bindings,
                port.keys,
                d.readCeiling ?: 100_000,
                // ⚑AU-S31-4: the session's deadline is the ledger's — an on-event run lives by its sync budget.
                if (program.mode == org.tatrman.automation.ledger.ON_EVENT_MODE) sync else batch,
                allowRestrictedView = d.allowRestrictedView,
                detailLimit = detailLimit,
                detailLimits = detailLimits(recipe.recipe, pinnedActions, detailLimit),
                syncBudget = sync,
                obligationStorage =
                    if (fulfilment) {
                        org.tatrman.automation.apply.PreviewObligationStorage
                            .resolve(executionBundle, world.name)
                    } else {
                        null
                    },
                dryRun = dry,
                protocol = program.protocol,
                calendar =
                    org.tatrman.automation.apply.PreviewCalendar.plan(
                        executionBundle,
                        world.name,
                        recipe.recipe,
                        pinnedActions,
                    ),
                previewMetadata =
                    org.tatrman.automation.apply.PreviewMetadata(
                        pinnedActions,
                        executionBundle.entities,
                        executionCoverage.targets,
                        { obj -> executionBundle.prepared.index.isAutomationStdlib(obj) },
                        org.tatrman.automation.apply.PlanPlacement
                            .source(executionBundle, world.name, recipe),
                    ),
            )
        context.calendar?.let { calendar ->
            if ("${context.world}/${calendar.storage}" !in doorRoutes) {
                throw AutomationException(ErrorCode.DOOR_REFUSED, "no door route for the pinned calendar storage")
            }
        }
        if (port.keys != null &&
            port.keys.size > context.readCeiling
        ) {
            portRefused("port exceeds the deployment read ceiling")
        }
        val storedPort = port.bounds?.let { Watermark.port(it.from, it.to, it.windows, it.watermark) }
        val run =
            RunOpen(
                recipe = recipeName,
                program = programName,
                deployment = request.deployment,
                bundle = bundle.id,
                fpText = fps.text,
                fpValues = fps.values,
                fpProgram = programFp,
                fpDeployment = deploymentFp,
                modelFp = bundle.modelFp,
                // A window run stores its resolved bounds (the seal advances the watermark from them).
                port = storedPort ?: request.port,
                asOf = asOf,
                author = bundle.author,
                runAs = identity.principal,
                caller = caller.principal,
                callerSubject = caller.sub,
                origin = request.origin,
                dryRun = dry,
                governed = true,
                budgetSync = sync,
                budgetBatch = batch,
                mode = program.mode,
                engine =
                    engine?.let {
                        EngineColumns(
                            it.ref.instanceId,
                            it.ref.businessKey,
                            it.ref.deploymentId,
                            it.ref.taskId,
                            it.ref.answeredBy,
                            it.personVerified,
                        )
                    },
                identityProtocol = engine?.identityEntry(),
                idempotencyKey =
                    idempotency(
                        bundle,
                        request,
                        caller,
                        current,
                        asOf,
                        recipeName,
                        programName,
                        port,
                        dry,
                        previewAccess?.proof,
                    ),
                openingProtocol =
                    buildJsonObject {
                        put("event", "opened")
                        put("recipe", recipeName)
                        put("program", programName)
                        put("deployment", request.deployment)
                        put(
                            "fps",
                            buildJsonObject {
                                put("text", fps.text)
                                put("values", fps.values)
                                put("program", programFp)
                                put("deployment", deploymentFp)
                            },
                        )
                        put(
                            "effectiveParameters",
                            Json.encodeToJsonElement(
                                ProtocolRecorder.parameters(effectiveParameters),
                            ),
                        )
                        put("author", bundle.author)
                        put("port", request.port)
                        // review-280 F8: the evidence is the stored port's own window, so the two cannot drift.
                        storedPort?.let { put(Watermark.PORT_KEY, it.getValue(Watermark.PORT_KEY)) }
                        engine?.let { put("engine", it.protocol()) }
                        put("origin", request.origin)
                        put("bundle", bundle.id)
                        put("modelFp", bundle.modelFp)
                        put("asOf", asOf.toString())
                        put("caller", caller.principal)
                        put("runAs", identity.principal)
                        put("dryRun", dry)
                        program.protocol?.let { put("protocol", it) }
                        put("allowRestrictedView", d.allowRestrictedView)
                        put("readCeiling", context.readCeiling)
                        context.calendar?.let { calendar ->
                            putJsonObject("calendar") {
                                put("entity", calendar.entity)
                                put("storage", calendar.storage)
                                put("columns", JsonArray(calendar.columns.map { JsonPrimitive(it.name) }))
                                put("template", "runtime:calendar-snapshot/v1")
                            }
                        }
                        put("detailLimit", context.detailLimit)
                        put("detailLimits", JsonObject(context.detailLimits.mapValues { JsonPrimitive(it.value) }))
                        put("budgetSyncMs", sync.toMillis())
                        put("budgetBatchMs", batch.toMillis())
                        put("approvals", if (draftValues) "draft-values" else "required")
                    },
            )
        previewAccess?.confirm?.invoke()
        val claimed = claim(run)
        val id = claimed.runId
        val location = "/automation/runs/$id"
        return when (claimed) {
            is Claim.Replay ->
                OpenResult(
                    200,
                    OpenResponse(id.toString(), true, protocolRef = protocolRef(id), dryRun = claimed.dryRun),
                )
            is Claim.Running ->
                OpenResult(
                    202,
                    OpenResponse(
                        id.toString(),
                        false,
                        status = claimed.status.wire,
                        location = location,
                        dryRun = claimed.dryRun,
                    ),
                )
            is Claim.Claimed ->
                OpenResult(
                    201,
                    OpenResponse(id.toString(), false, "open", location, dryRun = dry),
                    context.copy(id = id, startedAt = claimed.startedAt),
                )
        }
    }

    /**
     * S3.5 (contract 1, 6): what an answer Open checks before it looks for the run it answers — the same served bundle,
     * recipe and deployment refusals as [open] (no program, grant or fingerprint resolution: the original run passed
     * them, and D-99 is checked at the decision), `engine.decision` approve-only, and `port.key` the key object.
     */
    fun answerTarget(
        recipeName: String,
        request: OpenRequest,
        verified: EngineRun,
    ): AnswerTarget {
        val ref = engineRun(request.engine, verified)?.ref
        checkNotNull(ref?.answeredBy) { "not an answer" }
        refuseIfPaused()
        if (request.bundle !=
            null
        ) {
            throw AutomationException(ErrorCode.BUNDLE, "engine runs cannot use preview bundles")
        }
        val bundle = served()
        bundle?.recipes?.get(recipeName)
            ?: throw AutomationException(ErrorCode.RECIPE, "no recipe $recipeName is served")
        val d =
            bundle.deployments[request.deployment]
                ?: throw AutomationException(ErrorCode.DEPLOYMENT, "no deployment ${request.deployment} is served")
        if (!d.enabled) throw AutomationException(ErrorCode.DISABLED, "deployment ${request.deployment} is disabled")
        if (ref.decision != null && ref.decision != AnswerRuns.APPROVE) {
            throw AutomationException(
                ErrorCode.ENGINE,
                "engine.decision ${ref.decision} is not supported: an answer approves (⚑AU-S35-2)",
                buildJsonObject { put("reason", "decision-unsupported") },
            )
        }
        val key =
            when (val value = request.port["key"]) {
                null -> keyRefused("key-missing", "an answer names the key it answers (port.key)")
                is JsonObject -> value.takeIf { it.isNotEmpty() } ?: keyRefused("key-not-object", "port.key is empty")
                else -> keyRefused("key-not-object", "port.key is the key object { keyColumn: value, … }, not $value")
            }
        if (request.idempotencyKey?.isBlank() == true) portRefused("idempotencyKey cannot be blank")
        return AnswerTarget(ref, key, recipeName, request.deployment)
    }

    private fun keyRefused(
        reason: String,
        message: String,
    ): Nothing = throw AutomationException(ErrorCode.PORT, message, buildJsonObject { put("reason", reason) })

    /** `503 paused`; also asked by [RunSessions] before an answer's engine round-trip (review-280 F4). */
    fun refuseIfPaused() {
        if (paused()) throw AutomationException(ErrorCode.PAUSED, "automation is paused")
    }

    /** An engine block's record: the verified one, or an unasserted one; an answer is never recorded unverified. */
    private fun engineRun(
        ref: EngineRef?,
        verified: EngineRun?,
    ): EngineRun? {
        ref ?: return null
        if (verified != null) {
            check(verified.ref == ref) { "the verified engine block is another request's" }
            return verified
        }
        if (ref.answeredBy != null) EngineRuns.unverified("the answer was not verified against the engine", ref)
        return EngineRun(ref, personVerified = null)
    }

    /**
     * D-143: the window's bounds. Count- and gap-closed windows need an event stream (v2) → `422 window-kind-gated`.
     * No explicit `from` = `[watermark, as_of)`, which the wet seal advances; an explicit one never advances it.
     * ✅R280-F (review-280 N2): a watermark window runs as of the clock only. Its `to` is what the seal advances to, so
     * a debug or fixed `as_of` would either move the watermark to an arbitrary instant or, kept off it, rerun the same
     * `[last_to, as_of)` on every open → `400 as-of`; a replay names its range with `{ window: { from } }`.
     */
    private fun window(
        recipe: LoadedRecipe,
        program: String,
        request: WindowRequest,
        asOf: Instant,
        asOfFromClock: Boolean,
        policy: String,
    ): WindowBounds {
        if (request.from == null && !asOfFromClock) {
            throw AutomationException(
                ErrorCode.AS_OF,
                "a watermark window runs as of now; give window.from for a replay",
                buildJsonObject {
                    put("asOf", asOf.toString())
                    put("policy", policy)
                },
            )
        }
        val declared =
            recipe.recipe.windows.map { w ->
                val context =
                    (w["context"] as? JsonPrimitive)?.contentOrNull ?: error("a manifest window has no context")
                context to ((w["over"] as? JsonPrimitive)?.contentOrNull ?: "")
            }
        if (declared.isEmpty()) portRefused("a windowed program's recipe declares no window")
        val gated = declared.filter { (_, over) -> over.startsWith("rows") || over.startsWith("gap") }
        if (gated.isNotEmpty()) {
            throw AutomationException(
                ErrorCode.WINDOW_KIND_GATED,
                "count- and gap-closed windows are not served (D-143)",
                buildJsonObject {
                    put("windows", JsonObject(gated.associate { (context, over) -> context to JsonPrimitive(over) }))
                },
            )
        }
        val names = declared.map { it.first }.distinct()
        val from = request.from ?: watermark(program, names)
        if (!from.isBefore(asOf)) portRefused("the window [$from, $asOf) is empty")
        return WindowBounds(from, asOf, names, watermark = request.from == null)
    }

    /** The run's `asOf`, and whether it is the clock's (✅R280-F: a watermark window needs the clock's). */
    private fun resolveAsOf(
        program: AutomationProgram,
        requested: String?,
        eventAt: Instant?,
    ): Pair<Instant, Boolean> {
        if (requested != null && requested != "now") return parseAsOf(requested) to false
        val policy = requested ?: program.asOf ?: "run"
        return when (policy) {
            "now", "run" -> clock.instant() to true
            "event" -> eventAt?.let { it to false } ?: (clock.instant() to true)
            else -> parseAsOf(policy) to false
        }
    }

    private fun parseAsOf(value: String): Instant =
        try {
            Instant.parse(value)
        } catch (_: java.time.DateTimeException) {
            throw AutomationException(ErrorCode.AS_OF, "asOf must be now or an instant with a UTC offset")
        }

    private fun overrides(
        recipe: LoadedRecipe,
        program: AutomationProgram,
    ): Map<String, BoundValue> =
        program.overrides.associate { (name, value) ->
            val parameter = recipe.recipe.parameters.single { it.name == name }
            // The same literal reader as recipe defaults, including exact decimals and declared duration units.
            val single =
                recipe.recipe.copy(
                    parameters = listOf(parameter.copy(value = Fingerprints.render(value))),
                    bindings = emptyList(),
                )
            name to RecipeBindings.resolve(single, Instant.EPOCH).getValue(name)
        }

    private fun idempotency(
        bundle: Bundle,
        request: OpenRequest,
        caller: Caller,
        fps: Map<String, String>,
        asOf: Instant,
        recipeName: String,
        programName: String,
        port: OpenPort,
        dry: Boolean,
        preview: ChangePreviewProof? = null,
    ): String {
        if (request.idempotencyKey != null &&
            request.idempotencyKey.isBlank()
        ) {
            portRefused("idempotencyKey cannot be blank")
        }
        val key =
            request.idempotencyKey?.let { JsonPrimitive(it) } ?: buildJsonObject {
                put("fingerprints", JsonObject(fps.mapValues { JsonPrimitive(it.value) }))
                put("deployment", request.deployment)
                put("recipe", recipeName)
                put("program", programName)
                put("port", port.canonical())
                put("asOf", asOf.toString())
                put("modelFp", bundle.modelFp)
            }
        // The ledger index is global. Namespace caller-supplied keys so another principal cannot claim a handle.
        // A wet run never replays a dry one. Dry material is unchanged, so existing dry keys keep replaying.
        val material =
            JsonArray(
                listOf(JsonPrimitive(caller.sub), JsonPrimitive(request.deployment), JsonPrimitive("open-v1"), key) +
                    when {
                        preview != null ->
                            listOf(
                                JsonPrimitive("preview"),
                                JsonPrimitive(preview.repositoryId),
                                JsonPrimitive(preview.changeId),
                                JsonPrimitive(preview.entitlementRevision),
                                JsonPrimitive(preview.head),
                                JsonPrimitive(caller.issuer),
                            )
                        dry -> emptyList()
                        else -> listOf(JsonPrimitive("auto"))
                    },
            )
        return org.tatrman.automation.ledger
            .idempotencyKey("open", material)
    }

    private fun stale(
        current: Map<String, String>,
        differs: List<String>,
        approved: Map<String, String?>,
        rebuild: List<String> = emptyList(),
    ) {
        if (differs.isEmpty()) return
        val recipeDiff = differs.filter { it == "text" || it == "values" }
        val group =
            if (recipeDiff.isNotEmpty()) {
                recipeDiff
            } else {
                listOf(
                    if ("program" in
                        differs
                    ) {
                        "program"
                    } else {
                        "deployment"
                    },
                )
            }
        val detail =
            buildJsonObject {
                put("differs", JsonArray(group.map(::JsonPrimitive)))
                put("approved", JsonObject(group.associateWith { approved[it]?.let(::JsonPrimitive) ?: JsonNull }))
                put("current", JsonObject(group.associateWith { JsonPrimitive(current.getValue(it)) }))
                if (rebuild.isNotEmpty()) put("rebuild", JsonArray(rebuild.map(::JsonPrimitive)))
            }
        if (recipeDiff.isNotEmpty()) {
            throw AutomationException(
                ErrorCode.RECIPE_STALE,
                "recipe fingerprint differs",
                detail,
            )
        }
        if ("program" in
            differs
        ) {
            throw AutomationException(ErrorCode.PROGRAM_STALE, "program fingerprint differs", detail)
        }
        throw AutomationException(ErrorCode.DEPLOYMENT_STALE, "deployment fingerprint differs", detail)
    }
}

/** D-143: the reserved bindings of a window run's `[from, to)`. */
const val WINDOW_FROM = "window_from"
const val WINDOW_TO = "window_to"

internal fun AutomationDuration.duration(): Duration {
    val millis =
        when (unit) {
            "ms", "millisecond", "milliseconds" -> amount
            "s", "second", "seconds" -> amount * 1000
            "m", "minute", "minutes" -> amount * 60_000
            "h", "hour", "hours" -> amount * 3_600_000
            "d", "day", "days" -> amount * 86_400_000
            else -> error("unsupported run budget unit $unit")
        }
    require(millis.isFinite() && millis >= 1 && millis < Long.MAX_VALUE.toDouble()) { "invalid run budget" }
    return Duration.ofMillis(millis.toLong())
}
