// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.ManifestFingerprints
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.bundle.StepInput
import org.tatrman.automation.bundle.WorkflowFile
import org.tatrman.automation.bundle.WorkflowManifest
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.CallRetry

/**
 * A direct call runs as a workflow of one `call`. Its process is a part of this service and the same for every operation
 * and every procedure; which one it calls, the run's row says.
 */
internal object DirectProcess {
    /** What the ledger has for the workflow of such a run. No text can give a workflow this name. */
    const val WORKFLOW = "(direct)"

    const val PROCESS = "ttr_direct"
    const val STEP = "call"

    private val bpmn: String =
        checkNotNull(
            javaClass.getResourceAsStream("/workflow/direct.bpmn"),
        ) { "the process of a direct call is not there" }
            .use { it.readBytes().decodeToString() }

    fun workflow(bundle: String?) = Workflow(WORKFLOW, PROCESS, bpmn, bundle = bundle)

    /** The operation [name] as the workflow it runs as; its request is the operation's own, without the key's argument. */
    fun of(
        bundle: Bundle,
        name: String,
        operation: AutomationOperation,
        args: JsonObject,
    ): LoadedPiece {
        val columns = bundle.rowSchema(operation, operation.request)?.columns.orEmpty()
        val asked = columns.filterNot { it.name == operation.idempotency }
        val given = asked.map { it.name }.filter { args[it] != null && args[it] != JsonNull }
        val step =
            WorkflowStep(
                kind = WorkflowStep.CALL,
                name = STEP,
                path = STEP,
                operation = name,
                write = operation.write?.let(::JsonPrimitive),
                retryable = operation.idempotency != null && operation.retry != CallRetry.None,
                // What is not given is a null of its parameter.
                input = given.associateWith { StepInput("request.$it", set = false) },
                out = answer(bundle, operation),
            )
        val request =
            JsonObject(
                SingleRecipe.request(asked.associate { it.name to it.type }) +
                    ("required" to JsonArray(asked.filterNot { it.optional }.map { JsonPrimitive(it.name) })),
            )
        return LoadedPiece(
            PieceManifest(
                schemaVersion = PieceManifest.SCHEMA_VERSION,
                kind = PieceManifest.WORKFLOW,
                name = WORKFLOW,
                fingerprints = ManifestFingerprints(),
                uses = emptyList(),
                files = emptyList(),
                workflow =
                    WorkflowManifest(
                        request = request,
                        result = buildJsonObject { put("type", "object") },
                        bpmn = WorkflowFile("direct.bpmn", "", WorkflowFile.BINDING, PROCESS),
                        steps = listOf(step),
                    ),
            ),
            bpmn,
        )
    }

    private fun answer(
        bundle: Bundle,
        operation: AutomationOperation,
    ): JsonObject {
        val columns = bundle.rowSchema(operation, operation.response)?.columns.orEmpty()
        val schema = SingleRecipe.request(columns.associate { it.name to it.type })
        val properties =
            schema.getValue("properties").jsonObject.mapValues { (_, declared) ->
                // The database's digits stay as they come: the model says no scale here.
                JsonObject(declared.jsonObject - "scale")
            }
        return buildJsonObject {
            put("schema", JsonObject(schema + ("properties" to JsonObject(properties))))
            put("set", false)
        }
    }
}
