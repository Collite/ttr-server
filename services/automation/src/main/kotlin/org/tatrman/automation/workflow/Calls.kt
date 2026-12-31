// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.journal.query
import org.tatrman.automation.query.ModelQueries
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.staging.StagingStore
import org.tatrman.ttr.metadata.model.AutomationOperation
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** What holds for a call that says nothing else itself. */
data class CallDefaults(
    val retry: Int = 3,
    val timeout: Duration = Duration.ofSeconds(120),
)

/** What the service carries out: values, calls of a query, of a procedure and of an LLM, and decisions. */
class ServicePerformers(
    private val queries: QueryCall,
    private val defaults: CallDefaults,
    /** Null where nothing can decide, as in a spec without one. */
    private val decide: DecideStep? = null,
    private val procedures: ProcedureCall? = null,
    override val maxRounds: Int = WorkflowConfig.MAX_ROUNDS,
    /** What the sets that one expression reads may hold in the heap. */
    private val maxHeldBytes: Long = Long.MAX_VALUE,
    /** Null where no LLM gateway is set up. */
    typist: Typists? = null,
) : Performers by ValuePerformers {
    private val llm = typist?.let { LlmStep(it, queries.staging) }

    override val sets: StagingStore get() = queries.staging

    override fun within(bundle: Bundle): Performers = InBundle(bundle)

    override fun raw(
        asked: JsonObject,
        call: StepCall,
    ): StepAnswer {
        val request = RawRequest.stored(asked)
        val scope = RunScopes.raw(EngineInternals.connection(), call.run, request.world)
        return checkNotNull(procedures).perform(request, scope, call, defaults.retry, defaults.timeout)
    }

    /** An operation is looked up in the model of the bundle a run is pinned to. */
    private inner class InBundle(
        private val bundle: Bundle,
    ) : Performers by ValuePerformers {
        override fun of(kind: String): Performer =
            when (kind) {
                WorkflowStep.CALL -> Performer(::call)
                WorkflowStep.DECIDE ->
                    decide?.let { d -> Performer { place, step, call -> d.perform(bundle, place, step, call) } }
                        ?: ValuePerformers.of(kind)
                else -> ValuePerformers.of(kind, maxRounds, maxHeldBytes)
            }

        override val maxRounds: Int get() = this@ServicePerformers.maxRounds

        override fun counts(kind: String) = kind == WorkflowStep.CALL

        override fun evaluates(
            run: UUID,
            piece: LoadedPiece,
            step: WorkflowStep,
        ): Evaluated? {
            val recipe = step.recipe?.takeIf { step.kind == WorkflowStep.DECIDE }
            if (recipe == null && ValuePerformers.sets(step).isEmpty()) return null
            val reader =
                try {
                    RunScopes.read(EngineInternals.connection(), run, bundle).let {
                        Evaluated.Reader(it.world, it.identity.principal)
                    }
                } catch (_: ValueException) {
                    // It reads nothing: its step fails by the same words.
                    return null
                }
            if (recipe == null) {
                // How large the sets are is known by the steps that answer them, and by whose rows those read.
                val text = listOf(piece.name, piece.manifest.fingerprints.text, bundle.modelFp)
                return Evaluated("", text, keyed = false, reader, step = checkNotNull(step.name))
            }
            return Evaluated(
                recipe.name,
                listOf(recipe.fingerprint, bundle.modelFp),
                keyed = !step.key.isNullOrEmpty(),
                reader,
                given = step.given.orEmpty().map { (name, from) -> "$name=${piece.name}/$from" },
            )
        }

        override fun lacks(
            piece: LoadedPiece,
            step: WorkflowStep,
        ): String? {
            if (step.kind ==
                WorkflowStep.DECIDE
            ) {
                return if (decide == null) NO_SINK else decide.lacks(bundle, piece, step)
            }
            if (step.kind != WorkflowStep.CALL) return ValuePerformers.lacks(piece, step)
            val operation = bundle.operation(step.operation)
            val kind = operation?.operationKind
            bundle.model.ambiguous(step.operation)?.let { return it }
            return when {
                kind == PROCEDURE && procedures != null ->
                    procedures.lacks(bundle, checkNotNull(operation), piece, step)
                        ?: ValuePerformers.unreadable(piece, step)
                kind == LLM && llm == null ->
                    "the operation ${step.operation} asks an LLM, and no LLM gateway is set up"
                kind == LLM ->
                    LlmStep.lacks(bundle, checkNotNull(operation), piece, step)
                        ?: ValuePerformers.unreadable(piece, step)
                kind == "http" -> "the operation ${step.operation} calls a web service, and none can be called yet"
                kind == "golem" -> "the operation ${step.operation} asks an agent, and none can be asked yet"
                kind != QUERY -> "a call of the operation ${step.operation} (${kind ?: "unknown"}) cannot be made yet"
                step.writes != false -> "a query that writes cannot be made"
                step.needsApproval -> "a query is not approved by anybody"
                else -> language(checkNotNull(operation)) ?: ValuePerformers.unreadable(piece, step)
            }
        }

        /** Needs nothing of the bundle. */
        override fun raw(
            asked: JsonObject,
            call: StepCall,
        ): StepAnswer = this@ServicePerformers.raw(asked, call)

        private fun language(operation: AutomationOperation): String? =
            try {
                ModelQueries.unreadable(
                    ModelQueries.named(bundle, checkNotNull(operation.query) { "it names no query" }),
                )
            } catch (e: AutomationException) {
                e.message
            }

        private fun call(
            place: Place,
            step: WorkflowStep,
            call: StepCall,
        ): StepAnswer {
            val operation = checkNotNull(bundle.operation(step.operation)) { "no operation ${step.operation}" }
            val limit = step.timeout?.duration() ?: defaults.timeout
            val sends = step.sends ?: defaults.retry
            if (operation.operationKind == PROCEDURE) {
                return checkNotNull(procedures).perform(bundle, operation, place, step, call, sends, limit)
            }
            if (operation.operationKind == LLM) {
                return checkNotNull(llm).perform(bundle, operation, place, step, call, limit)
            }
            var inputs: Map<String, JsonElement> = emptyMap()
            val answer =
                try {
                    val c = EngineInternals.connection()
                    val references = step.input.orEmpty().mapValues { (_, input) -> Reference(place.piece, input.ref) }
                    val values = RunValues.read(c, call.run, place, references.values)
                    inputs = references.mapValues { (_, reference) -> values.getValue(reference) }
                    val arguments = references.mapValues { (name, r) -> argument(r, inputs.getValue(name)) }
                    val scope = RunScopes.read(c, call.run, bundle)
                    Sends(sends, limit, repeatable = true, write = false)
                        .perform(call.sends(null)) { attempt, rest ->
                            queries.send(bundle, operation, step, call.path, scope, arguments, attempt, rest)
                        }
                } catch (e: ValueException) {
                    StepAnswer.Failed(checkNotNull(e.message), e.code)
                }
            return answer.saying("inputs", JsonObject(inputs))
        }
    }

    private companion object {
        const val QUERY = "query"
        const val PROCEDURE = "procedure"
        const val LLM = "llm"
        const val NO_SINK = "nothing says where its verdicts go"
    }
}

