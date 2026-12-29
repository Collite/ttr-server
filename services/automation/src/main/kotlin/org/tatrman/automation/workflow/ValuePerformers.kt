// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowBranch
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.unpadded
import java.sql.Connection
import java.util.UUID

/** What the service can carry out: `let`, `if` and `switch` over single values, and the ends of a workflow. */
object ValuePerformers : Performers {
    override fun of(kind: String): Performer =
        when (kind) {
            WorkflowStep.LET -> Performer { piece, s, call -> perform(piece, s, call) { let(s, it) } }
            in WorkflowStep.BRANCHING -> Performer { piece, s, call -> perform(piece, s, call) { branch(s, it) } }
            else -> NotBuilt.of(kind)
        }

    override fun lacks(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        if (step.kind != WorkflowStep.LET && step.kind !in WorkflowStep.BRANCHING + WorkflowStep.ENDS) {
            return NotBuilt.lacks(piece, step)
        }
        return unreadable(piece, step)
    }

    /** What the step reads and no step can be given yet; null when there is nothing. */
    internal fun unreadable(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        step.input
            ?.values
            ?.firstOrNull { it.set }
            ?.let { return "it reads the set ${it.ref}, and no step reads a set yet" }
        val references =
            step.input
                ?.values
                ?.map { it.ref }
                .orEmpty() + step.value?.values.orEmpty() + step.key?.values.orEmpty()
        return references.map { Reference(piece, it) }.firstNotNullOfOrNull {
            when {
                it.ofSet -> "it reads ${it.text} from a set, and no step reads a set yet"
                it.type == null -> "it reads ${it.text}, which the manifest does not declare as a single value"
                else -> null
            }
        }
    }

    /** The answer, and for the protocol the inputs and the value, as far as it came. */
    private fun perform(
        piece: LoadedPiece,
        step: WorkflowStep,
        call: StepCall,
        output: (JsonElement) -> JsonObject,
    ): StepAnswer {
        var inputs: Map<String, JsonElement> = emptyMap()
        return try {
            // What "request" names inside a called workflow is not the request of the run.
            if ('/' in call.path) {
                throw ValueException("a step of a called workflow cannot read values yet", FailureCode.OWN)
            }
            val references = step.input.orEmpty().mapValues { (_, input) -> Reference(piece, input.ref) }
            val values = RunValues.read(EngineInternals.connection(), call.run, references.values)
            inputs = references.mapValues { (_, reference) -> values.getValue(reference) }
            val bound = references.mapValues { (name, reference) -> bound(reference, inputs.getValue(name)) }
            val value =
                Expressions.evaluate(
                    checkNotNull(step.expr) { "the step ${step.name} has no expression" },
                    bound,
                )
            val answer = output(value)
            StepAnswer.Done(answer, evaluation(inputs, value, answer[BRANCH]))
        } catch (e: ValueException) {
            StepAnswer.Failed(checkNotNull(e.message), e.code, evaluation(inputs))
        }
    }

    internal fun bound(
        reference: Reference,
        value: JsonElement,
    ): BoundValue {
        val type = checkNotNull(reference.type)
        return try {
            val bound = type.bound(value)
            BoundValue(type.name, if (reference.ofCall && bound is String) unpadded(bound) else bound)
        } catch (e: ValueException) {
            throw ValueException("${reference.text} cannot be read: ${e.message}", e.code)
        }
    }

    private fun evaluation(
        inputs: Map<String, JsonElement>,
        value: JsonElement? = null,
        branch: JsonElement? = null,
    ) = buildJsonObject {
        put("inputs", JsonObject(inputs))
        value?.let { put("value", it) }
        branch?.let { put(BRANCH, it) }
    }

    private fun let(
        step: WorkflowStep,
        value: JsonElement,
    ) = JsonObject(mapOf(checkNotNull(step.name) to value))

    private fun branch(
        step: WorkflowStep,
        value: JsonElement,
    ): JsonObject {
        // By its name: a case may have the text "else" as its value.
        val (otherwise, cases) = step.branches.orEmpty().partition { it.branch == ELSE }
        val taken = cases.firstOrNull { it.matches(value) } ?: otherwise.firstOrNull()
        return JsonObject(mapOf("value" to value, BRANCH to JsonPrimitive(taken?.branch.orEmpty())))
    }

    private fun WorkflowBranch.matches(of: JsonElement): Boolean {
        val case = value as? JsonPrimitive ?: return false
        if (of !is JsonPrimitive || case == JsonNull || of == JsonNull || case.isString != of.isString) return false
        if (case.isString) return case.content == of.content
        val number = of.content.toBigDecimalOrNull() ?: return case.content == of.content
        return case.content.toBigDecimalOrNull()?.compareTo(number) == 0
    }

    /** In the output of an `if` and a `switch`: the branch taken, empty when there is none. */
    internal const val BRANCH = "branch"
    private const val ELSE = "else"
}

/** What a `return` gives, by the mapping of the text and against the result the workflow declares. */
internal object Returns {
    fun of(
        c: Connection,
        run: UUID,
        piece: LoadedPiece,
        step: WorkflowStep,
    ): JsonObject {
        val references = step.value.orEmpty().mapValues { (_, text) -> Reference(piece, text) }
        val values = RunValues.read(c, run, references.values)
        val returned = JsonObject(references.mapValues { (_, reference) -> values.getValue(reference) })
        val result = checkNotNull(piece.manifest.workflow).result
        val missing =
            RequestKey.required(result).filter { (returned[it] ?: JsonNull) == JsonNull }
        if (missing.isNotEmpty()) {
            throw ValueException(
                "the result requires ${missing.joinToString(" and ")}, and there is no value for it",
                FailureCode.OWN,
            )
        }
        val problems = RequestKey.resultProblems(result, returned)
        if (problems.isNotEmpty()) {
            throw ValueException(
                "what is returned does not fit the declared result: ${problems.joinToString("; ")}",
                FailureCode.OWN,
            )
        }
        return returned
    }
}
