// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowBundles

/** A workflow drawn from its manifest: what stands where, what follows what, and what reads what. */
class WorkflowGraphSpec :
    StringSpec({
        fun loaded(dir: java.nio.file.Path): Bundle =
            WorkflowBundles.load(dir).also { dir.toFile().deleteRecursively() }
        val now = loaded(WorkflowBundles.compiledNow())

        fun Bundle.graph(name: String) = checkNotNull(WorkflowGraph.of(pieces.getValue(name)))

        fun JsonObject.all(part: String) = getValue(part).jsonArray.map { it.jsonObject }

        fun JsonObject.word(name: String) = get(name)?.jsonPrimitive?.content

        /** `a -next-> b`, with the reference of what is used, or the value of a branch. */
        fun JsonObject.edges(kinds: Set<String>) =
            all("edges").filter { it.word("kind") in kinds }.map {
                val edge = "${it.word("from")} -${it.word("kind")}-> ${it.word("to")}"
                listOfNotNull(edge, it.word("ref"), it.word("value")).joinToString(" ")
            }

        val order = setOf("next", "branch", "round")

        "both branches of an if go on behind it, and what a step reads leads to it from where it was answered" {
            val graph = now.graph("one_of_a_set")
            graph.all("steps").map { it.word("path") } shouldBe
                listOf("blocks", "block", "kind", "if_1", "verdict", "ttr_return_1")
            graph.edges(order) shouldContainExactlyInAnyOrder
                listOf(
                    "blocks -next-> block",
                    "block -next-> kind",
                    "kind -next-> if_1",
                    "if_1 -branch-> verdict true",
                    "verdict -next-> ttr_return_1",
                    "if_1 -branch-> ttr_return_1 else",
                )
            graph.edges(setOf("uses")) shouldContainExactlyInAnyOrder
                listOf(
                    "blocks -uses-> block blocks.block_id",
                    "block -uses-> kind block.block_type",
                    "block -uses-> if_1 block.block_type",
                    "blocks -uses-> verdict blocks.block_id",
                    "blocks -uses-> ttr_return_1 blocks.block_id",
                    "kind -uses-> ttr_return_1 kind",
                    "verdict -uses-> ttr_return_1 verdict.route",
                )
        }

        "a loop leads into its round and past it, and a do names its workflow and none of that one's steps" {
            val graph = now.graph("judge_each")
            val steps = graph.all("steps").associateBy { it.word("path") }
            steps.keys shouldBe setOf("blocks", "per_block", "per_block/verdict", "per_block/lines", "ttr_return_1")
            steps.getValue("per_block/lines").let {
                it.word("workflow") shouldBe "lines_inside"
                it.word("loop") shouldBe "per_block"
            }
            steps.getValue("per_block").word("item") shouldBe "block"
            steps.getValue("per_block/verdict").word("recipe") shouldBe "still_blocked"
            steps.getValue("blocks").let {
                it.word("operation") to it["write"] shouldBe ("read_blocks_of_order" to JsonPrimitive(false))
            }
            graph.edges(order) shouldContainExactlyInAnyOrder
                listOf(
                    "blocks -next-> per_block",
                    "per_block -round-> per_block/verdict",
                    "per_block/verdict -next-> per_block/lines",
                    "per_block -next-> ttr_return_1",
                )
            // An item is a row of the set that the loop goes over.
            graph.edges(setOf("uses")) shouldContainExactlyInAnyOrder
                listOf("blocks -uses-> per_block blocks", "blocks -uses-> per_block/verdict block.block_id")
        }

        "of every sample each step is there once, each edge leads between two of them, and no expression is told" {
            val samples =
                listOf(now, loaded(WorkflowBundles.compiled()), loaded(WorkflowBundles.copy()))
                    .flatMap { it.pieces.values }
                    .filter { it.manifest.workflow != null }
            samples.shouldNotBeEmpty()
            for (piece in samples) {
                withClue(piece.name) {
                    val graph = checkNotNull(WorkflowGraph.of(piece))
                    val paths = graph.all("steps").map { it.word("path") }
                    paths.shouldBeUnique()
                    paths.size shouldBe piece.steps.size
                    graph.all("edges").filter { it.word("from") !in paths || it.word("to") !in paths }.shouldBeEmpty()
                    // All but the first are led to, for these samples have nothing behind an end.
                    val led =
                        graph
                            .all("edges")
                            .filter { it.word("kind") != "uses" }
                            .map { it.word("to") }
                            .toSet()
                    (paths.toSet() - led) shouldBe setOf(paths.first())
                    for (expression in piece.steps.mapNotNull { it.expr }) "$graph" shouldNotContain expression
                }
            }
        }

        "what is no workflow has no graph" {
            WorkflowGraph.of(now.pieces.getValue("still_blocked")) shouldBe null
        }
    })
