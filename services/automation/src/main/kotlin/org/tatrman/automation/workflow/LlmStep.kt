// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LlmCallText
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestLlmCall
import org.tatrman.automation.bundle.ManifestLlmColumn
import org.tatrman.automation.bundle.ManifestLlmInput
import org.tatrman.automation.bundle.ManifestLlmOutput
import org.tatrman.automation.bundle.ManifestLlmParam
import org.tatrman.automation.bundle.NamedFingerprint
import org.tatrman.automation.bundle.Typings
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.llm.LlmFailure
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.StagingRefused
import org.tatrman.automation.staging.StagingStore
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttrp.emit.recipe.LlmSchema
import java.time.Duration

/** Carries out a call of a workflow whose operation asks an LLM: about one text, as a recipe asks about each of its own. */
internal class LlmStep(
    private val typist: Typists,
    private val staging: StagingStore,
) {
    fun perform(
        bundle: Bundle,
        operation: AutomationOperation,
        place: Place,
        step: WorkflowStep,
        call: StepCall,
        limit: Duration,
    ): StepAnswer {
        val asks = StepLlmCall.of(bundle, operation, step)
        var inputs: Map<String, JsonElement> = emptyMap()
        val answer =
            try {
                val references = step.input.orEmpty().mapValues { (_, input) -> Reference(place.piece, input.ref) }
                val values = RunValues.read(EngineInternals.connection(), call.run, place, references.values)
                inputs = references.mapValues { (_, reference) -> values.getValue(reference) }
                val ask = asks.about(references.mapValues { (name, r) -> argument(r, inputs.getValue(name)) })
                // The gateway's client asks again by itself. An entry after a kill is one more.
                Sends(1, limit, repeatable = true, write = false).perform(call.sends(null)) { attempt, rest ->
                    Sent.Final(ask(ask, step, call, attempt, rest))
                }
            } catch (e: ValueException) {
                StepAnswer.Failed(checkNotNull(e.message), e.code)
            }
        return answer.saying("inputs", JsonObject(inputs))
    }

    private fun ask(
        ask: TypingAsk,
        step: WorkflowStep,
        call: StepCall,
        attempt: Int,
        rest: Duration,
    ): StepAnswer {
        val end = System.nanoTime() + rest.toNanos()
        val session =
            typist.session(call.path, call.path, call.run, holds = {}) { Duration.ofNanos(end - System.nanoTime()) }
        val answer =
            try {
                val typed = runBlocking { session.type(listOf(ask)) }.single().table
                StepAnswer.Done(output(typed, step, call, attempt))
            } catch (e: LlmFailure) {
                StepAnswer.Failed("the step ${call.path} was not answered: ${e.message}", FailureCode.of(e.code))
            } catch (e: ValueException) {
                StepAnswer.Failed("the step ${call.path}: ${e.message}", e.code)
            } catch (e: StagingRefused) {
                val code = if (e.tooLarge) FailureCode.OWN else FailureCode.of(FailureTexts.STAGING_FAILED)
                StepAnswer.Failed("the answer of the step ${call.path} cannot be staged: ${e.whole}", code)
            }
        return answer.saying(StepRecords.LLM_CALLS, session.record())
    }

    /** The staged set of a call that answers rows, else the values of its one record. */
    private fun output(
        typed: Table,
        step: WorkflowStep,
        call: StepCall,
        attempt: Int,
    ): JsonObject {
        if (step.answersSet) return StagedSets.stage(staging, step, call.run, call.path, attempt, typed)
        val at = typed.columns.withIndex().associate { (i, column) -> column.name to i }
        val record = typed.rows.single()
        return JsonObject(Outputs.columns(step).mapValues { (name, _) -> Values.json(record[at.getValue(name)]) })
    }

    companion object {
        /** Why the step cannot be performed; null when it can. */
        fun lacks(
            bundle: Bundle,
            operation: AutomationOperation,
            piece: LoadedPiece,
            step: WorkflowStep,
        ): String? {
            val name = "the operation ${step.operation}"
            if (step.writes != false) return "$name asks an LLM, and such a call writes nothing"
            val asks =
                try {
                    StepLlmCall.of(bundle, operation, step)
                } catch (e: ValueException) {
                    return "$name cannot ask an LLM: ${e.message}"
                }
            val answered = asks.call.fields.associateBy { it.name }
            val columns = Outputs.columns(step)
            return when {
                !asks.call.readable ->
                    "$name asks an LLM for an answer of a form that is not known here"
                step.answersSet != asks.call.out.rows ->
                    "$name and its LLM call ${asks.call.llmCall.name} do not both answer a set"
                else ->
                    columns.keys.firstOrNull { it !in answered }?.let {
                        "$name answers $it, which is no field of its LLM call ${asks.call.llmCall.name}"
                    } ?: columns.entries
                        .firstOrNull { ValueType.of(it.value, piece.floats) != ValueType.TEXT }
                        ?.let { "$name answers ${it.key}, which is not declared as a text" }
            }
        }
    }
}

