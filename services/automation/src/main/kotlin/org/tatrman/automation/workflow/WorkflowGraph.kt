// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowBranch
import org.tatrman.automation.bundle.WorkflowStep

/**
 * A workflow as somebody draws it, from its manifest alone: its steps, in the order of the text, and what leads from
 * one to another. A step is named by its path. The journal's path of a step in a round has the round's number beside
 * the loop's name, so the two can be laid over each other. A `do` names the workflow that it runs, and has nothing of
 * that one's steps.
 *
 * No text of a statement, of a prompt or of an expression is in it.
 */
internal class WorkflowGraph private constructor(
    private val piece: LoadedPiece,
) {
    private val steps = mutableListOf<JsonObject>()
    private val edges = mutableListOf<JsonObject>()

    /** What leads out of the step [from] to the one that comes next. */
    private class Way(
        val from: String,
        val kind: String,
        val branch: WorkflowBranch? = null,
    )

    /** Draws [all] one after the other. [open] leads to the first; what leads on from the last is answered. */
    private fun draw(
        all: List<WorkflowStep>,
        loop: String?,
        open: List<Way>,
    ): List<Way> = all.fold(open) { ways, step -> draw(step, loop, ways) }

    private fun draw(
        step: WorkflowStep,
        loop: String?,
        open: List<Way>,
    ): List<Way> {
        // An end has an id and no path; the ends of two rounds may have the same.
        val at = step.path ?: listOfNotNull(loop, step.id).joinToString("/")
        steps += node(step, at, loop)
        for (way in open) {
            edge(way.from, at, way.kind) {
                way.branch?.let {
                    put("branch", it.branch)
                    put("value", it.value)
                }
            }
        }
        for (name in references(step)) {
            Reference(piece, name).path?.let { source -> edge(source, at, "uses") { put("ref", name) } }
        }
        return when (step.kind) {
            in WorkflowStep.ENDS -> emptyList()
            in WorkflowStep.BRANCHING -> {
                val branches = step.branches.orEmpty()
                val behind = branches.flatMap { draw(it.steps, loop, listOf(Way(at, "branch", it))) }
                // Without an else a value that is none of the cases goes on behind it.
                if (branches.any { it.branch == ELSE }) behind else behind + Way(at, "next")
            }
            WorkflowStep.FOR_EACH -> {
                draw(step.steps.orEmpty(), at, listOf(Way(at, "round")))
                listOf(Way(at, "next"))
            }
            else -> listOf(Way(at, "next"))
        }
    }

    private fun node(
        step: WorkflowStep,
        at: String,
        loop: String?,
    ) = buildJsonObject {
        put("path", at)
        put("kind", step.kind)
        step.name?.let { put("name", it) }
        loop?.let { put("loop", it) }
        step.operation?.let { put("operation", it) }
        step.writes?.let { put("write", it) }
        if (step.needsApproval) put("approval", "required")
        step.recipe?.let { put("recipe", it.name) }
        step.workflow?.let { put("workflow", it.name) }
        step.item?.let { put("item", it) }
    }

    private fun edge(
        from: String,
        to: String,
        kind: String,
        more: JsonObjectBuilder.() -> Unit,
    ) {
        edges +=
            buildJsonObject {
                put("from", from)
                put("to", to)
                put("kind", kind)
                more()
            }
    }

    /** What the step reads, as its manifest names it. */
    private fun references(step: WorkflowStep): Set<String> =
        buildSet {
            step.input
                .orEmpty()
                .values
                .forEach { add(it.ref) }
            for (named in listOf(step.key, step.given, step.value)) addAll(named.orEmpty().values)
            step.over?.let { add(it) }
        }

    companion object {
        private const val ELSE = "else"

        /** Null when [piece] is no workflow. */
        fun of(piece: LoadedPiece): JsonObject? {
            val workflow = piece.manifest.workflow ?: return null
            val graph = WorkflowGraph(piece)
            graph.draw(workflow.steps, null, emptyList())
            return buildJsonObject {
                put("workflow", piece.name)
                put("fingerprint", piece.manifest.fingerprints.text)
                put("steps", JsonArray(graph.steps))
                put("edges", JsonArray(graph.edges))
            }
        }
    }
}
