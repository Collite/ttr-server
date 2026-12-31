// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.runner.Table
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CaseValue
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime

/** The values of a case in the types of the columns they answer for, the same types as a recorded decision is read with. */
class CaseValuesSpec :
    StringSpec({
        /** `v:` of a case's request; the value stands in line 6. */
        fun value(written: String): CaseValue =
            (
                CaseFile.parse(
                    """
                    |piece: { kind: workflow, name: w }
                    |cases:
                    |  - name: it
                    |    asOf: "2026-03-04T05:06:07Z"
                    |    request:
                    |      v: $written
                    |    responses: {}
                    |    result: { status: done }
                    """.trimMargin(),
                ) as CaseFile.Runs
            ).cases
                .single()
                .request.fields
                .getValue("v")

        fun rows(written: String): List<CaseValue.Fields> =
            (value(written) as CaseValue.Items).items.map { it as CaseValue.Fields }

        fun columns(vararg columns: Pair<String, String>) = columns.map { (name, type) -> ManifestColumn(name, type) }

        "a value is read by the type of its column, and not by how it looks" {
            for ((written, type, value) in listOf(
                Triple("7", "bigint", 7L),
                Triple("7", "int", 7L),
                Triple("7.0", "integer", 7L),
                Triple("40.10", "decimal", BigDecimal("40.10")),
                Triple("7", "numeric", BigDecimal("7")),
                Triple("0.5", "float", 0.5),
                Triple("7", "double", 7.0),
                // So the service writes what JSON has no word for.
                Triple("\"Infinity\"", "real", Double.POSITIVE_INFINITY),
                Triple("\"-Infinity\"", "double", Double.NEGATIVE_INFINITY),
                Triple("\"NaN\"", "float", Double.NaN),
                Triple("true", "bool", true),
                Triple("false", "boolean", false),
                Triple("2026-12-30", "date", LocalDate.of(2026, 12, 30)),
                Triple("\"2026-12-30\"", "date", LocalDate.of(2026, 12, 30)),
                Triple("\"2026-12-30T08:00:00\"", "timestamp", LocalDateTime.of(2026, 12, 30, 8, 0)),
                Triple("\"2026-12-30T08:00:00Z\"", "datetime", LocalDateTime.of(2026, 12, 30, 8, 0)),
                Triple("\"2026-12-30T08:00:00Z\"", "timestamptz", OffsetDateTime.parse("2026-12-30T08:00:00Z")),
                // A text stays what is written, quoted or not.
                Triple("007", "text", "007"),
                Triple("40.10", "text", "40.10"),
                Triple("no", "text", "no"),
                Triple("true", "text", "true"),
                Triple("2026-12-30", "varchar", "2026-12-30"),
                Triple("\"null\"", "text", "null"),
                Triple("\"\"", "text", ""),
            )) {
                withClue("$written as $type") { CaseValues.of(value(written), type) shouldBe value }
            }
        }

        "a null is a null in every type, and only without quotes" {
            for (type in listOf("bigint", "decimal", "float", "bool", "date", "timestamp", "timestamptz", "text")) {
                for (written in listOf("null", "~", "")) CaseValues.of(value(written), type) shouldBe null
            }
            shouldThrow<CaseValueException> { CaseValues.of(value("\"null\""), "bigint") }
        }

        "a value that its type does not have fails with the line and the type, and never with the value" {
            for ((written, type) in listOf(
                "zq-seven" to "bigint",
                "7.5" to "bigint",
                "9223372036854775808" to "bigint",
                "zq-1" to "decimal",
                "zq-half" to "float",
                "yes" to "bool",
                "TRUE!" to "boolean",
                "2026-02-30" to "date",
                "\"2026-12-30T08:00:00Z\"" to "date",
                "\"2026-12-30\"" to "timestamp",
                "zq-now" to "timestamptz",
                "[zq-list]" to "text",
                "{ zq: map }" to "text",
                "[7]" to "bigint",
            )) {
                val refused =
                    withClue("$written as $type") {
                        shouldThrow<CaseValueException> { CaseValues.of(value(written), type) }
                    }
                withClue("$written as $type: ${refused.message}") {
                    refused.line shouldBe 6
                    refused.message shouldContain "line 6"
                    refused.message shouldContain type
                    refused.message shouldNotContain written.trim('"')
                    refused.message shouldNotContain "zq"
                    // The parser's own message has the value.
                    refused.cause shouldBe null
                }
            }
        }

        "a number in quotes is no number, and a flag in quotes no flag" {
            for ((written, type) in listOf(
                "\"7\"" to "bigint",
                "'0.5'" to "decimal",
                "\"1\"" to "float",
                "\"true\"" to "bool",
            )) {
                withClue("$written as $type") {
                    shouldThrow<CaseValueException> { CaseValues.of(value(written), type) }.line shouldBe 6
                }
            }
        }

        "a table takes its rows by the columns of the read, in the read's order" {
            val read = columns("id" to "bigint", "said" to "text", "low" to "decimal")
            CaseValues.table(rows("[{ low: 1.5, id: 1, said: a }, { id: 2, said: null, low: 2 }]"), read) shouldBe
                Table(read, listOf(listOf(1L, "a", BigDecimal("1.5")), listOf(2L, null, BigDecimal("2"))))
        }

        "a column that some rows leave out is null there; one that no row has fails, by its name" {
            val read = columns("id" to "bigint", "said" to "text")
            CaseValues.table(rows("[{ id: 1 }, { id: 2, said: b }]"), read) shouldBe
                Table(read, listOf(listOf(1L, null), listOf(2L, "b")))
            shouldThrow<CaseValueException> { CaseValues.table(rows("[{ id: 1 }, { id: 2 }]"), read) }.let {
                it.message shouldContain "`said`"
                it.line shouldBe 6
            }
            // Written as a null it is there.
            CaseValues.table(rows("[{ id: 1, said: null }]"), read).rows shouldBe listOf(listOf(1L, null))
        }

        "an answer without rows lacks no column" {
            val read = columns("id" to "bigint", "said" to "text")
            CaseValues.table(rows("[]"), read) shouldBe Table(read, emptyList())
        }

        "a value of a row that does not fit names its column too" {
            val read = columns("id" to "bigint", "low" to "decimal")
            val refused =
                shouldThrow<CaseValueException> { CaseValues.table(rows("[{ id: 1, low: zq-low }]"), read) }
            refused.message shouldContain "`low`"
            refused.message shouldContain "line 6"
            refused.message shouldNotContain "zq-low"
        }
    })
