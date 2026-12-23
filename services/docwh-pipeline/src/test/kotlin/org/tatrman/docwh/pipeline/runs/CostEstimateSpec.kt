// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.state.JobRow

/** A job's estimate says what it leaves out: the families without a limit, the retries, the second run at promotion. */
class CostEstimateSpec :
    StringSpec({
        /** One review document run live, then the estimate of [family]'s next version, its manifests edited by [edits]. */
        fun estimate(
            family: String,
            vararg edits: Pair<String, (String) -> String>,
        ): JobRow {
            val h1 = Harness()
            h1.register(Registrations.of("review-001.en"))
            h1.runToEnd()
            val root = TestPack.copy().edit("processors/$family.yaml") { it.replace("version: 1", "version: 2") }
            edits.forEach { (f, e) -> root.edit("processors/$f.yaml") { t -> e(t).also { check(it != t) } } }
            return Harness(PackLoader.load(root), shared = h1).lifecycle.reprocess(family, "", null, "")
        }

        val limit = "compile" to { t: String -> t.replace("budget: {", "budget: { max_cost_per_run_usd: 0.05,") }

        "compile without a limit is named in the detail and not in the sum" {
            val job = estimate("compile")
            job.costEstimateUsd shouldBe 0.0
            job.detail shouldBe "no limit for embed-chunks, compile: the cost of these steps comes on top"
        }

        "compile with a limit is in the sum twice, for the job and for its promotion; its retries are said" {
            val job = estimate("compile", limit)
            job.costEstimateUsd shouldBe (0.10 plusOrMinus 1e-9)
            job.detail!! shouldContain "cost up to 0.1 USD for one attempt of each step, 0.3 USD with every retry"
            job.detail!! shouldContain "no limit for embed-chunks:" // nothing limits an embed
        }

        "a family that reads compile's pages is counted twice too" {
            val pages =
                "embed-chunks" to { t: String ->
                    t.replace("budget: {", "budget: { max_cost_per_run_usd: 0.001,")
                }
            val job = estimate("compile", limit, pages)
            job.costEstimateUsd shouldBe (0.10 + 2 * 2 * 0.001 plusOrMinus 1e-9) // two sections, each embedded twice
        }

        "a compile that is a mentor (SHADOW) is counted once" {
            val mentor = "compile" to { t: String -> limit.second(t).replace("role: primary", "role: mentor") }
            estimate("compile", mentor).costEstimateUsd shouldBe (0.05 plusOrMinus 1e-9)
        }

        "a job over free families only names no family without a limit" {
            estimate("lemmatize").detail shouldBe null
        }
    })
