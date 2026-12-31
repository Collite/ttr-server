// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.auth0.jwt.JWT
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Approvables
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.bundle.GivenApproval
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.NeededApproval
import org.tatrman.automation.bundle.NeededApprovals
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.bundle.Typings
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.bundle.WorldScope
import org.tatrman.automation.delivery.CallbackMessage
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerCheck
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.GrantMap
import org.tatrman.automation.identity.IdentityDecl
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.unauthenticated
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.identity.WorkflowGrantDecl
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.WorkflowDeployment
import org.tatrman.ttr.metadata.model.WorkflowRunAs
import org.tatrman.ttr.metadata.model.WorldClient

/** Everything between a verified token and the run's row, but the claim itself. The first refusal is the answer. */
fun interface Admission {
    /** The client this token was issued to. What the three questions are answered from does not change between them. */
    fun client(caller: Caller): ClientAdmission

    /** What the served workflow or recipe [name] declares as the key of a request; null for one that is not known. */
    fun declaredKey(
        kind: String,
        name: String,
        key: JsonObject,
    ): JsonObject? = null
}

interface ClientAdmission {
    /** The client id in the realm: the scope of a request id. */
    val client: String

    /** The user the request is made for, from their own token; null when the request carries none. */
    fun user(token: String?): Caller?

    /** Not asked for a request id this client has used. */
    fun admit(
        request: RunRequest,
        user: Caller?,
    ): Admitted
}

/** What a run is started with. */
data class Admitted(
    val workflow: Workflow,
    val fingerprint: String? = null,
    val deployment: String? = null,
    val mode: String? = null,
    /** The named identity it runs as; null when it runs as a person or as its caller. */
    val identity: String? = null,
    /** Where and as whom, for the run's row; null only where nothing is declared. */
    val acts: RunsAs? = null,
    /** The user who takes part in the run; who else the request was made for is not kept. */
    val user: Caller? = null,
    val dryRun: Boolean = false,
    /** The grant that let the caller in, and the deployment as the model declares it: for the run's protocol. */
    val grant: WorkflowGrantDecl? = null,
    val settings: WorkflowDeployment? = null,
    /** Every piece the run uses, with its fingerprint and who approved it, for the protocol. */
    val pieces: JsonArray = JsonArray(emptyList()),
    /** Null for a run of what is served. */
    val trial: Trial? = null,
    /** The share of each route's decisions that a person looks at, a decimal as the model writes it. */
    val review: Map<String, String> = emptyMap(),
)

/**
 * The client a verified token was issued to; null when the token names none. It is the scope of a request id: two
 * clients may use the same one.
 */
internal fun Caller.client(): String? =
    JWT.decode(token).let { it.getClaim("azp").asString() ?: it.getClaim("client_id").asString() }?.ifBlank { null }

fun Caller.requireClient(): String =
    client() ?: throw RequestRefused(RequestErrorCode.CLIENT_UNKNOWN, "the token names no client")

/** A client as a [world] of the [bundle] declares it. */
internal data class DeclaredClient(
    val bundle: Bundle,
    val world: WorldScope,
    val declared: WorldClient,
)

/** What the served bundle says of the client [id]. No two worlds of a bundle name one client: the load refuses it. */
internal fun (() -> Bundle?).declaring(id: String): DeclaredClient {
    val bundle = this() ?: throw RequestRefused(RequestErrorCode.BUNDLE_NOT_LOADED, "this replica serves no bundle yet")
    return bundle.worlds.values.firstNotNullOfOrNull { w ->
        w.clients.firstOrNull { it.keycloakClient == id }?.let { DeclaredClient(bundle, w, it) }
    } ?: throw RequestRefused(RequestErrorCode.CLIENT_UNKNOWN, "the client $id is not declared")
}

