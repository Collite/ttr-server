// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.workflow.RequestKey

/** Every value a workflow's manifest gives a type: of its request, of its result, and of what its steps answer. */
internal object DeclaredValues {
    /** Those whose type cannot be read here, whether a step reads them or not. */
    fun unreadable(
        workflow: WorkflowManifest,
        steps: List<WorkflowStep>,
    ): List<String> =
        ofObject("request", workflow.request) +
            ofObject("result", workflow.result) +
            steps.flatMap { step ->
                val out = step.out ?: return@flatMap emptyList()
                val name = step.path ?: step.name.orEmpty()
                if (step.kind == WorkflowStep.LET) ofValue(name, out) else ofObject(name, out["schema"] ?: out)
            }

    private fun ofObject(
        name: String,
        declared: JsonElement,
    ): List<String> {
        if (declared !is JsonObject || declared["type"] != JsonPrimitive("object")) return listOf(name)
        return (declared["properties"] as? JsonObject).orEmpty().flatMap { (field, value) ->
            ofValue("$name.$field", value)
        }
    }

    private fun ofValue(
        name: String,
        declared: JsonElement,
    ) = if (RequestKey.isReadable(declared)) emptyList() else listOf(name)
}
