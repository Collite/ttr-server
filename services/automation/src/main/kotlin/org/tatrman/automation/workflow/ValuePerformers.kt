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

/** What the service can carry out: `let`, `if` and `switch` over single values, a `do`, and the ends of a workflow. */
object ValuePerformers : Performers {
    override fun of(kind: String): Performer =
        when (kind) {
            WorkflowStep.LET -> Performer { place, s, call -> perform(place, s, call) { let(s, it) } }
            in WorkflowStep.BRANCHING -> Performer { place, s, call -> perform(place, s, call) { branch(s, it) } }
            else -> NotBuilt.of(kind)
        }

    override fun lacks(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        val own = step.kind in WorkflowStep.BRANCHING + WorkflowStep.ENDS + WorkflowStep.LET + WorkflowStep.DO
        return if (own) unreadable(piece, step) else NotBuilt.lacks(piece, step)
    }

    /** What the step reads and no step can be given yet; null when there is nothing. */
    internal fun unreadable(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        step.input
            ?.values
            ?.firstOrNull { it.set }
            ?.let { return "it reads the set ${it.ref} as a whole, and a step can only read one value of a set yet" }
        val references =
            step.input
                ?.values
                ?.map { it.ref }
                .orEmpty() + step.value?.values.orEmpty() + step.key?.values.orEmpty()
        return references.map { Reference(piece, it) }.firstOrNull { it.type == null }?.let {
            "it reads ${it.text}, which the manifest does not declare as a single value"
        }
    }

    /** The answer, and for the protocol the inputs and the value, as far as it came. */
    private fun perform(
        place: Place,
        step: WorkflowStep,
        call: StepCall,
        output: (JsonElement) -> JsonObject,
    ): StepAnswer {
        var inputs: Map<String, JsonElement> = emptyMap()
        return try {
            val references = step.input.orEmpty().mapValues { (_, input) -> Reference(place.piece, input.ref) }
            val values = RunValues.read(EngineInternals.connection(), call.run, place, references.values)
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
            BoundValue(type.name, type.bound(value))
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

    internal fun branch(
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
        if (case.isString) return unpadded(case.content) == unpadded(of.content)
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
        place: Place,
        step: WorkflowStep,
    ): JsonObject {
        val references = step.value.orEmpty().mapValues { (_, text) -> Reference(place.piece, text) }
        val values = RunValues.read(c, run, place, references.values)
        val returned = JsonObject(references.mapValues { (_, reference) -> values.getValue(reference) })
        val result = checkNotNull(place.piece.manifest.workflow).result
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
