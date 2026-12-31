// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.stages

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.TableHint
import java.util.regex.Pattern

/** A collation, the type of a CONVERT and a table hint are texts in a plan. Each of them has to be a plain name. */
internal object PlainNames {
    const val NOT_PLAIN = "name_not_plain"

    /** What [plan] has to say in another way, as a message for the caller, or null. */
    fun refusal(plan: PlanNode): String? = refusalIn(plan)

    /** Every field of every message is read, not a list of node kinds: a new kind needs nothing here. */
    private fun refusalIn(message: Message): String? {
        when (message) {
            is Literal, is ColumnRef -> return null
            is FunctionCall -> inCall(message)?.let { return it }
            is TableHint -> if (!HINT.fits(written(message), LONGEST_HINT)) return A_HINT
        }
        for ((field, value) in message.allFields) {
            if (field.javaType != FieldDescriptor.JavaType.MESSAGE) continue
            val parts = if (field.isRepeated) value as List<*> else listOf(value)
            parts.firstNotNullOfOrNull { refusalIn(it as Message) }?.let { return it }
        }
        return null
    }

    /** The name of a function counts in capitals and in small letters alike. */
    private fun inCall(call: FunctionCall): String? =
        when (call.operation.lowercase()) {
            "collate" -> A_COLLATION.takeUnless { COLLATION.fits(call.text(1), LONGEST_NAME) }
            "convert", "try_convert" ->
                A_TYPE.takeUnless { TYPE.fits(call.text(0), LONGEST_NAME) && call.hasPlainStyle() }
            else -> null
        }

    /** The names travel as text literals. Another expression in that place, a column or a call, is none. */
    private fun FunctionCall.text(operand: Int): String? =
        operandsList
            .getOrNull(operand)
            ?.takeIf { it.hasLiteral() }
            ?.literal
            ?.takeIf { !it.isNull && it.valueCase == Literal.ValueCase.STRING_VALUE }
            ?.stringValue

    /** A type, a value and perhaps the style. The style is a number that is written out. */
    private fun FunctionCall.hasPlainStyle(): Boolean =
        when (operandsCount) {
            2 -> true
            3 ->
                getOperands(2).literal.let {
                    !it.isNull && it.valueCase == Literal.ValueCase.INT_VALUE && it.intValue >= 0
                }
            else -> false
        }

    /** The name of the hint and its options as one text. */
    private fun written(hint: TableHint): String =
        if (hint.optionsCount == 0) hint.name else "${hint.name}(${hint.optionsList.joinToString(", ")})"

    /** The length comes first: it keeps the pattern from running out of room. */
    private fun Regex.fits(
        text: String?,
        longest: Int,
    ): Boolean = text != null && text.length <= longest && matches(text)

    private const val A_COLLATION = "The name of a collation can have letters, digits and _ only."
    private const val A_TYPE =
        "The type in CONVERT and TRY_CONVERT has to be one of SQL Server's own, with at most two numbers or MAX in " +
            "brackets, and the style a written number."
    private const val A_HINT = "A table hint has to be one of SQL Server's own, with names or numbers as options."

    private const val LONGEST_NAME = 128
    private const val LONGEST_HINT = 1024

    /** The letters A to Z in either case, and those only: Kotlin's own option takes some other letters for them. */
    private fun anyCase(pattern: String): Regex = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).toRegex()

    private val COLLATION = Regex("[A-Za-z0-9_]+")

    /** The types of SQL Server that are one word each. */
    private val TYPE_WORDS =
        listOf(
            "BIGINT",
            "BINARY",
            "BIT",
            "CHAR",
            "CHARACTER",
            "DATE",
            "DATETIME",
            "DATETIME2",
            "DATETIMEOFFSET",
            "DEC",
            "DECIMAL",
            "FLOAT",
            "GEOGRAPHY",
            "GEOMETRY",
            "HIERARCHYID",
            "IMAGE",
            "INT",
            "INTEGER",
            "JSON",
            "MONEY",
            "NCHAR",
            "NTEXT",
            "NUMERIC",
            "NVARCHAR",
            "REAL",
            "ROWVERSION",
            "SMALLDATETIME",
            "SMALLINT",
            "SMALLMONEY",
            "SQL_VARIANT",
            "SYSNAME",
            "TEXT",
            "TIME",
            "TIMESTAMP",
            "TINYINT",
            "UNIQUEIDENTIFIER",
            "VARBINARY",
            "VARCHAR",
            "VECTOR",
            "XML",
        ).joinToString("|", "(", ")")

    private val TYPE = anyCase("$TYPE_WORDS( ?\\( ?([0-9]{1,5}( ?, ?[0-9]{1,5})?|MAX) ?\\))?")

    /** The hints that are one word each. */
    private val HINT_WORDS =
        listOf(
            "FORCE_ANN_ONLY",
            "FORCESCAN",
            "FORCESEEK",
            "HOLDLOCK",
            "IGNORE_CONSTRAINTS",
            "IGNORE_TRIGGERS",
            "KEEPDEFAULTS",
            "KEEPIDENTITY",
            "NOEXPAND",
            "NOLOCK",
            "NOWAIT",
            "PAGLOCK",
            "READCOMMITTED",
            "READCOMMITTEDLOCK",
            "READPAST",
            "READUNCOMMITTED",
            "REPEATABLEREAD",
            "ROWLOCK",
            "SERIALIZABLE",
            "SNAPSHOT",
            "TABLOCK",
            "TABLOCKX",
            "UPDLOCK",
            "XLOCK",
        ).joinToString("|", "(", ")")

    /** An index or a column: a number, a plain name, or any name in brackets with `]` doubled. */
    private const val INDEX = "([A-Z0-9_]+|\\[([^\\]\\p{Cntrl}]|\\]\\])+\\])"
    private const val INDEXES = "\\(\\s*$INDEX(\\s*,\\s*$INDEX)*\\s*\\)"

    private val HINT =
        anyCase(
            listOf(
                "$HINT_WORDS(\\s+$HINT_WORDS)*",
                "INDEX\\s*(=\\s*)?$INDEXES",
                "INDEX\\s*=\\s*$INDEX",
                "FORCESEEK\\s*\\(\\s*$INDEX\\s*$INDEXES\\s*\\)",
                "SPATIAL_WINDOW_MAX_CELLS\\s*=\\s*[0-9]{1,5}",
            ).joinToString("|"),
        )
}
