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
import org.tatrman.automation.runner.HeldRows
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.TooMuchHeld
import org.tatrman.automation.runner.unpadded
import java.sql.Connection
import java.util.UUID

/** What the service can carry out: `let`, `if` and `switch`, a `do`, a loop, and the ends of a workflow. */
object ValuePerformers : Performers {
    override fun of(kind: String): Performer = of(kind, maxRounds, Long.MAX_VALUE)

    /** The same with the bounds of the service: the rounds of a run, and what the sets of one expression may hold. */
    fun of(
        kind: String,
        maxRounds: Int,
        maxHeldBytes: Long,
    ): Performer =
        when (kind) {
            WorkflowStep.LET -> Performer { place, s, call -> perform(place, s, call, maxHeldBytes) { let(s, it) } }
            in WorkflowStep.BRANCHING ->
                Performer { place, s, call -> perform(place, s, call, maxHeldBytes) { branch(s, it) } }
            WorkflowStep.FOR_EACH ->
                Performer { place, s, call -> Loops.close(EngineInternals.connection(), call.run, place, s, maxRounds) }
            else -> NotBuilt.of(kind)
        }

    override fun lacks(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        if (step.kind == WorkflowStep.FOR_EACH) return Loops.lacks(piece, step)
        val own = step.kind in WorkflowStep.BRANCHING + WorkflowStep.ENDS + WorkflowStep.LET + WorkflowStep.DO
        return if (own) unreadable(piece, step) else NotBuilt.lacks(piece, step)
    }

    /** What the step reads and no step can be given yet; null when there is nothing. */
    internal fun unreadable(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        val (sets, values) =
            step.input
                ?.values
                .orEmpty()
                .partition { it.set }
        sets.firstOrNull()?.takeUnless { step.evaluates }?.let {
            return "it hands on the set ${it.ref} as a whole, and none can be yet"
        }
        sets.map { Reference(piece, it.ref) }.firstOrNull { !it.ofSet }?.let {
            return "it reads the set ${it.text} as a whole, which the manifest does not declare as a set"
        }
        val references = values.map { it.ref } + step.value?.values.orEmpty() + step.key?.values.orEmpty()
        return references.map { Reference(piece, it) }.firstOrNull { it.type == null }?.let {
            "it reads ${it.text}, which the manifest does not declare as a single value"
        }
    }

    /** An expression runs in a database of its own, and that one can have whole sets beside the values. */
    private val WorkflowStep.evaluates: Boolean get() = kind == WorkflowStep.LET || kind in WorkflowStep.BRANCHING

    /** The sets that the expression of [step] reads as wholes, by their names in it. Empty for a step that has none. */
    internal fun sets(step: WorkflowStep): Map<String, String> =
        if (step.evaluates) {
            step.input
                .orEmpty()
                .filterValues { it.set }
                .mapValues { it.value.ref }
        } else {
            emptyMap()
        }

    /** The answer, and for the protocol the inputs and the value, as far as it came. */
    private fun perform(
        place: Place,
        step: WorkflowStep,
        call: StepCall,
        maxHeldBytes: Long,
        output: (JsonElement) -> JsonObject,
    ): StepAnswer {
        var inputs: Map<String, JsonElement> = emptyMap()
        return try {
            val c = EngineInternals.connection()
            val named = sets(step).mapValues { (_, ref) -> Reference(place.piece, ref) }
            val references = (step.input.orEmpty() - named.keys).mapValues { (_, i) -> Reference(place.piece, i.ref) }
            val values = RunValues.read(c, call.run, place, references.values)
            inputs = references.mapValues { (_, reference) -> values.getValue(reference) }
            val bound = references.mapValues { (name, reference) -> bound(reference, inputs.getValue(name)) }
            val expression = checkNotNull(step.expr) { "the step ${step.name} has no expression" }
            val value =
                if (named.isEmpty()) {
                    Expressions.evaluate(expression, bound)
                } else {
                    val at = RunValues.sets(c, call.run, place, named.values)
                    val sets = named.mapValues { (_, reference) -> at.getValue(reference) }
                    // Which rows were read, and none of them.
                    inputs = inputs + sets.mapValues { (_, set) -> set.kept() }
                    Expressions.evaluate(expression, bound, tables(place, sets, call, maxHeldBytes))
                }
            val answer = output(value)
            StepAnswer.Done(answer, evaluation(inputs, value, answer[BRANCH]))
        } catch (e: ValueException) {
            StepAnswer.Failed(checkNotNull(e.message), e.code, evaluation(inputs))
        }
    }

    private fun SetAt.kept() = JsonObject(output.filterKeys { it == "ref" || it == "rows" })

    /** All the sets of one expression count together, and tell the step's turn what they hold. */
    private fun tables(
        place: Place,
        sets: Map<String, SetAt>,
        call: StepCall,
        most: Long,
    ): Map<String, Table> {
        val held = HeldRows(most)
        var all = false
        try {
            return sets
                .mapValues { (_, set) ->
                    StagedSets.whole(checkNotNull(place.sets), set, "the set of the step ${set.path}", held)
                }.also { all = true }
        } catch (e: TooMuchHeld) {
            // The next evaluation would come to the same, so nothing is tried again.
            throw ValueException(
                "the sets that the expression reads are more than one step may hold in memory: ${e.megabytes()}",
                FailureCode.OWN,
            )
        } finally {
            call.sized(held.bytes, all)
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
