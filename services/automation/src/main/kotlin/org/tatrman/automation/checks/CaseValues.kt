// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.runner.MAX_DIGITS
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.bindable
import org.tatrman.automation.workflow.ValueException
import org.tatrman.automation.workflow.ValueType
import org.tatrman.ttrp.cases.CaseValue
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** A value in [line] of a case file is none of its type, or a row lacks a column of its read. The value is not told. */
internal class CaseValueException(
    val line: Int,
    val detail: String,
) : RuntimeException("line $line: $detail")

/**
 * The values of a case in the types of the columns and parameters they stand for. The file itself knows texts alone:
 * a value has the type that is declared, whatever it looks like, as when a recorded decision is read back.
 */
internal object CaseValues {
    /** As JSON has it, and as `ttrp build` asks for it: `+5`, `05` and `.5` are none. */
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    /** What a float can be beside a number, in the words in which the service writes it. */
    private val NO_NUMBERS = setOf("NaN", "Infinity", "-Infinity")

    /** [value] as [type] has it; [what] names it where it is none. */
    fun of(
        value: CaseValue,
        type: String,
        what: String = "the value",
    ): Any? {
        if (value is CaseValue.Null) return null

        fun read(
            form: String,
            typed: (CaseValue.Text) -> Any?,
        ): Any =
            (value as? CaseValue.Text)?.let { orNull { typed(it) } }
                ?: throw CaseValueException(value.line, "$what is no `$type`, which is $form")

        return when (type.lowercase()) {
            "int", "integer", "bigint" ->
                read("a whole number of 64 bits at most, without quotes") { number(it)?.longValueExact() }
            "decimal", "numeric" ->
                read("a number of $MAX_DIGITS digits at most, without quotes") { number(it)?.bindable(what) }
            "float", "double", "real" -> read("a number without quotes, or `NaN`") { float(it) }
            "bool", "boolean" -> read("`true` or `false`, without quotes") { flag(it) }
            "date" -> read("a day that exists, such as `2026-01-31`") { LocalDate.parse(it.text) }
            // The database has both in UTC, the first without saying so.
            "timestamp", "datetime" ->
                read("a time, such as `\"2026-01-31T08:00:00Z\"`") { time(it.text)?.let(ValueType::utc) }
            "timestamptz" ->
                read("a time, such as `\"2026-01-31T08:00:00Z\"`") {
                    time(it.text)?.withOffsetSameInstant(ZoneOffset.UTC)
                }
            else -> read("one text, without the character NUL") { text -> text.text.takeIf { NUL !in it } }
        }
    }

    /**
     * The [rows] of an answer as the read with [columns] gives them. A column that some rows leave out is null there.
     * One that no row has fails: a read that got another column would else be answered with nulls, without a word.
     */
    fun table(
        rows: List<CaseValue.Fields>,
        columns: List<ManifestColumn>,
    ): Table {
        val names = columns.map { it.name }
        for (row in rows) {
            (row.fields.keys - names.toSet()).firstOrNull()?.let {
                throw CaseValueException(row.lineOf(it), "the read has no column `$it`")
            }
        }
        if (rows.isNotEmpty()) {
            names.firstOrNull { name -> rows.none { name in it.fields } }?.let {
                val line = rows.first().line
                throw CaseValueException(line, "no row has the column `$it`; write `$it: null` where it has none")
            }
        }
        return Table(columns, rows.map { row -> columns.map { c -> cell(row, c) } })
    }

    private fun cell(
        row: CaseValue.Fields,
        column: ManifestColumn,
    ): Any? = row.fields[column.name]?.let { of(it, column.type, "`${column.name}`") }

    /** Null for what is no number, as each of the readers below. */
    fun number(said: CaseValue.Text): BigDecimal? =
        said.text.takeIf { !said.quoted && NUMBER.matches(it) }?.toBigDecimalOrNull()

    /** The nearest one; beyond the largest there is none. */
    private fun float(said: CaseValue.Text): Double? =
        if (said.text in NO_NUMBERS) said.text.toDouble() else number(said)?.toDouble()?.takeIf { it.isFinite() }

    fun flag(said: CaseValue.Text): Boolean? = if (said.quoted) null else said.text.toBooleanStrictOrNull()

    /** Without an offset it is one in UTC, as the database has it. */
    fun time(text: String): OffsetDateTime? {
        // Most texts are none, and a parser that fails is slow.
        if (text.firstOrNull()?.let { it in '0'..'9' || it == '+' || it == '-' } != true) return null
        return orNull { OffsetDateTime.parse(text) }
            ?: orNull { LocalDateTime.parse(text).atOffset(ZoneOffset.UTC) }
    }

    /** Null where [read] fails: the message of a parser has the value. */
    private fun <T> orNull(read: () -> T?): T? =
        try {
            read()
        } catch (_: ArithmeticException) {
            null
        } catch (_: NumberFormatException) {
            null
        } catch (_: DateTimeException) {
            null
        } catch (_: ValueException) {
            null
        }
}
