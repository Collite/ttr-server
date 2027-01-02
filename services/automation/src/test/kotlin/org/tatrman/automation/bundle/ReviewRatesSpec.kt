// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The share of a route's decisions that a person looks at: which parameter it is, and what the parameter may say. */
class ReviewRatesSpec :
    StringSpec({
        /** The sample, where the deployment `release_blocked_order` has [review], and [parameters] are in the model. */
        fun commit(
            review: String?,
            vararg parameters: String,
        ): Path {
            val dir = WorkflowBundles.compiled()
            dir.resolve("model/worlds/hero.ttrm").let {
                val before = ",\n        review: { released: released_sample }"
                it.writeText(it.readText().replace(before, if (review == null) "" else ",\n review: { $review }"))
            }
            parameters.forEachIndexed { i, value ->
                val folder = dir.resolve("automation/rates$i").createDirectories()
                folder.resolve("rates.ttrm").writeText(
                    "package hartland.automation.rates$i\nmodel automation\n\n" +
                        "def parameter share { type: decimal, value: $value }\n",
                )
            }
            return dir
        }

        fun rates(b: Bundle) = b.reviewRates.getValue("release_blocked_order")

        fun refused(dir: Path): List<String> =
            shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics

        "a rate is a decimal from 0 to 1 with four digits at most, by its value and not by its text" {
            for (value in listOf("0", "1", "0.05", "0.0001", "0.9999", "0.10000", "1.0", "1e-1")) {
                withClue(value) {
                    rates(WorkflowBundles.load(commit("release: share", value))) shouldBe mapOf("release" to value)
                }
            }
            for (value in listOf("0.00005", "-0.1", "1.1", "1.0001", "1e-5", "\"0.1\"", "\"often\"", "true")) {
                withClue(value) {
                    refused(commit("release: share", value)) shouldContain
                        "deployment release_blocked_order: its review of the route release: " +
                        "the parameter share is no decimal from 0 to 1 with four digits at most"
                }
            }
        }

        "a parameter that is not there refuses the commit, and each route is told by itself" {
            // The model's own reader says it too, with the line.
            refused(commit("release: share, keep: none")).filter { it.startsWith("deployment ") } shouldContainExactly
                listOf("release" to "share", "keep" to "none").map { (route, parameter) ->
                    "deployment release_blocked_order: its review of the route $route: " +
                        "the parameter $parameter is not in the model"
                }
        }

        "a parameter that two packages define refuses the commit, also with one value and one taken in before" {
            val several = "which several packages define: hartland.automation.rates0, hartland.automation.rates1"
            val same = commit("release: share", "0.05", "0.05")
            refused(same).single() shouldEndWith several
            shouldThrow<BundleInvalidException> {
                WorkflowBundles.loader().load(WorkflowBundles.checkout(same), BundleKind.SERVED, stored = true)
            }.diagnostics.single() shouldEndWith several
            // With two values the two files are named beside it.
            for (other in listOf("0.1", "0.050", "\"0.05\"")) {
                withClue(other) {
                    refused(commit("release: share", "0.05", other)) shouldContain
                        "deployment release_blocked_order: its review of the route release: " +
                        "the parameter share has several values, in automation/rates0/rates.ttrm " +
                        "and automation/rates1/rates.ttrm"
                }
            }
        }

        "a commit that was taken in before stays, and has no rate where it cannot be read" {
            val dir = commit("release: share, keep: released_sample", "0.00005")
            val stored = WorkflowBundles.loader().load(WorkflowBundles.checkout(dir), BundleKind.SERVED, stored = true)
            rates(stored) shouldBe mapOf("keep" to "0.05")
        }

        "a deployment without a review has no rates" {
            WorkflowBundles.load(commit(null)).reviewRates shouldBe mapOf("release_blocked_order" to emptyMap())
        }
    })
