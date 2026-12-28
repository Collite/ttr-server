// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File

/** What the caller of a run reads instead of a text from outside. */
class FailureTextsSpec :
    StringSpec({
        "the reference page prints the table, whole and in its order" {
            val page = File("../../docs/reference/units/automation.md").readText()
            val rows = page.substringAfter("<!-- failure codes -->").substringBefore("<!-- end of failure codes -->")
            val printed = rows.lines().filter { it.startsWith("| `") }
            printed shouldBe FailureTexts.sentences.map { (code, sentence) -> "| `$code` | $sentence |" }
        }

        "a sentence is short, and names no place" {
            val place = Regex("[0-9/{}.]|:\\S")
            FailureTexts.sentences
                .filterValues { it.length > 100 || place.containsMatchIn(it) }
                .keys
                .shouldBeEmpty()
        }

        "an unknown code is named; one that is missing or no plain word is not repeated" {
            FailureTexts.of("no_such_code") shouldBe
                "no_such_code: the call failed with a code this service has no sentence for"
            val broken = "step-broken: an unexpected error ended the step"
            for (code in listOf(null, "", "db1.internal", "db1 5432", "a:b", "x".repeat(65))) {
                withClue("$code") { FailureTexts.of(code) shouldBe broken }
            }
        }

        "only a text that is said to be the service's own is read whole" {
            FailureTexts.read("the parcel is too heavy", FailureCode.OWN) shouldBe "the parcel is too heavy"
            val broken = "step-broken: an unexpected error ended the step"
            FailureTexts.read("db1.internal is away", FailureCode.of(null)) shouldBe broken
            FailureTexts.read("db1.internal is away", FailureCode.stored(null)) shouldBe broken
            // What the ledger keeps for the service's own text is no code that somebody else can send.
            FailureCode.stored(FailureCode.OWN.value) shouldBe FailureCode.OWN
            FailureTexts.read("db1.internal is away", FailureCode.of(FailureCode.OWN.value)) shouldBe broken
            // The code alone does not make a text the service's own: `query` may answer with any code.
            FailureTexts.read("db1.internal: relation erp.x", FailureCode.of("identity-refused")) shouldBe
                "identity-refused: the identity provider gave no token"
            FailureTexts.read("db1.internal: relation erp.x", FailureCode.of("identity-unavailable")) shouldBe
                "identity-unavailable: the identity provider could not be reached"
            FailureTexts.read("db1.internal is away", FailureCode.of("UNAVAILABLE")) shouldBe
                "UNAVAILABLE: the query service could not be reached"
        }
    })
