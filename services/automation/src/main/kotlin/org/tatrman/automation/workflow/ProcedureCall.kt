// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.journal.storable
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.NamedType
import org.tatrman.automation.runner.NamedValue
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.RowSchemaRecord
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** What a step's entry of the protocol has of the outputs that came back and did not fit: why, by their names. */
internal const val UNREAD = "unread"

/** Sends a call whose operation is a stored procedure that writes. */
class ProcedureCall(
    private val door: Door,
    /** The door's own, by `<world>/<connection>`: the protocol of a step names where its call went. */
    private val routes: Map<String, ProcedureRoute>,
) {
    /** Why the step cannot be performed; null when it can. */
    internal fun lacks(
        bundle: Bundle,
        operation: AutomationOperation,
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? =
        when {
            step.writes != true -> "a procedure that writes nothing cannot be called yet"
            operation.request != null && bundle.rowSchema(operation, operation.request) == null ->
                "the model does not declare the request ${operation.request} of the operation ${step.operation}"
            else ->
                Outputs.columns(step).keys.firstOrNull { Answered(piece, step, null).type(it) == null }?.let {
                    "the operation ${step.operation} answers $it, which is not a single value"
                }
        }

    /** [retry] and [limit] hold for all sends of the entry together. */
    internal fun perform(
        bundle: Bundle,
        operation: AutomationOperation,
        place: Place,
        step: WorkflowStep,
        call: StepCall,
        retry: Int,
        limit: Duration,
    ): StepAnswer {
        if (step.needsApproval) return proposed(bundle, operation, place, step, call)
        val key = operation.idempotency?.let { "${call.run}/${call.path}" }
        var inputs: Map<String, JsonElement> = emptyMap()
        val c = EngineInternals.connection()
        // A value that cannot be read must not look like a write that may have happened: it is said by the send.
        val prepared =
            runCatching {
                val references = step.input.orEmpty().mapValues { (_, input) -> Reference(place.piece, input.ref) }
                val values = RunValues.read(c, call.run, place, references.values)
                inputs = references.mapValues { (_, reference) -> values.getValue(reference) }
                val given =
                    references.map { (name, reference) ->
                        val bound = argument(reference, inputs.getValue(name))
                        NamedValue(name, bound.type, bound.value)
                    }
                Prepared(
                    RunScopes.read(c, call.run, bundle),
                    arguments(bundle.rowSchema(operation, operation.request), given, operation.idempotency, key),
                )
            }.onFailure { if (it !is ValueException) throw it }
        val target =
            Target(
                connection = checkNotNull(operation.connection) { "it names no connection" },
                procedure = checkNotNull(operation.procedure) { "it names no procedure" },
                code = operation.codeOut(),
                outcomes = Outcomes(operation.returns, operation.onError),
                answered = Answered(place.piece, step, operation.codeOut()),
            )
        val sends = Sends(retry, limit, repeatable = step.retryable == true && key != null, write = true)
        return send(target, prepared, call, key, sends).saying("inputs", JsonObject(inputs))
    }

    /** Nothing leaves: the answer is what the write would be sent with. */
    private fun proposed(
        bundle: Bundle,
        operation: AutomationOperation,
        place: Place,
        step: WorkflowStep,
        call: StepCall,
    ): StepAnswer {
        var inputs: Map<String, JsonElement> = emptyMap()
        val answer =
            try {
                val references = step.input.orEmpty().mapValues { (_, input) -> Reference(place.piece, input.ref) }
                val values = RunValues.read(EngineInternals.connection(), call.run, place, references.values)
                inputs = references.mapValues { (_, reference) -> values.getValue(reference) }
                val columns = bundle.rowSchema(operation, operation.request)?.columns.orEmpty()
                StepAnswer.NeedsApproval(Proposal.of(columns.filterNot { it.name == operation.idempotency }, inputs))
            } catch (e: ValueException) {
                StepAnswer.NotSent(checkNotNull(e.message), e.code)
            }
        return answer.saying("inputs", JsonObject(inputs))
    }

    /** The same call where no model names the procedure: its body says what an operation would. */
    internal fun perform(
        request: RawRequest,
        scope: CallScope,
        call: StepCall,
        retry: Int,
        limit: Duration,
    ): StepAnswer {
        val key = request.idempotency?.let { "${call.run}/${call.path}" }
        val target =
            Target(
                connection = request.connection,
                procedure = request.procedure,
                code = request.code,
                outcomes = Outcomes(request.returns, request.onError),
                answered = Answered(request.outs.associate { it.name to DirectValues.type(it.type) }, request.code),
            )
        val prepared = Result.success(Prepared(scope, arguments(null, request.args, request.idempotency, key)))
        return send(target, prepared, call, key, Sends(retry, limit, repeatable = key != null, write = true))
            .saying("inputs", request.content.getValue("args"))
    }

    /** What is called, and what its answers mean. */
    private class Target(
        val connection: String,
        val procedure: String,
        /** The output that is the code; null = the procedure's return value. */
        val code: String?,
        val outcomes: Outcomes,
        val answered: Answered,
    )

    private class Prepared(
        val scope: CallScope,
        val args: List<NamedValue>,
    )

    private fun send(
        target: Target,
        prepared: Result<Prepared>,
        call: StepCall,
        key: String?,
        sends: Sends,
    ): StepAnswer {
        var unread: Map<String, String> = emptyMap()
        val answer =
            sends.perform(call.sends(key)) { _, rest ->
                val ready =
                    prepared.getOrElse {
                        val e = it as ValueException
                        return@perform Sent.Final(
                            StepAnswer.NotSent(checkNotNull(e.message), e.code),
                            ofThisSend = true,
                        )
                    }
                val outcome =
                    send(ready.scope, rest) { identity, check, left ->
                        DoorCall(
                            identity = identity,
                            world = ready.scope.world,
                            connection = target.connection,
                            procedure = target.procedure,
                            args = ready.args,
                            outs = target.answered.outs,
                            checkOnly = check,
                            correlationId = "${call.run}/${call.path}",
                            timeout = left,
                            codeOut = target.code,
                        )
                    }
                target.outcomes.sent(outcome) { outs ->
                    val read = target.answered.read(outs, (outcome as? CallOutcome.Returned)?.code)
                    unread = read.unread
                    read.output
                }
            }
        return answer
            .let { said ->
                val at = prepared.getOrNull()?.let { routes["${it.scope.world}/${target.connection}"] }
                if (at == null) return@let said
                val names = mapOf("world" to at.world, "connection" to at.connection)
                said.saying("route", JsonObject(names.mapValues { JsonPrimitive(it.value) }))
            }.let { said ->
                if (unread.isEmpty()) return@let said
                said.saying(UNREAD, JsonObject(unread.mapValues { JsonPrimitive(storable(it.value)) }))
            }
    }

    /** The user who gates the run's writes is asked for first, by the policy alone; then the run's identity writes. */
    private fun send(
        scope: CallScope,
        rest: Duration,
        call: (RunIdentity, check: Boolean, Duration) -> DoorCall,
    ): CallOutcome =
        runBlocking {
            val end = System.nanoTime() + rest.toNanos()
            scope.gate?.let { user ->
                when (val said = door.call(call(user, true, rest))) {
                    is CallOutcome.Returned -> Unit
                    is CallOutcome.Refused -> return@runBlocking said.copy(by = USER)
                    is CallOutcome.NotSent -> return@runBlocking said.copy(reason = "the user's check: ${said.reason}")
                    // A check executes nothing, whatever became of its answer.
                    is CallOutcome.NoAnswer -> return@runBlocking unchecked(said.reason)
                    is CallOutcome.TargetError -> return@runBlocking unchecked(said.message)
                }
            }
            val left = Duration.ofNanos(end - System.nanoTime())
            when (val outcome = door.call(call(scope.identity, false, left))) {
                is CallOutcome.Refused -> outcome.copy(by = if (scope.forUser) USER else IDENTITY)
                is CallOutcome.TargetError -> repeatable(outcome)
                else -> outcome
            }
        }

    private fun unchecked(reason: String) = CallOutcome.NotSent("the user's check: $reason", again = true)

    /** What is no plain code of a database is not repeated to the caller: the protocol has it, with the message. */
    private fun repeatable(error: CallOutcome.TargetError): CallOutcome.TargetError =
        if (error.code?.matches(TARGET_CODE) != false) {
            error
        } else {
            CallOutcome.TargetError(null, "${error.code}: ${error.message}")
        }

    private fun AutomationOperation.codeOut() = code?.takeIf { it != "return" }

    /** Every parameter of the procedure: the values of the step, the key in its own, and NULL for what is not given. */
    private fun arguments(
        request: RowSchemaRecord?,
        given: List<NamedValue>,
        keyName: String?,
        key: String?,
    ): List<NamedValue> {
        val all = given.filterNot { it.name == keyName } + listOfNotNull(keyName?.let { NamedValue(it, "text", key) })
        val names = all.map { it.name }.toSet()
        return all +
            request
                ?.columns
                .orEmpty()
                .filterNot { it.name in names }
                .map { NamedValue(it.name, it.type, null) }
    }

    private companion object {
        const val USER = "user"
        const val IDENTITY = "identity"
        val TARGET_CODE = Regex("[A-Za-z0-9]{1,10}")
    }
}

/** The `def schema` that [operation] names as its request or its response; null when the model has none. */
internal fun Bundle.rowSchema(
    operation: AutomationOperation,
    name: String?,
): RowSchemaRecord? {
    if (name == null) return null
    val all = model.rowSchemas
    return all["${operation.qname.`package`}.$name"] ?: all[name] ?: all.values.singleOrNull { it.name == name }
}

/** The outputs that an operation declares: what the door is asked for, and the values of what came back. */
private class Answered(
    private val types: Map<String, ValueType?>,
    /** The output that is the code. The door has it beside the others. */
    private val code: String?,
    /** What the model says of the digits of a decimal. */
    private val columns: JsonObject = JsonObject(emptyMap()),
) {
    constructor(piece: LoadedPiece, step: WorkflowStep, code: String?) : this(
        Outputs.columns(step).mapValues { ValueType.of(it.value, piece.floats) },
        code,
        Outputs.columns(step),
    )

    class Read(
        val output: JsonObject,
        /** Why an output is null that did not come back so. */
        val unread: Map<String, String>,
    )

    fun type(name: String): ValueType? = types[name]

    /** A decimal and a date are asked for as text: the answer has no type of its own for them. */
    val outs: List<NamedType> =
        (types.keys - setOfNotNull(code)).map { name ->
            NamedType(
                name,
                when (type(name)) {
                    ValueType.INTEGER -> "int"
                    ValueType.FLOAT -> "float"
                    ValueType.BOOLEAN -> "bool"
                    ValueType.TIME -> "datetime"
                    ValueType.TEXT, ValueType.NUMBER, ValueType.DATE, null -> "text"
                },
            )
        }

    fun read(
        outs: Map<String, Any?>,
        returned: Int?,
    ): Read {
        val unread = linkedMapOf<String, String>()
        val output =
            types.keys.associateWith { name ->
                if (name == code) return@associateWith JsonPrimitive(returned)
                val raw = outs[name] ?: return@associateWith JsonNull
                try {
                    Values.json(value(name, raw))
                } catch (e: ValueException) {
                    unread[name] = checkNotNull(e.message)
                    JsonNull
                } catch (_: RuntimeException) {
                    unread[name] = "it does not fit its type (${type(name)?.name?.lowercase()}): $raw"
                    JsonNull
                }
            }
        return Read(JsonObject(output), unread)
    }

    private fun value(
        name: String,
        raw: Any,
    ): Any =
        when (checkNotNull(type(name))) {
            ValueType.NUMBER -> decimal(BigDecimal((raw as String).trim()), columns[name] as? JsonObject)
            ValueType.DATE -> LocalDate.parse((raw as String).trim())
            ValueType.TIME ->
                (raw as? LocalDateTime)
                    ?: (raw as OffsetDateTime).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime()
            ValueType.INTEGER -> raw as Long
            ValueType.FLOAT -> raw as Double
            ValueType.BOOLEAN -> raw as Boolean
            ValueType.TEXT -> raw as String
        }

    /** Never rounded, and no more digits than the column has. */
    private fun decimal(
        value: BigDecimal,
        schema: JsonObject?,
    ): BigDecimal {
        val scale = (schema?.get("scale") as? JsonPrimitive)?.intOrNull
        val precision = (schema?.get("precision") as? JsonPrimitive)?.intOrNull
        val exact = scale?.let { value.setScale(it, RoundingMode.UNNECESSARY) } ?: value
        require(precision == null || exact.precision() <= precision)
        return exact
    }
}
