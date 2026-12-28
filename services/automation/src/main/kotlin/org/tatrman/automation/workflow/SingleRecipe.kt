// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.NamedFingerprint
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.bundle.WorkflowFile
import org.tatrman.automation.bundle.WorkflowManifest
import org.tatrman.automation.bundle.WorkflowStep

/**
 * A recipe that is asked for by itself runs as a workflow of one `decide`. Its process is a part of this service and the
 * same for every recipe; which one it decides, the run's row says.
 */
internal object SingleRecipe {
    /** What the ledger has for the workflow of such a run. No text can give a workflow this name. */
    const val WORKFLOW = "(recipe)"

    const val PROCESS = "ttr_recipe"
    const val STEP = "decide"

    private val bpmn: String =
        checkNotNull(javaClass.getResourceAsStream("/workflow/recipe.bpmn")) { "the process of a recipe is not there" }
            .use { it.readBytes().decodeToString() }

    fun workflow(bundle: String?) = Workflow(WORKFLOW, PROCESS, bpmn, bundle = bundle)

    /** [recipe] as the workflow it runs as, under its own name; its request is the recipe's key. */
    fun of(
        recipe: LoadedPiece,
        /** False for every candidate the recipe finds. */
        keyed: Boolean,
    ): LoadedPiece {
        val columns = if (keyed) checkNotNull(recipe.recipe) { "${recipe.name} is no recipe" }.keyTypes else emptyMap()
        val text = recipe.manifest.fingerprints.text
        val step =
            WorkflowStep(
                kind = WorkflowStep.DECIDE,
                name = STEP,
                path = STEP,
                recipe = NamedFingerprint(recipe.name, text),
                key = columns.keys.associateWith { "request.$it" },
            )
        return LoadedPiece(
            recipe.manifest.copy(
                kind = PieceManifest.WORKFLOW,
                workflow =
                    WorkflowManifest(
                        request = request(columns),
                        result = buildJsonObject { put("type", "object") },
                        bpmn = WorkflowFile("recipe.bpmn", "", WorkflowFile.BINDING, PROCESS),
                        steps = listOf(step),
                    ),
            ),
            bpmn,
        )
    }

    /** A request that has all of [columns], each in its type. */
    fun request(columns: Map<String, String?>): JsonObject =
        buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", JsonArray(columns.keys.map(::JsonPrimitive)))
            put("properties", JsonObject(columns.mapValues { schema(it.value) }))
        }

    /** Nobody reads what its step gives: the decisions are in the run's result. */
    fun runs(piece: LoadedPiece): Boolean =
        piece.manifest.workflow
            ?.bpmn
            ?.processKey == PROCESS

    /** A type that is not known, or a column that is not there, is declared in a way that cannot be read. */
    private fun schema(type: String?): JsonObject =
        buildJsonObject {
            when (type?.lowercase()) {
                "int", "integer", "bigint" -> put("type", "integer")
                // With its digits, or it would be read as a float.
                "decimal", "numeric" -> {
                    put("type", "number")
                    put("precision", PRECISION)
                    put("scale", SCALE)
                }
                "float", "double", "real" -> put("type", "number")
                "bool", "boolean" -> put("type", "boolean")
                "text", "varchar", "char", "string" -> put("type", "string")
                "date" -> {
                    put("type", "string")
                    put("format", "date")
                }
                "timestamp", "datetime", "timestamptz" -> {
                    put("type", "string")
                    put("format", "date-time")
                }
            }
        }

    private const val PRECISION = 38
    private const val SCALE = 10
}