/** The person for whom this client asks, by their own [token]; refused when it may not, or the token is no person's. */
internal fun DeclaredClient.person(
    token: String,
    callers: CallerVerifier,
): Caller {
    if (!declared.mayImpersonate) {
        throw RequestRefused(
            RequestErrorCode.IMPERSONATION_NOT_ALLOWED,
            "the client ${declared.qname.name} may not ask on behalf of a user",
        )
    }
    val user =
        when (val check = callers.checkToken(token)) {
            is CallerCheck.Refused -> throw unauthenticated(check.reason, "the user's token is not valid")
            is CallerCheck.Verified -> check.caller
        }
    // Otherwise a client could give its own token as the user's and pass for a person.
    if (user.kind != TokenKind.PERSON) {
        throw RequestRefused(
            RequestErrorCode.USER_NOT_ALLOWED,
            "the user's token is a service's, not a person's own",
            buildJsonObject { put("reason", "not_a_person") },
        )
    }
    return user
}

/** Admission by what the served bundle declares. Of a trial the preview has the pieces, and nothing else. */
class ServedAdmission(
    private val served: () -> Bundle?,
    private val performers: Performers,
    private val approvals: ApprovalReader,
    private val callers: CallerVerifier,
    private val previews: PreviewSlots,
) : Admission {
    override fun client(caller: Caller): ClientAdmission {
        val id = caller.requireClient()
        val (bundle, world, declared) = served.declaring(id)
        return OfClient(id, caller, bundle, world, declared)
    }

    override fun declaredKey(
        kind: String,
        name: String,
        key: JsonObject,
    ): JsonObject? {
        val piece = served()?.pieces?.get(name)?.takeIf { it.manifest.kind == kind } ?: return null
        val runs = if (kind == PieceManifest.RECIPE) SingleRecipe.of(piece, keyed = key.isNotEmpty()) else piece
        return runs.manifest.workflow?.request
    }

    private inner class OfClient(
        override val client: String,
        private val caller: Caller,
        private val bundle: Bundle,
        private val world: WorldScope,
        private val declared: WorldClient,
    ) : ClientAdmission {
        private val grants = GrantMap(world.grants, world.identities, world.roles, world.workflowGrants)

        override fun user(token: String?): Caller? {
            if (token == null) return null
            val user = DeclaredClient(bundle, world, declared).person(token, callers)
            if (declared.userRoles.orEmpty().none { grants.holds(user, it) }) {
                throw RequestRefused(
                    RequestErrorCode.USER_NOT_ALLOWED,
                    "the user holds none of the roles the client ${declared.qname.name} asks for",
                )
            }
            return user
        }

        override fun admit(
            request: RunRequest,
            user: Caller?,
        ): Admitted {
            val trial = previews.of(request, user)
            // What is decided is taken from here; who may ask, and as whom it runs, from the served bundle.
            val decides = trial?.access?.bundle ?: bundle
            val (piece, deployment) = deployed(request, decides)
            // An empty key asks for every candidate that the recipe finds.
            val runs = if (request.recipe == null) piece else SingleRecipe.of(piece, keyed = request.key.isNotEmpty())
            WorkflowPieces.unsupported(decides, runs, performers)?.let { throw it }
            // A request can make its run dry, never the other way.
            val dryRun = deployment.dryRun || request.dryRun
            val takingPart = takingPart(deployment, user, dryRun)
            val grant = granted(piece, deployment)
            val identity = identity(deployment)
            val pieces = approved(piece, deployment, decides)
            checkKey(runs, request)
            request.callback?.let { checkCallback(it) }
            return Admitted(
                workflow =
                    checkNotNull(if (runs === piece) piece.workflow(decides.id) else SingleRecipe.workflow(decides.id))
                        .copy(deadline = deployment.deadline?.let(BundleLoader::duration)),
                fingerprint = piece.manifest.fingerprints.text,
                deployment = deployment.qname.name,
                mode = mode(deployment.runAs),
                identity = identity?.name,
                acts = RunsAs(world.name, identity?.principal, identity?.credential, deployment.userGatesWrites),
                user = takingPart,
                dryRun = dryRun,
                grant = grant,
                settings = deployment,
                pieces = pieces,
                trial = trial,
                review = bundle.reviewRates[deployment.qname.name].orEmpty(),
            )
        }

        /** The piece in [decides], and its deployment as it is served. */
        private fun deployed(
            request: RunRequest,
            decides: Bundle,
        ): Pair<LoadedPiece, WorkflowDeployment> {
            val kind = if (request.recipe == null) PieceManifest.WORKFLOW else PieceManifest.RECIPE
            val name = checkNotNull(request.recipe ?: request.workflow)
            val piece =
                decides.pieces[name]?.takeIf { it.manifest.kind == kind } ?: unknown("no $kind $name is served")
            val enabled =
                world.workflowDeployments.filter {
                    it.enabled && (if (kind == PieceManifest.WORKFLOW) it.workflow else it.recipe) == name
                }
            val deployment =
                if (request.deployment != null) {
                    enabled.firstOrNull { it.qname.name == request.deployment }
                        ?: unknown("the $kind $name has no enabled deployment ${request.deployment}")
                } else {
                    enabled.singleOrNull()
                        ?: unknown(
                            if (enabled.isEmpty()) {
                                "the $kind $name has no enabled deployment"
                            } else {
                                "the $kind $name has several enabled deployments; the request must name one"
                            },
                        )
                }
            return piece to deployment
        }

        private fun unknown(message: String): Nothing = throw RequestRefused(RequestErrorCode.WORKFLOW_UNKNOWN, message)

        /** The user who takes part in the run: null as well where the deployment has no part for the one there is. */
        private fun takingPart(
            deployment: WorkflowDeployment,
            user: Caller?,
            dryRun: Boolean,
        ): Caller? {
            val name = deployment.qname.name
            return when (deployment.runAs) {
                WorkflowRunAs.OnBehalfOf ->
                    user ?: throw RequestRefused(
                        RequestErrorCode.USER_REQUIRED,
                        "the deployment $name runs on behalf of a user, and the request names none",
                    )
                is WorkflowRunAs.Identity ->
                    when {
                        user == null || deployment.userGatesWrites -> user
                        // A dry run writes nothing, so there is nothing the user could be asked about.
                        dryRun -> null
                        else -> throw RequestRefused(
                            RequestErrorCode.USER_NOT_ACCEPTED,
                            "the deployment $name takes no request on behalf of a user",
                        )
                    }
                WorkflowRunAs.Caller, WorkflowRunAs.Author -> null
            }
        }

        /**
         * A grant opens the deployments whose `run_as` is its `as`, and no others. What runs inside the workflow needs no
         * grant of its own.
         */
        private fun granted(
            piece: LoadedPiece,
            deployment: WorkflowDeployment,
        ): WorkflowGrantDecl {
            val runAs = BundleLoader.runAs(deployment.runAs)
            val kind = piece.manifest.kind
            return grants.workflowGrant(caller, piece.name, runAs, kind)
                ?: noGrant("no grant lets ${caller.principal} run the $kind ${piece.name} as ${runAs.wire}")
        }

        /** The identity the run gets, null when it runs as its caller or on behalf of its user. */
        private fun identity(deployment: WorkflowDeployment): IdentityDecl? =
            when (val runAs = BundleLoader.runAs(deployment.runAs)) {
                is RunAsRef.Named ->
                    world.identities.firstOrNull { it.name == runAs.identity }
                        ?: noGrant("the world ${world.name} has no identity ${runAs.identity}")
                // Only where the author is an identity of the world.
                RunAsRef.Author ->
                    world.identities.firstOrNull { it.principal == bundle.author }
                        ?: noGrant("the author of the served bundle is no identity of the world")
                // As a person or a client: whom, the run's row says.
                RunAsRef.Caller, RunAsRef.OnBehalfOf -> null
            }

        private fun noGrant(message: String): Nothing = throw RequestRefused(RequestErrorCode.NO_GRANT, message)

        /**
         * Every piece the run uses, as it is approved; refused when one is not. Of what a preview changed no approval is
         * asked: a trial is what comes before one. But it does send live texts, so an LLM call that the preview changed
         * may only go to a model that an approved call of the served bundle asks.
         */
        private fun approved(
            piece: LoadedPiece,
            deployment: WorkflowDeployment,
            decides: Bundle,
        ): JsonArray {
            val asked = NeededApprovals.piecesOf(deployment, decides) + NeededApprovals.itself(deployment, bundle)
            val same = if (decides === bundle) asked.toSet() else NeededApprovals.ofAll(bundle) + asked.last()
            val calls = if (decides === bundle) emptyList() else same.filter { it.kind == NeededApprovals.LLM_CALL }
            val given = approvals.snapshot((asked + calls).map { it.name }.distinct())
            val models by lazy { bundle.approvedModels(calls, given) }

            fun needed(piece: NeededApproval) =
                piece in same || (piece.kind == NeededApprovals.LLM_CALL && decides.modelOf(piece) !in models)
            val missing =
                asked.firstOrNull {
                    !it.served || (needed(it) && !given.approved(it.kind, it.name, it.fingerprint))
                }
                    ?: return JsonArray(
                        asked.map {
                            pin(
                                it.kind,
                                it.name,
                                it.fingerprint,
                                given.given(it.kind, it.name, it.fingerprint),
                            )
                        } +
                            NeededApprovals
                                .covered(
                                    piece,
                                    decides.pieces,
                                ).map { pin(it.kind, it.name, it.fingerprint, null) },
                    )
            throw RequestRefused(
                RequestErrorCode.NOT_APPROVED,
                when {
                    !missing.served ->
                        "the ${missing.kind} ${missing.name} is not served as the piece that uses it names it"
                    missing in same -> "the ${missing.kind} ${missing.name} is not approved as it is served"
                    else ->
                        "the ${missing.kind} ${missing.name} asks a model that no approved call of the served " +
                            "bundle asks"
                },
                buildJsonObject {
                    put("kind", missing.kind)
                    put("name", missing.name)
                    put("fingerprint", missing.fingerprint)
                    // By whom and why is for those who approve, and this answer is for every client.
                    given.withdrawn(missing.kind, missing.name, missing.fingerprint)?.let { gone ->
                        putJsonObject("withdrawn") { put("at", "${gone.at}") }
                        return@buildJsonObject
                    }
                    // An update of the compiler gives a piece that nobody has changed another fingerprint.
                    val before = given.latest(missing.kind, missing.name)?.toolchain
                    val now =
                        missing.takeIf { it.served }?.let {
                            Approvables.toolchain(it.kind, it.name, it.fingerprint, decides)
                        }
                    if (before != null && now != null) {
                        put("approvedWith", before)
                        put("compiledWith", now)
                    }
                },
            )
        }

        private fun pin(
            kind: String,
            name: String,
            fingerprint: String,
            approval: GivenApproval?,
        ): JsonObject =
            buildJsonObject {
                put("kind", kind)
                put("name", name)
                put("fingerprint", fingerprint)
                approval?.let {
                    put(
                        "approval",
                        buildJsonObject {
                            put("by", it.by)
                            put("at", it.at.toString())
                        },
                    )
                }
            }

        private fun checkKey(
            runs: LoadedPiece,
            request: RunRequest,
        ) {
            val problems = RequestKey.problems(checkNotNull(runs.manifest.workflow).request, request.key)
            if (problems.isEmpty()) return
            throw RequestRefused(
                RequestErrorCode.KEY_INVALID,
                if (request.recipe == null) {
                    "the key does not fit the request the workflow declares: "
                } else {
                    "the key is not the recipe's, which has all of its columns or none: "
                } + problems.joinToString("; "),
                buildJsonObject { put("problems", JsonArray(problems.map(::JsonPrimitive))) },
            )
        }

        private fun checkCallback(callback: RunRequest.Callback) {
            if (declared.delivery != "callback") {
                throw RequestRefused(
                    RequestErrorCode.CALLBACK_ADDRESS_NOT_ALLOWED,
                    "the client ${declared.qname.name} fetches its results; it is sent none",
                    buildJsonObject { put("delivery", declared.delivery) },
                )
            }
            if (CallbackAddress.hasQuery(callback.address)) {
                throw RequestRefused(
                    RequestErrorCode.CALLBACK_ADDRESS_NOT_ALLOWED,
                    "the callback's address has a query; it is stored and shown to operators, so it may have none",
                    buildJsonObject { put("reason", "query") },
                )
            }
            if (declared.callbackAddresses.none { CallbackAddress.isUnder(callback.address, it) }) {
                throw RequestRefused(
                    RequestErrorCode.CALLBACK_ADDRESS_NOT_ALLOWED,
                    "the callback's address is under none the client ${declared.qname.name} may use",
                )
            }
            if (declared.callbackFormat == CallbackMessage.CAMUNDA && callback.correlation.isNullOrBlank()) {
                RunRequest.refuse("callback.correlation is required: it names the process that waits for the result")
            }
        }
    }

    private companion object {
        fun mode(runAs: WorkflowRunAs): String =
            when (runAs) {
                is WorkflowRunAs.Identity -> "identity"
                WorkflowRunAs.OnBehalfOf -> "on_behalf_of"
                WorkflowRunAs.Caller -> "caller"
                WorkflowRunAs.Author -> "author"
            }
    }
}

