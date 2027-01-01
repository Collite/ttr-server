// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.validate.columns.SmallShop.KEEPER
import org.tatrman.validate.columns.SmallShop.MASK

/**
 * Rules that a caller is under, and `finance.salary` as this caller sees it: [shown] is the value in place of each
 * masked column, [rows] the condition of the rows that are left, on the values as they are stored.
 */
class Rules(
    val name: String,
    val policies: List<String>,
    val shown: Map<String, String>,
    val rows: String = "true",
) {
    override fun toString() = name

    companion object {
        private val names = mapOf(SchemaCode.DB to "db", SchemaCode.ER to "er")

        /** One entry of `validate.policies`; [columns] are its column rules and [narrowed] its predicate. */
        fun rule(
            on: QualifiedName,
            vararg columns: String,
            narrowed: String = everyRow(on),
        ): String =
            """
            { id = "r-${on.name}-${columns.size}-${narrowed.hashCode()}", exempt-roles = ["$KEEPER"]
              match { type = "exact", qname = "${names.getValue(on.schemaCode)}.${on.namespace}.${on.name}" }
              predicate { $narrowed }
              ${if (columns.isEmpty()) "" else "column-rules = [ ${columns.joinToString()} ]"} }
            """

        fun deny(column: String) = """{ column = "$column", action = "deny" }"""

        /** [value] as HOCON says it; none is a mask without a value. */
        fun mask(
            column: String,
            value: String? = MASK,
            type: String = "int",
        ): String {
            val given =
                value?.let { """, mask-value { kind = "literal", value = $it, literal-type = "$type" }""" }.orEmpty()
            return """{ column = "$column", action = "mask"$given }"""
        }

        fun not(
            column: String,
            value: String,
            type: String,
        ) = """type = "not", child { type = "eq", column = "$column"
            value { kind = "literal", value = $value, literal-type = "$type" } }"""

        /** A predicate that leaves each row: nobody is called so. */
        private fun everyRow(on: QualifiedName) =
            not(if (on.schemaCode == SchemaCode.DB) "person" else "who", "\"nobody\"", "text")

        private val salary = SmallShop.salary.name
        private val staffPay = SmallShop.staffPay
        private val masked = mapOf("amount" to MASK)
        private const val NULL = "null"

        /** On the table: they hold for a question on it and for one on any entity over it. */
        val onTheTable =
            listOf(
                Rules("a value", listOf(rule(salary, mask("amount"))), masked),
                Rules("no value", listOf(rule(salary, mask("amount", null))), mapOf("amount" to NULL)),
                Rules(
                    "with a rule on rows",
                    listOf(rule(salary, mask("amount"), narrowed = not("person", "\"bob\"", "text"))),
                    masked,
                    "person <> 'bob'",
                ),
                Rules(
                    "with a rule on rows by the masked column itself",
                    listOf(rule(salary, mask("amount"), narrowed = not("amount", "70001", "int"))),
                    masked,
                    "amount <> 70001",
                ),
                Rules(
                    "one rule for the rows and one for the column",
                    listOf(rule(salary, narrowed = not("amount", "70004", "int")), rule(salary, mask("amount"))),
                    masked,
                    "amount <> 70004",
                ),
            )

        /** On the entity `staff_pay`: they hold for a question on it. */
        val onTheEntity =
            listOf(
                Rules("a value, on the entity", listOf(rule(staffPay, mask("wage"))), masked),
                Rules("no value, on the entity", listOf(rule(staffPay, mask("wage", null))), mapOf("amount" to NULL)),
                Rules(
                    "with a rule on rows by the masked attribute, on the entity",
                    listOf(rule(staffPay, mask("wage"), narrowed = not("wage", "70001", "int"))),
                    masked,
                    "amount <> 70001",
                ),
                Rules(
                    "on the entity and on the table: the entity's value is seen",
                    listOf(rule(staffPay, mask("wage", "-55")), rule(salary, mask("amount"))),
                    mapOf("amount" to "-55"),
                ),
            )

        /** On the entity `pay_view` itself, over the stored query. */
        val onTheStackedEntity =
            Rules("a value, on the stacked entity", listOf(rule(SmallShop.payView, mask("pay"))), masked)

        val noValueOnTheStackedEntity =
            Rules(
                "no value, on the stacked entity",
                listOf(rule(SmallShop.payView, mask("pay", null))),
                mapOf("amount" to NULL),
            )

        /** On the table, for the entities that leave rows out by the masked column: with the one none is left. */
        val onTheFiltered =
            listOf(MASK, "80000").map {
                Rules("$it, under a filter", listOf(rule(salary, mask("amount", it))), mapOf("amount" to it))
            }

        /** On the key. */
        val onTheKey =
            listOf(
                Rules("the key, on the table", listOf(rule(salary, mask("id", "-1"))), mapOf("id" to "-1")),
                Rules("no value for the key", listOf(rule(salary, mask("id", null))), mapOf("id" to NULL)),
            )

        val onTheEntitysKey =
            Rules("the key, on the entity", listOf(rule(staffPay, mask("id", "-1"))), mapOf("id" to "-1"))
    }
}