/** The tag a value of each type travels under at the door. */
internal val ValueType.tag: String
    get() =
        when (this) {
            ValueType.INTEGER -> "int"
            ValueType.NUMBER -> "decimal"
            ValueType.FLOAT -> "float"
            ValueType.BOOLEAN -> "bool"
            ValueType.TEXT -> "text"
            ValueType.DATE -> "date"
            ValueType.TIME -> "timestamp"
        }

internal fun argument(
    reference: Reference,
    value: JsonElement,
): BoundValue = BoundValue(checkNotNull(reference.type).tag, ValuePerformers.bound(reference, value).value)

internal fun StepAnswer.saying(
    name: String,
    value: JsonElement,
): StepAnswer {
    val all = JsonObject(evaluation.orEmpty() + (name to value))
    return when (this) {
        is StepAnswer.Done -> copy(evaluation = all)
        is StepAnswer.Failed -> copy(evaluation = all)
        is StepAnswer.Wrote -> copy(evaluation = all)
        is StepAnswer.NotSent -> copy(evaluation = all)
        is StepAnswer.NeedsApproval -> copy(evaluation = all)
        is StepAnswer.Settled -> this
    }
}

/** Where a run calls and as whom, as the served bundle had it when the run was admitted. */
data class RunsAs(
    val world: String,
    /** The identity's; null for a run as a person or as its caller. */
    val principal: String?,
    /** The name of the identity's credential, never its value. */
    val credential: String?,
    val userGatesWrites: Boolean,
)

