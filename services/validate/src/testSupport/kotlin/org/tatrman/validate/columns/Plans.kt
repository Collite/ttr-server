// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName

/** What a test reads in a plan: each looks at every field of every message, so no kind of node is left out. */
object Plans {
    /** A scan of a table, with the projection right above it: filters may stand between the two. */
    class Scan(
        val table: QualifiedName,
        val columns: List<ColumnRef>,
        val projection: List<NamedExpression>?,
        val filters: Int,
    ) {
        /** The name above the scan of the table's own [column], or null when the scan does not give it. */
        private fun given(column: String): String? =
            columns.firstOrNull { it.name == column }?.let { it.alias.ifEmpty { it.name } }

        /** What the projection has for [column]. */
        fun shown(column: String): Expression? =
            given(column)?.let { name -> projection?.singleOrNull { it.alias == name }?.expression }

        /** Whether [column] goes no further than this projection. */
        fun masks(column: String): Boolean {
            val name = given(column) ?: return false
            val above = projection ?: return false
            return shown(column)?.hasLiteral() == true &&
                above.map { it.alias } == columns.map { it.alias.ifEmpty { it.name } } &&
                above.none { reads(it.expression, name) }
        }
    }

    fun scans(plan: PlanNode): List<Scan> {
        val found = mutableListOf<Scan>()

        fun visit(
            message: Message,
            above: List<PlanNode>,
        ) {
            if (message is PlanNode && message.hasTableScan()) {
                val filters = above.takeLastWhile { it.hasFilter() }.size
                // The projection's own input, and not a subquery in one of its expressions.
                val projection =
                    above
                        .getOrNull(above.size - filters - 1)
                        ?.takeIf { it.hasProject() && it.project.input.underFilters() == message }
                val scan = message.tableScan
                found += Scan(scan.table, scan.outputColumnsList, projection?.project?.expressionsList, filters)
            }
            val here = if (message is PlanNode) above + message else above
            children(message).forEach { visit(it, here) }
        }
        visit(plan, emptyList())
        return found
    }

    fun nodes(plan: PlanNode): List<PlanNode> = messages(plan).filterIsInstance<PlanNode>()

    /** The marks that translate sets where it puts in the plan of a stored query. */
    fun marks(plan: PlanNode): List<QualifiedName> =
        nodes(plan).filter { it.hasProject() && it.project.hasExpandedFrom() }.map { it.project.expandedFrom }

    fun messages(message: Message): List<Message> = listOf(message) + children(message).flatMap(::messages)

    private fun reads(
        expression: Expression,
        column: String,
    ) = messages(expression).any { it is ColumnRef && it.name == column }

    private tailrec fun PlanNode.underFilters(): PlanNode = if (hasFilter()) filter.input.underFilters() else this

    private fun children(message: Message): List<Message> =
        message.allFields
            .filterKeys { it.javaType == FieldDescriptor.JavaType.MESSAGE }
            .values
            .flatMap { if (it is List<*>) it.filterIsInstance<Message>() else listOf(it as Message) }
}
