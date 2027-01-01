// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LlmCallText
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestLlmCall
import org.tatrman.automation.bundle.NamedFingerprint
import org.tatrman.automation.bundle.NeededApprovals
import org.tatrman.automation.bundle.Typings
import org.tatrman.automation.llm.LlmField
import org.tatrman.automation.llm.LlmShape
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Table
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.StepLlmCall
import org.tatrman.automation.workflow.Strays
import org.tatrman.automation.workflow.TypingAsk
import org.tatrman.automation.workflow.ValueException
import org.tatrman.automation.workflow.approvedModels
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttrp.cases.CaseFile

/**
 * An LLM call as the pieces of a bundle send it. The schema of an answer is no part of the call's fingerprint: the compiler
 * has made it for a recipe, and the service makes it for a step. Where the two differ there is one of these for each.
 */
internal class AskedLlmCall private constructor(
    val call: ManifestLlmCall,
    val text: LlmCallText,
    /** The recipes and the workflows that ask it so. */
    val pieces: List<String>,
) {
    val name: String get() = call.llmCall.name
    val fingerprint: String get() = call.llmCall.fingerprint
    val shape: LlmShape = call.shape()
    val form: String get() = shape.form

    /** What each field of an answer can be. */
    val fields: Map<String, LlmField> = call.fields.associate { it.name to checkNotNull(call.field(it)) }

    /** The parameter that the text of a golden case is: the first text that the call declares. Null when it has none. */
    val ofText: String? =
        call.input.params
            .firstOrNull { it.type == "text" }
            ?.name

    /** The question that a run would ask with [values] for the parameters. */
    fun about(values: Map<String, BoundValue>): TypingAsk {
        val params = call.input.params
        val columns = params.map { ManifestColumn(it.column, it.type) }
        val rows = Table(columns, listOf(params.map { values[it.name]?.value }))
        return TypingAsk(call, text, rows, key = emptyList(), Strays.NONE, whole = false, named = false)
    }

    /** The same call with another [text]. */
    fun with(text: LlmCallText) = AskedLlmCall(call, text, pieces)

    companion object {
        /**
         * Every way in which [bundle] asks an LLM call of this [name]: two calls can have it, in two packages. Throws a
         * [ValueException] when it cannot be said how one of them is asked.
         */
        fun of(
            bundle: Bundle,
            name: String,
        ): List<AskedLlmCall> =
            bundle.pieces.values
                .sortedBy { it.name }
                .flatMap { piece -> asked(bundle, piece, name) }
                .groupBy { it.fingerprint to it.form }
                .values
                .map { same ->
                    val one = same.first()
                    AskedLlmCall(one.call, one.text, same.flatMap { it.pieces }.distinct())
                }

        private fun asked(
            bundle: Bundle,
            piece: LoadedPiece,
            name: String,
        ): List<AskedLlmCall> {
            val recipe = piece.recipe
            if (recipe != null) {
                return recipe.recipe.llmCalls.filter { it.llmCall.name == name }.map { call ->
                    // The recipe has no text of a call about a set that is handed to it: it cannot be run yet.
                    val text = recipe.llmTexts[call.island] ?: declared(bundle, name, call.llmCall.fingerprint).text
                    asked(call, text, piece)
                }
            }
            return piece.manifest.uses
                .filter { it.kind == CaseFile.LLM_CALL && it.name == name }
                .map { use ->
                    val step = declared(bundle, name, use.fingerprint)
                    asked(step.call.copy(llmCall = NamedFingerprint(name, use.fingerprint)), step.text, piece)
                }
        }

        /** As the model declares it. Whether the piece was compiled with that one, the load has looked. */
        private fun declared(
            bundle: Bundle,
            name: String,
            fingerprint: String,
        ): StepLlmCall {
            val own =
                bundle.model.schemas.values
                    .filterIsInstance<AutomationSchema>()
                    .flatMap { model -> model.llmCalls.filter { it.qname.name == name }.map { model to it } }
            val (model, call) =
                own.firstOrNull { (model, call) -> Typings.fingerprint(model, call) == fingerprint }
                    ?: own.singleOrNull()
                    ?: throw ValueException("the model has not one LLM call $name", FailureCode.OWN)
            return StepLlmCall.of(model, call, name)
        }

        /** The prompt is filled from a row. Here it has a column for each parameter, and none that names a candidate. */
        private fun asked(
            call: ManifestLlmCall,
            text: LlmCallText,
            piece: LoadedPiece,
        ): AskedLlmCall {
            if (!call.readable) {
                throw ValueException(
                    "the LLM call ${call.llmCall.name} asks for an answer of a form that is not known here",
                    FailureCode.OWN,
                )
            }
            val alone =
                call.copy(
                    input = call.input.copy(params = call.input.params.map { it.copy(column = it.name) }),
                    out = call.out.copy(columns = call.fields),
                )
            return AskedLlmCall(alone, text, listOf(piece.name))
        }
    }
}

/**
 * Where the texts of a golden set may be sent. They are a customer's words as often as not, so without being asked they go
 * only where live texts go already.
 */
internal object ScoredModels {
    /** The models that the approved LLM calls of [served] ask. */
    fun of(
        served: Bundle,
        approvals: ApprovalReader,
    ): Set<String> {
        val calls = NeededApprovals.ofAll(served).filter { it.kind == NeededApprovals.LLM_CALL }
        return served.approvedModels(calls, approvals.snapshot(calls.map { it.name }.distinct()))
    }

    /**
     * Why the set of [call] is not sent; null when it is. Whoever has [named] the call has said that it may be, and an
     * entry for the call has said it of one model: [measured] are these models. No entry takes a model away.
     */
    fun refusal(
        call: AskedLlmCall,
        named: Boolean,
        models: Set<String>,
        measured: Set<String> = emptySet(),
    ): String? {
        val model = call.text.model
        if (named || model in models || model in measured) return null
        if (measured.isNotEmpty()) {
            return "the call asks the model $model, which no approved LLM call of the served bundle asks, and " +
                "measure has ${measured.sorted().joinToString()} for it; with $model there the texts of its golden " +
                "set are sent"
        }
        return "no approved LLM call of the served bundle asks the model $model; name the call in the check, and the " +
            "texts of its golden set are sent there"
    }
}
