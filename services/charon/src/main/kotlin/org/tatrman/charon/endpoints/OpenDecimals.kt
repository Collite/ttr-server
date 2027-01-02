// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.core.DbDialect
import org.tatrman.charon.core.DbTypeMapping
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.ResultSetMetaData
import java.sql.Statement

/**
 * A decimal column of PostgreSQL whose declaration does not fit an Arrow decimal: `numeric` without digits, which most
 * computed columns of a view are too, one of more than 38 digits, and one whose scale lies outside its precision, such
 * as `numeric(3,5)`. Only its amounts tell which type keeps them, so the database is asked about them first.
 */
internal class OpenDecimal(
    /** From 1, as the driver counts. */
    val index: Int,
    name: String,
    precision: Int,
    scale: Int,
    /** What [DbTypeMapping] makes of the declaration. It stays wherever it keeps every amount. */
    private val plain: ArrowType.Decimal,
) {
    private val digits: Int
    private val mostDecimals: Int

    init {
        val signed = DbTypeMapping.signedScale(scale)
        digits = if (precision <= 0) MOST_DIGITS else minOf(maxOf(precision, precision - signed, signed), MOST_DIGITS)
        mostDecimals = if (precision <= 0) DECIMALS_WITHOUT_DECLARATION else signed.coerceIn(0, MOST_DIGITS)
    }

    private val quoted = "\"" + name.replace("\"", "\"\"") + "\""

    val question = "max(abs($quoted)), bool_or($quoted <> round($quoted, ${plain.scale}))"

    /** The decimals give way to the digits before the point of the [largest] amount. */
    fun typeFor(
        largest: BigDecimal?,
        plainCutsOne: Boolean,
    ): ArrowType.Decimal {
        fun fits(
            digits: Int,
            decimals: Int,
        ) = largest == null || largest.setScale(decimals, RoundingMode.HALF_UP).precision() <= digits

        if (!plainCutsOne && fits(plain.precision, plain.scale)) return plain
        return ArrowType.Decimal(digits, (mostDecimals downTo 0).firstOrNull { fits(digits, it) } ?: 0, 128)
    }
}

/** The types of the columns that had to be looked at, by their index. */
internal typealias DecimalTypes = Map<Int, ArrowType.Decimal>

internal fun openDecimals(
    md: ResultSetMetaData,
    dialect: DbDialect,
): List<OpenDecimal> {
    // SQL Server always says the digits, and never more than 38.
    if (dialect != DbDialect.POSTGRES) return emptyList()
    return (1..md.columnCount).mapNotNull { i ->
        val field = DbTypeMapping.jdbcColumnToField(md, i)
        val plain = field.type as? ArrowType.Decimal ?: return@mapNotNull null
        val precision = md.getPrecision(i)
        val scale = md.getScale(i)
        val isOpen = precision <= 0 || scale > precision || (precision > MOST_DIGITS && scale > 0)
        if (isOpen) OpenDecimal(i, field.name, precision, scale, plain) else null
    }
}

/** Reads the whole [table] once for the types of its [open] columns, and asks nothing when it has none. */
internal fun lookAtDecimals(
    statement: Statement,
    table: String,
    open: List<OpenDecimal>,
): DecimalTypes {
    if (open.isEmpty()) return emptyMap()
    return statement.executeQuery("SELECT ${open.joinToString { it.question }} FROM $table").use { answer ->
        answer.next()
        open.withIndex().associate { (n, column) ->
            // NaN and Infinity are no BigDecimal. The driver refuses them when their row is read.
            val largest = answer.getString(2 * n + 1)?.toBigDecimalOrNull()
            column.index to column.typeFor(largest, answer.getBoolean(2 * n + 2))
        }
    }
}

internal fun schemaWith(
    md: ResultSetMetaData,
    types: DecimalTypes,
): Schema =
    Schema(
        DbTypeMapping.schemaFromMetadata(md).fields.mapIndexed { i, field ->
            val type = types[i + 1] ?: return@mapIndexed field
            Field(field.name, FieldType(field.isNullable, type, null), null)
        },
    )

private const val MOST_DIGITS = 38

/** An average or a quotient can have more, and 20 digits before the point have room beside them. */
private const val DECIMALS_WITHOUT_DECLARATION = 18
