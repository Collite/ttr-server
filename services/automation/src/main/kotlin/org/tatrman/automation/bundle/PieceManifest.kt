// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The `manifest.json` of one named piece, `schemaVersion: 5`: the head every kind has, and the [workflow] of
 * `kind: workflow`. Of any other kind only the head is read. A field this service does not know is skipped.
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

    companion object {
        const val CALL = "call"
        const val DO = "do"
        const val FOR_EACH = "for_each"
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
)

@Serializable
data class WorkflowBranch(
    /** The value of the step's expression that takes this branch, or `"else"`. */
    val value: JsonElement,
    val branch: String,
    val steps: List<WorkflowStep>,
)

/** One named piece as loaded. Its files stay in the ledger; a workflow keeps the one the engine is given. */
class LoadedPiece(
    val manifest: PieceManifest,
    val bpmn: String? = null,
) {
    val name: String get() = manifest.name

    /** The steps of each process of the file, by the process's key and the step's name. */
    val processes: Map<String, Map<String, WorkflowStep>> =
        manifest.workflow?.let { w -> processes(w.bpmn.processKey, w.steps).toMap() }.orEmpty()

    /** Every step, also one without a name, of the workflow, its branches and its rounds. */
    val steps: List<WorkflowStep> =
        manifest.workflow
            ?.steps
            .orEmpty()
            .flatMap(::withInner)

    private companion object {
        /** A round of a loop is a process of its own; the steps of a branch are in the process of their `if`. */
        fun processes(
            key: String,
            steps: List<WorkflowStep>,
        ): List<Pair<String, Map<String, WorkflowStep>>> {
            val own = steps.flatMap(::withBranches)
            val named = own.mapNotNull { s -> s.name?.let { it to s } }.toMap()
            return listOf(key to named) +
                own.filter { it.kind == WorkflowStep.FOR_EACH }.flatMap {
                    processes(it.bodyProcessKey.orEmpty(), it.steps.orEmpty())
                }
        }

        fun withInner(step: WorkflowStep): List<WorkflowStep> =
            withBranches(step).flatMap { listOf(it) + it.steps.orEmpty().flatMap(::withInner) }

        fun withBranches(step: WorkflowStep): List<WorkflowStep> =
            listOf(step) +
                step.branches
                    .orEmpty()
                    .flatMap { it.steps }
                    .flatMap(::withBranches)
    }
}
