// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.tatrman.ttr.metadata.model.RowSchemaColumn

/** The values of a write that a person has to approve. */
class ProposalSpec :
    StringSpec({
        val columns =
            listOf(
                RowSchemaColumn("invoice", "int"),
                RowSchemaColumn("amount", "decimal", optional = true, length = 6, precision = 2),
                RowSchemaColumn("paid_on", "date", optional = true),
                RowSchemaColumn("said", "text", optional = true, length = 4),
            )

        fun json(text: String) = Json.parseToJsonElement(text).jsonObject

        fun of(given: String) = Proposal.of(columns, json(given))

        "every parameter is there in the operation's order, and null where nothing is given" {
            of("""{"said": "ok", "invoice": 7}""").toString() shouldBe
                """{"invoice":7,"amount":null,"paid_on":null,"said":"ok"}"""
            of("""{"invoice": 7, "amount": 1234.50, "paid_on": "2026-12-30", "said": "žluť"}""").toString() shouldBe
                """{"invoice":7,"amount":1234.50,"paid_on":"2026-12-30","said":"žluť"}"""
            // A database counts characters, and one of these is two in a text of Java.
            of("""{"invoice": 7, "said": "😀😀😀😀"}""").toString() shouldBe
                """{"invoice":7,"amount":null,"paid_on":null,"said":"😀😀😀😀"}"""
        }

        "a length is of a text, and not of a date or a time" {
            val timed =
                listOf(
                    RowSchemaColumn("on", "date", length = 4),
                    RowSchemaColumn("at", "timestamp", length = 4),
                )
            Proposal.of(timed, json("""{"on": "2026-12-30", "at": "2026-12-30T08:00:00Z"}""")).toString() shouldBe
                """{"on":"2026-12-30","at":"2026-12-30T08:00:00Z"}"""
        }

        "a value that does not fit its parameter is refused, by the parameter's name and without the value" {
            for ((given, why) in listOf(
                """{"amount": 1}""" to "invoice is missing",
                """{"invoice": null}""" to "invoice is missing",
                """{"invoice": "seven"}""" to "invoice must be integer",
                """{"invoice": 7.5}""" to "invoice must be integer",
                """{"invoice": 7, "amount": 12345.6}""" to "amount must have at most 4 digits before the point",
                """{"invoice": 7, "amount": 1.234}""" to "amount must have at most 2 digits after the point",
                """{"invoice": 7, "paid_on": "tomorrow"}""" to "paid_on must be string (date)",
                """{"invoice": 7, "said": "maybe"}""" to "said must have at most 4 characters",
                """{"invoice": 7, "said": "😀😀😀😀😀"}""" to "said must have at most 4 characters",
                """{"invoice": 7, "other": 1, "said": "maybe"}""" to "said must have at most 4 characters",
            )) {
                withClue(given) {
                    shouldThrow<ValueException> { of(given) }.message shouldBe
                        "the values do not fit the operation, and nobody can approve them so: $why"
                }
            }
        }
    })