/** Where a run calls and as whom, from what was stored when it was admitted: never from a token. */
internal object RunScopes {
    fun read(
        c: Connection,
        run: UUID,
        bundle: Bundle,
    ): CallScope =
        c
            .query(
                "SELECT deployment, mode, identity, caller_principal, caller_roles::text, user_principal, " +
                    "user_roles::text, client, world, acts_as, credential, user_gates_writes " +
                    "FROM automation.runs WHERE id = ?",
                run,
            ) { r ->
                val stored =
                    StoredRun(
                        r.getString(1),
                        r.getString(2),
                        r.getString(3),
                        person(r.getString(4), r.getString(5)),
                        r.getString(6)?.let { person(it, r.getString(7)) },
                        r.getString(8),
                        r.getString(9)?.let { RunsAs(it, r.getString(10), r.getString(11), r.getBoolean(12)) },
                    )
                of(run, { bundle }, stored)
            }.single()

    /** [mode] is the deployment's `run_as`, [identity] the name of an identity of its world, or null. */
    class StoredRun(
        val deployment: String?,
        val mode: String?,
        val identity: String?,
        val caller: Caller,
        val user: Caller?,
        val client: String? = null,
        /** Null for a direct call, and for a run from before it was stored. */
        val acts: RunsAs? = null,
    )

    /** Of a raw call, which goes as its caller to the [world] it names. */
    fun raw(
        c: Connection,
        run: UUID,
        world: String,
    ): CallScope {
        val caller =
            c
                .query("SELECT caller_principal, caller_roles::text FROM automation.runs WHERE id = ?", run) {
                    person(it.getString(1), it.getString(2))
                }.single()
        return CallScope(run, world, RunIdentity(caller, RunAsRef.Caller, caller.principal, credential = null))
    }

    /** [bundle] is asked only when the run's row does not say it. */
    fun of(
        run: UUID,
        bundle: () -> Bundle,
        stored: StoredRun,
    ): CallScope {
        val acts = stored.acts ?: declared(bundle(), stored)
        val identity =
            when (stored.mode) {
                "identity", "author" -> {
                    val name = stored.identity
                    if (name == null || acts.principal == null) nobody()
                    val runAs = if (stored.mode == "author") RunAsRef.Author else RunAsRef.Named(name)
                    RunIdentity(stored.caller, runAs, acts.principal, acts.credential)
                }
                "on_behalf_of" -> {
                    val user =
                        stored.user
                            ?: throw ValueException("the run is on behalf of a user and has none", FailureCode.OWN)
                    RunIdentity(user, RunAsRef.Caller, user.principal, credential = null)
                }
                "caller" -> RunIdentity(stored.caller, RunAsRef.Caller, stored.caller.principal, credential = null)
                else -> nobody()
            }
        val forUser = stored.mode == "on_behalf_of"
        val gate = stored.user?.takeIf { acts.userGatesWrites && !forUser }
        return CallScope(
            run,
            acts.world,
            identity,
            gate?.let { RunIdentity(it, RunAsRef.Caller, it.principal, credential = null) },
            forUser,
        )
    }

    private fun nobody(): Nothing = throw ValueException("the run does not say whom it runs as", FailureCode.OWN)

    /** A run without a deployment is a direct call: its world is the one that declares the client. */
    private fun declared(
        bundle: Bundle,
        stored: StoredRun,
    ): RunsAs {
        val world =
            bundle.worlds.values.singleOrNull { w ->
                if (stored.deployment == null) {
                    w.clients.any { it.keycloakClient == stored.client }
                } else {
                    w.workflowDeployments.any { it.qname.name == stored.deployment }
                }
            } ?: throw ValueException(
                stored.deployment?.let { "no world of the run's bundle declares its deployment $it" }
                    ?: "no world of the run's bundle declares its client ${stored.client}",
                FailureCode.OWN,
            )
        val named =
            if (stored.mode == "identity" || stored.mode == "author") {
                world.identities.firstOrNull { it.name == stored.identity }
                    ?: throw ValueException(
                        "the world ${world.name} has no identity ${stored.identity}",
                        FailureCode.OWN,
                    )
            } else {
                null
            }
        val gates = world.workflowDeployments.any { it.qname.name == stored.deployment && it.userGatesWrites }
        return RunsAs(world.name, named?.principal, named?.credential, gates)
    }

    private fun person(
        principal: String,
        roles: String?,
    ) = Caller(
        sub = principal,
        principal = principal,
        roles =
            roles
                ?.let { Json.parseToJsonElement(it).jsonArray.map { role -> role.jsonPrimitive.content } }
                .orEmpty()
                .toSet(),
        kind = TokenKind.SERVICE,
        token = "",
    )
}
