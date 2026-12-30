// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration

/**
 * The `manifest.json` of one named piece, `schemaVersion: 5`: the head every kind has, and the [workflow] of
 * `kind: workflow`. What a recipe has beside the head is a [RecipeBody]. A field this service does not know is skipped.
 */
@Serializable
data class PieceManifest(
    val schemaVersion: Int,
    val kind: String,
    val toolchain: String = "",
    val world: ManifestWorld? = null,
    val name: String,
    val fingerprints: ManifestFingerprints,
    val uses: List<PieceUse>,
    /** Every file of the folder but this one. */
    val files: List<PieceFile>,
    val tests: List<String> = emptyList(),
    val workflow: WorkflowManifest? = null,
) {
    companion object {
        const val SCHEMA_VERSION = 5
        const val WORKFLOW = "workflow"
        const val RECIPE = "recipe"
        val KINDS = setOf(WORKFLOW, RECIPE)
    }
}

@Serializable
data class PieceUse(
    val kind: String,
    val name: String,
    val fingerprint: String,
)

@Serializable
data class PieceFile(
    val path: String,
    val sha256: String,
)

@Serializable
data class WorkflowManifest(
    /** The JSON schemas of a request and of a result. */
    val request: JsonObject,
    val result: JsonObject,
    val llm: String = "closed_static_list",
    val bpmn: WorkflowFile,
    val steps: List<WorkflowStep>,
)

@Serializable
data class WorkflowFile(
    val file: String,
    val sha256: String,
    /** The version of the agreement between the file and this service. */
    val binding: Int,
    /** The id of the workflow's process; an opaque name. */
    val processKey: String,
) {
    companion object {
        const val BINDING = 1
    }
}

