// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Of which routes the `review` of a deployment may speak: of those that its workflow or its recipe can decide. */
class ReviewedRoutesSpec :
    StringSpec({
        /** The sample with a deployment `one` of [piece], as `workflow: judge_each`, that reviews [routes]. */
        fun commit(
            piece: String,
            vararg routes: String,
        ): Path {
            val dir = WorkflowBundles.compiledNow()
            dir.resolve("model/worlds/hero.ttrm").let {
                val review = routes.joinToString { route -> "$route: released_sample" }
                it.writeText(
                    it.readText().trimEnd().removeSuffix("}") +
                        "\n    def deployment one { $piece, run_as: author, review: { $review } }\n}\n",
                )
            }
            return dir
        }

        fun refused(dir: Path): List<String> =
            shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics

        fun wrong(
            route: String,
            why: String,
        ) = "deployment one: its review of the route $route: $why"

        "each route that the recipe does not decide refuses the commit, and those that it decides are named" {
            val decides = "the recipe still_blocked does not decide it, only active, hand_over, not_active"
            refused(commit("recipe: still_blocked", "released", "active", "Active")) shouldContainExactly
                listOf(wrong("released", decides), wrong("Active", decides))
        }

        "every route of a recipe may be reviewed, also the one for what no rule takes" {
            val routes = arrayOf("active", "not_active", "hand_over")
            WorkflowBundles
                .load(commit("recipe: still_blocked", *routes))
                .reviewRates
                .getValue("one") shouldBe routes.associateWith { "0.05" }
            WorkflowBundles
                .load(commit("recipe: switch_block", "not_active"))
                .reviewRates
                .getValue("one")
                .keys shouldBe setOf("not_active")
        }

        "a workflow decides what its recipes decide, also in a branch, in a loop and in a workflow that it runs" {
            val blocks = "hand_over, keep, not_active, release"
            for ((workflow, routes) in listOf(
                "decide_state" to "active, hand_over, not_active",
                "release_blocked_order" to blocks,
                "judge_each" to "active, hand_over, not_active, over, short",
                "release_order" to blocks,
            )) {
                withClue(workflow) {
                    refused(commit("workflow: $workflow", "released")) shouldContainExactly
                        listOf(wrong("released", "the workflow $workflow does not decide it, only $routes"))
                    val all = routes.split(", ").toTypedArray()
                    WorkflowBundles
                        .load(commit("workflow: $workflow", *all))
                        .reviewRates
                        .getValue("one")
                        .keys shouldBe all.toSet()
                }
            }
        }

        "a workflow that asks no recipe has no route to review" {
            refused(commit("workflow: format_release", "release")) shouldContainExactly
                listOf(wrong("release", "the workflow format_release decides nothing"))
        }

        "a route and its parameter are told apart, both for one route" {
            val dir = commit("recipe: still_blocked", "released")
            dir.resolve("model/worlds/hero.ttrm").let {
                it.writeText(it.readText().replace("{ released: released_sample }", "{ released: none }"))
            }
            refused(dir).filter { it.startsWith("deployment ") } shouldContainExactly
                listOf(
                    wrong("released", "the parameter none is not in the model"),
                    wrong(
                        "released",
                        "the recipe still_blocked does not decide it, only active, hand_over, not_active",
                    ),
                )
        }

        "nothing is said of the routes where a piece is not there, for its routes are not known" {
            WorkflowBundles.load(commit("workflow: gone", "released")).warnings shouldContain
                "deployment one: the workflow gone is not loaded; it cannot be asked for"
            for ((workflow, piece) in listOf(
                "release_blocked_order" to "release_stock_block",
                "release_order" to "release_blocked_order",
            )) {
                withClue(piece) {
                    val dir = commit("workflow: $workflow", "released")
                    dir.resolve("automation/$piece").toFile().deleteRecursively() shouldBe true
                    val said =
                        runCatching { WorkflowBundles.load(dir) }
                            .exceptionOrNull()
                            .let { (it as? BundleInvalidException)?.diagnostics.orEmpty() }
                    said.filter { "its review" in it }.shouldBeEmpty()
                }
            }
        }

        "a commit that was taken in before stays, with the rate that it was approved with" {
            val dir = commit("recipe: still_blocked", "released")
            val stored = WorkflowBundles.loader().load(WorkflowBundles.checkout(dir), BundleKind.SERVED, stored = true)
            stored.reviewRates.getValue("one") shouldBe mapOf("released" to "0.05")
        }
    })
