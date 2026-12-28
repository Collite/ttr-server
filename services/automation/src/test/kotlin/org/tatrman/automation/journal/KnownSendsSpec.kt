// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.StepAnswer

/** What a row keeps of a write's sends. */
class KnownSendsSpec :
    StringSpec({
        val worker = FailureCode.of("no_procedure_worker")
        val never = StepAnswer.NotSent("no worker", worker)
        val gone = StepAnswer.Wrote("done_not_confirmed", Journal.why("no_answer"))

        fun row(
            sends: KnownSends,
            attempt: Int,
            error: String? = null,
        ) = Row("call", null, "started", null, attempt, null, null, error, null, sends)

        "a late report of an earlier send does not replace what the last one met" {
            val late = StepAnswer.NotSent("away", FailureCode.of("UNAVAILABLE"))
            val sends = KnownSends().after(2, never).after(1, late)
            sends.neverLeft(1) shouldBe true
            row(sends, attempt = 2).notSent shouldBe never
        }

        "the service's own text about a send is still its own when it is read from the row" {
            val over = StepAnswer.NotSent("the step's time was over", FailureCode.OWN)
            val kept = KnownSends().after(1, over).json()
            row(KnownSends.of("$kept", 1, null), attempt = 1).notSent shouldBe over
        }

        "the version before this one reads from the row how many never left, and the first reason" {
            for ((sends, said) in listOf(
                KnownSends() to (0 to null),
                KnownSends().after(1, never).after(2, never) to (2 to null),
                KnownSends().after(1, never).after(2, gone) to (1 to "no_answer"),
                KnownSends().after(1, gone).after(2, StepAnswer.Wrote("done_not_confirmed", Journal.why("deadline"))) to
                    (0 to "no_answer"),
                // It cannot be told of the second one, and takes it for one that may have run.
                KnownSends().after(2, never) to (0 to null),
                KnownSends().after(3, gone).broke(2) to (0 to "no_answer"),
            )) {
                val json: JsonObject = sends.json()
                withClue("$sends") {
                    json["neverLeft"].toString().toInt() to json["why"]?.toString()?.trim('"') shouldBe said
                    KnownSends.of("$json", 3, null) shouldBe sends
                }
            }
        }

        "a loss that a row of an older version tells is not forgotten when a new entry breaks" {
            val sends = KnownSends.of(null, attempt = 1, error = "cut").broke(null)
            row(sends, attempt = 1, error = "no connection").unconfirmed("deadline") shouldBe Journal.why("no_answer")
            // Before a send there is nothing to lose.
            KnownSends.of(null, attempt = 0, error = "cut") shouldBe KnownSends()
        }
    })