/** One step. [kind] says which of the fields it has; the others are null. */
@Serializable
data class WorkflowStep(
    /** `call` · `decide` · `do` · `for_each` · `let` · `if` · `switch` · `return` · `fail`. */
    val kind: String,
    val name: String? = null,
    /** Of a `return` and a `fail`: its end event in the file. */
    val id: String? = null,
    val path: String? = null,
    val operation: String? = null,
    /** Of a `call`, `true` or `false`; one that does not say so is refused at load. */
    val write: JsonElement? = null,
    /** Whether it may be sent again after an attempt whose outcome is not known. */
    val retryable: Boolean? = null,
    val recipe: NamedFingerprint? = null,
    val workflow: CalledWorkflow? = null,
    val key: Map<String, String>? = null,
    val given: Map<String, String>? = null,
    val over: String? = null,
    val item: String? = null,
    val bodyProcessKey: String? = null,
    val expr: String? = null,
    @SerialName("in") val input: Map<String, StepInput>? = null,
    /** The JSON schema of the answer; of a `call` and a `decide`, `{ schema, set }`. */
    val out: JsonObject? = null,
    val timeout: StepDuration? = null,
    /** `none`, or the number of sends. */
    val retry: JsonPrimitive? = null,
    val approval: String? = null,
    val taint: String? = null,
    val mode: String? = null,
    val branches: List<WorkflowBranch>? = null,
    /** The steps of a round. */
    val steps: List<WorkflowStep>? = null,
    val value: Map<String, String>? = null,
    val message: String? = null,
) {
    /** Null when the manifest does not say it. */
    val writes: Boolean? get() = (write as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    /** Whether a person has to approve it before it is sent. */
    val needsApproval: Boolean get() = approval == "required"

    /** How often it may be sent; null when the manifest does not say, or not as a number. */
    val sends: Int?
        get() = if (retry?.isString == true) 1.takeIf { retry.content == "none" } else retry?.intOrNull

    companion object {
        const val CALL = "call"
        const val DO = "do"
        const val FOR_EACH = "for_each"
        const val LET = "let"
        const val DECIDE = "decide"

        /** The kinds that take one of several branches. */
        val BRANCHING = setOf("if", "switch")

        const val RETURN = "return"

        /** The kinds whose activity calls another process. */
        val CALLING = setOf(DO, FOR_EACH)

        /** The kinds that have an activity in the file, and those that are an end of it. */
        val ACTIVITIES = setOf(CALL, DECIDE, DO, FOR_EACH, LET) + BRANCHING
        val ENDS = setOf(RETURN, "fail")
    }
}

@Serializable
data class NamedFingerprint(
    val name: String,
    val fingerprint: String,
)

/** The workflow a `do` runs, and the process of it to call. */
@Serializable
data class CalledWorkflow(
    val name: String,
    val fingerprint: String,
    val processKey: String,
)

@Serializable
data class StepInput(
    val ref: String,
    val set: Boolean,
)

@Serializable
data class StepDuration(
    val amount: JsonPrimitive,
    val unit: String,
) {
    /** Null when the amount is no number above zero, or the unit is none of a workflow's. */
    fun duration(): Duration? {
        val one = MILLISECONDS[unit] ?: return null
        val number = amount.content.toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return null
        return runCatching { Duration.ofMillis((number * one).setScale(0, RoundingMode.CEILING).longValueExact()) }
            .getOrNull()
    }

    private companion object {
        val MILLISECONDS =
            mapOf(
                "milliseconds" to BigDecimal.ONE,
                "seconds" to BigDecimal(1000),
                "minutes" to BigDecimal(60_000),
                "hours" to BigDecimal(3_600_000),
            )
    }
}

@Serializable
data class WorkflowBranch(
    /** The value of the step's expression that takes this branch, or `"else"`. */
    val value: JsonElement,
    val branch: String,
    val steps: List<WorkflowStep>,
)

/** One named piece as loaded. Its files stay in the ledger; it keeps what is performed: the engine's file, the statements. */
class LoadedPiece(
    val manifest: PieceManifest,
    val bpmn: String? = null,
    val recipe: RecipePiece? = null,
) {
    val name: String get() = manifest.name

    /** The steps of each process of the file, in the order of the text; those of a `return` and a `fail` too. */
    val stepsOf: Map<String, List<WorkflowStep>> =
        manifest.workflow
            ?.let { w -> processes(w.bpmn.processKey, w.steps) }
            .orEmpty()
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.flatten() }

    /** The same by the step's name. */
    val processes: Map<String, Map<String, WorkflowStep>> =
        stepsOf.mapValues { (_, steps) -> steps.mapNotNull { s -> s.name?.let { it to s } }.toMap() }

    val steps: List<WorkflowStep> = stepsOf.values.flatten()

    /**
     * Whether a `number` without `precision` and `scale` is a float. Compiler 0.23.0 wrote a decimal so too, and nothing
     * tells the two apart: there each is read as a decimal.
     */
    val floats: Boolean = manifest.toolchain.substringAfterLast(':') != "0.23.0"

    /** The values the manifest types in a way this service cannot read, as `request.weight`; none may be run. */
    val unreadable: List<String> = manifest.workflow?.let { DeclaredValues.unreadable(it, steps) }.orEmpty()

    /** The step an activity of the file belongs to: its id is the step's name, or that and a suffix of the binding. */
    fun stepAt(
        processKey: String,
        activity: String,
    ): WorkflowStep? {
        val named = processes[processKey] ?: return null
        return named[activity]
            ?: SUFFIXES.firstNotNullOfOrNull { if (activity.endsWith(it)) named[activity.removeSuffix(it)] else null }
    }

    /** The `return` or the `fail` behind an end event of the file; null for an end that is of neither. */
    fun endAt(
        processKey: String,
        event: String,
    ): WorkflowStep? = stepsOf[processKey]?.firstOrNull { it.kind in WorkflowStep.ENDS && it.id == event }

    private companion object {
        /** The task after a loop, and the one after the wait of a call that is answered later. */
        val SUFFIXES = listOf("__close", "__done")

        /** A round of a loop is a process of its own; the steps of a branch are in the process of their `if`. */
        fun processes(
            key: String,
            steps: List<WorkflowStep>,
        ): List<Pair<String, List<WorkflowStep>>> {
            val own = steps.flatMap(::withBranches)
            return listOf(key to own) +
                own.filter { it.kind == WorkflowStep.FOR_EACH }.flatMap {
                    processes(it.bodyProcessKey.orEmpty(), it.steps.orEmpty())
                }
        }

        fun withBranches(step: WorkflowStep): List<WorkflowStep> =
            listOf(step) +
                step.branches
                    .orEmpty()
                    .flatMap { it.steps }
                    .flatMap(::withBranches)
    }
}
