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
            step.approval == "required" -> "nobody can be asked for an approval yet"
            operation.request != null && request(bundle, operation) == null ->
                "the model does not declare the request ${operation.request} of the operation ${step.operation}"
            else ->
                Answered.columns(step).keys.firstOrNull { Answered(piece, step, null).type(it) == null }?.let {
                    "the operation ${step.operation} answers $it, which is not a single value"
                }
        }

    /** [retry] and [limit] hold for all sends of the entry together. */
    internal fun perform(
        bundle: Bundle,
        operation: AutomationOperation,
        piece: LoadedPiece,
        step: WorkflowStep,
        call: StepCall,
        retry: Int,
        limit: Duration,
    ): StepAnswer {
        val key = operation.idempotency?.let { "${call.run}/${call.path}" }
        var inputs: Map<String, JsonElement> = emptyMap()
        var route: ProcedureRoute? = null
        var unread: Map<String, String> = emptyMap()
        val c = EngineInternals.connection()
        // A value that cannot be read must not look like a write that may have happened: it is said by the send.
        val prepared =
            runCatching {
                if ('/' in call.path) {
                    throw ValueException("a step of a called workflow cannot read values yet", FailureCode.OWN)
                }
                val references = step.input.orEmpty().mapValues { (_, input) -> Reference(piece, input.ref) }
                val values = RunValues.read(c, call.run, references.values)
                inputs = references.mapValues { (_, reference) -> values.getValue(reference) }
                val given =
                    references.map { (name, reference) ->
                        val bound = argument(reference, inputs.getValue(name))
                        NamedValue(name, bound.type, bound.value)
                    }
                val scope = RunScopes.read(c, call.run, bundle)
                route = routes["${scope.world}/${operation.connection}"]
                scope to arguments(request(bundle, operation), given, operation.idempotency, key)
            }.onFailure { if (it !is ValueException) throw it }
        val outcomes = Outcomes(operation.returns, operation.onError)
        val answered = Answered(piece, step, operation.codeOut())
        val answer =
            Sends(retry, limit, repeatable = step.retryable == true && key != null, write = true)
                .perform(call.sends(key)) { _, rest ->
                    val (scope, args) =
                        prepared.getOrElse {
                            val e = it as ValueException
                            return@perform Sent.Final(
                                StepAnswer.NotSent(checkNotNull(e.message), e.code),
                                ofThisSend = true,
                            )
                        }
                    val outcome =
                        send(scope, rest) { identity, check, left ->
                            DoorCall(
                                identity = identity,
                                world = scope.world,
                                connection = checkNotNull(operation.connection) { "it names no connection" },
                                procedure = checkNotNull(operation.procedure) { "it names no procedure" },
                                args = args,
                                outs = answered.outs,
                                checkOnly = check,
                                correlationId = "${call.run}/${call.path}",
                                timeout = left,
                                codeOut = operation.codeOut(),
                            )
                        }
                    outcomes.sent(outcome) { outs ->
                        val read = answered.read(outs, (outcome as? CallOutcome.Returned)?.code)
                        unread = read.unread
                        read.output
                    }
                }
        return answer
            .saying("inputs", JsonObject(inputs))
            .let { said ->
                val at = route ?: return@let said
                val names = mapOf("world" to at.world, "connection" to at.connection)
                said.saying("route", JsonObject(names.mapValues { JsonPrimitive(it.value) }))
            }.let { said ->
                if (unread.isEmpty()) return@let said
                said.saying("unread", JsonObject(unread.mapValues { JsonPrimitive(storable(it.value)) }))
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

    private fun request(
        bundle: Bundle,
        operation: AutomationOperation,
    ): RowSchemaRecord? {
        val name = operation.request ?: return null
        val all = bundle.model.rowSchemas
        return all["${operation.qname.`package`}.$name"] ?: all[name] ?: all.values.singleOrNull { it.name == name }
    }

    private companion object {
        const val USER = "user"
        const val IDENTITY = "identity"
        val TARGET_CODE = Regex("[A-Za-z0-9]{1,10}")
    }
}

/** The outputs that an operation declares: what the door is asked for, and the values of what came back. */
private class Answered(
    private val piece: LoadedPiece,
    step: WorkflowStep,
    /** The output that is the code. The door has it beside the others. */
    private val code: String?,
) {
    private val columns = columns(step)

    class Read(
        val output: JsonObject,
        /** Why an output is null that did not come back so. */
        val unread: Map<String, String>,
    )

    fun type(name: String): ValueType? = ValueType.of(columns[name], piece.floats)

    /** A decimal and a date are asked for as text: the answer has no type of its own for them. */
    val outs: List<NamedType> =
        (columns.keys - setOfNotNull(code)).map { name ->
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
            columns.keys.associateWith { name ->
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
            ValueType.NUMBER -> decimal(BigDecimal((raw as String).trim()), columns.getValue(name) as JsonObject)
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
        schema: JsonObject,
    ): BigDecimal {
        val scale = (schema["scale"] as? JsonPrimitive)?.intOrNull
        val precision = (schema["precision"] as? JsonPrimitive)?.intOrNull
        val exact = scale?.let { value.setScale(it, RoundingMode.UNNECESSARY) } ?: value
        require(precision == null || exact.precision() <= precision)
        return exact
    }

    companion object {
        fun columns(step: WorkflowStep): JsonObject =
            ((step.out?.get("schema") as? JsonObject)?.get("properties") as? JsonObject) ?: JsonObject(emptyMap())
    }
}