/** A workflow together with every workflow it runs. */
internal object WorkflowPieces {
    /** The workflow, then those it runs, each once. The load has checked that they are there. */
    private fun withCalled(
        bundle: Bundle,
        piece: LoadedPiece,
        prefix: String = "",
        seen: MutableSet<String> = mutableSetOf(),
    ): List<Pair<String, LoadedPiece>> {
        if (!seen.add(piece.name)) return emptyList()
        return listOf(prefix to piece) +
            piece.steps.filter { it.kind == WorkflowStep.DO }.flatMap { step ->
                withCalled(
                    bundle,
                    bundle.pieces.getValue(checkNotNull(step.workflow).name),
                    "$prefix${step.path}/",
                    seen,
                )
            }
    }

    /**
     * The refusal of a workflow with a value whose type cannot be read, for a run would find it out after its writes, or
     * with a step that cannot be performed: its own, or one of a workflow it runs. A call that
     * is answered later is not built, whatever the performers say: it would be sent again when its answer comes.
     */
    fun unsupported(
        bundle: Bundle,
        piece: LoadedPiece,
        performers: Performers,
    ): RequestRefused? {
        for ((prefix, p) in withCalled(bundle, piece)) {
            p.unreadable.firstOrNull()?.let { value ->
                return RequestRefused(
                    RequestErrorCode.WORKFLOW_NOT_SUPPORTED,
                    "this version of the service cannot read how the workflow ${p.name} declares $value",
                    buildJsonObject {
                        put("workflow", p.name)
                        put("field", value)
                    },
                )
            }
            for (step in p.steps) {
                val lacks =
                    when {
                        step.mode != null && step.mode != "sync" -> "a call that is answered later cannot be made yet"
                        else -> performers.within(bundle).lacks(p, step)
                    } ?: continue
                val path = prefix + (step.path ?: step.name ?: step.id)
                return RequestRefused(
                    RequestErrorCode.WORKFLOW_NOT_SUPPORTED,
                    "this version of the service cannot perform the step $path: $lacks",
                    buildJsonObject {
                        put("step", path)
                        put("lacks", lacks)
                    },
                )
            }
        }
        return null
    }
}

/** The models that those of the LLM [calls] of this bundle ask which are [approved]: they get live texts already. */
internal fun Bundle.approvedModels(
    calls: Collection<NeededApproval>,
    approved: ApprovalReader,
): Set<String> =
    calls
        .filter { approved.approved(it.kind, it.name, it.fingerprint) }
        .mapNotNull { modelOf(it) }
        .toSet()

/** The model that [call] asks; null when nothing here says it. Its fingerprint covers it, so there is one at most. */
private fun Bundle.modelOf(call: NeededApproval): String? =
    pieces.values.mapNotNull { it.recipe }.firstNotNullOfOrNull { recipe ->
        recipe.recipe.llmCalls
            .firstOrNull { it.llmCall.name == call.name && it.llmCall.fingerprint == call.fingerprint }
            ?.let { recipe.llmTexts[it.island]?.model }
    } ?: model.schemas.values.filterIsInstance<AutomationSchema>().firstNotNullOfOrNull { automation ->
        // A step's call stands in the model alone.
        automation.llmCalls
            .firstOrNull { it.qname.name == call.name && Typings.fingerprint(automation, it) == call.fingerprint }
            ?.model
    }
