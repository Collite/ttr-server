// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.workflow.ValueException
import java.math.BigDecimal

/** A number is bound and loaded exactly, or refused by its name: the driver makes a null of one with too many digits. */
class DecimalDigitsSpec :
    StringSpec({
        val whole = BigDecimal("9".repeat(38))
        val fraction = BigDecimal("0." + "1".repeat(38))

        fun load(vararg numbers: BigDecimal?): List<Any?> =
            DuckDbCombiner().use { db ->
                db.load("t", Table(listOf(ManifestColumn("n", "decimal")), numbers.map { listOf(it) }))
                db.query("SELECT n FROM t", emptyMap()).rows.map { it.single() }
            }

        fun bind(number: BigDecimal): Any? =
            DuckDbCombiner().use { db ->
                db
                    .query("SELECT :n AS n", mapOf("n" to BoundValue("decimal", number)))
                    .rows
                    .single()
                    .single()
            }

        "38 digits are held, before the point and after it, and as a power of ten" {
            for (number in listOf(whole, fraction, whole.negate())) {
                load(number, null) shouldBe listOf(number, null)
                bind(number) shouldBe number
            }
            bind(BigDecimal("1E+3")) shouldBe BigDecimal(1000)
            load(BigDecimal("1E+3")) shouldBe listOf(BigDecimal(1000))
        }

        "39 digits are refused, and named" {
            for (number in listOf(BigDecimal("9".repeat(39)), BigDecimal("0." + "1".repeat(39)), BigDecimal("1E+38"))) {
                shouldThrow<ValueException> { bind(number) }.message shouldBe "the parameter n has more than 38 digits"
                shouldThrow<ValueException> { load(number) }.message shouldBe
                    "the column n of t needs numbers of more than 38 digits"
            }
            // Each by itself would do; no column can hold both.
            shouldThrow<ValueException> { load(whole, BigDecimal("0.5")) }.message shouldBe
                "the column n of t needs numbers of more than 38 digits"
        }
    })