/** What a step's operation puts to an LLM, by the model of the bundle: the manifest names the call and has no more of it. */
internal class StepLlmCall private constructor(
    val call: ManifestLlmCall,
    val text: LlmCallText,
) {
    /** The one question, with [given] for its parameters; one that is not given is a missing value. */
    fun about(given: Map<String, BoundValue>): TypingAsk {
        val params = call.input.params
        val columns = params.map { ManifestColumn(it.column, it.type) }
        val rows = Table(columns, listOf(params.map { given[it.column]?.value }))
        return TypingAsk(call, text, rows, key = emptyList(), Strays.NONE, whole = false, named = false)
    }

    companion object {
        /** Throws when the model does not say it all. */
        fun of(
            bundle: Bundle,
            operation: AutomationOperation,
            step: WorkflowStep,
        ): StepLlmCall {
            val name = operation.llmCall ?: throw own("it names no LLM call")
            val (model, asked) =
                bundle.model.schemas.values
                    .filterIsInstance<AutomationSchema>()
                    .flatMap { model -> model.llmCalls.filter { it.qname.name == name }.map { model to it } }
                    .singleOrNull() ?: throw own("the model has not one LLM call $name")
            val declared = of(model, asked, checkNotNull(step.name))
            // Both may say how often and how long; the smaller number holds, and the step's time is the caller's to keep.
            val sends = listOfNotNull(step.sends, declared.text.sends).minOrNull()
            return StepLlmCall(declared.call, declared.text.copy(sends = sends))
        }

        /** The LLM call [asked] of [model] by itself, as a [step] of that name asks it. */
        fun of(
            model: AutomationSchema,
            asked: AutomationLlmCall,
            step: String,
        ): StepLlmCall {
            val problems = mutableListOf<String>()
            val text = Typings.text(asked, problems) ?: throw own(problems.joinToString("; "))
            return StepLlmCall(declared(model, asked, step), text)
        }

        private fun declared(
            model: AutomationSchema,
            asked: AutomationLlmCall,
            step: String,
        ): ManifestLlmCall {
            val returns = asked.returns ?: throw own("the LLM call ${asked.qname.name} returns nothing")
            return ManifestLlmCall(
                island = step,
                llmCall = NamedFingerprint(asked.qname.name, AutomationFingerprints.llmCall(asked, model)),
                schema =
                    LlmSchema.of(
                        asked,
                        { list -> named(list, model.closedLists.filter { it.qname.name == list }) },
                        { list -> named(list, model.templateLists.filter { it.qname.name == list }) },
                    ),
                input = ManifestLlmInput(step, asked.params.map { (name, type) -> ManifestLlmParam(name, name, type) }),
                out =
                    ManifestLlmOutput(
                        returns.rows,
                        returns.fields.map { (field, of) -> ManifestLlmColumn(field, "text", nameOf(of)) },
                    ),
            )
        }

        private fun nameOf(of: LlmFieldClass): String =
            when (of) {
                is LlmFieldClass.ClosedList -> ManifestLlmCall.CLOSED
                is LlmFieldClass.TemplateList -> ManifestLlmCall.TEMPLATED
                LlmFieldClass.FreeText -> ManifestLlmCall.FREE
            }

        private fun <T> named(
            name: String,
            lists: List<T>,
        ): T = lists.singleOrNull() ?: throw own("the model has not one list $name")

        private fun own(message: String) = ValueException(message, FailureCode.OWN)
    }
}

/** What the manifest says of a step's answer. */
internal object Outputs {
    /** The declared columns, each with its JSON schema. */
    fun columns(step: WorkflowStep): JsonObject =
        ((step.out?.get("schema") as? JsonObject)?.get("properties") as? JsonObject) ?: JsonObject(emptyMap())
}

private val WorkflowStep.answersSet: Boolean get() = (out?.get("set") as? JsonPrimitive)?.content == "true"
