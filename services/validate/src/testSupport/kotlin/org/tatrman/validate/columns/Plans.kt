// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode

/** What a test reads in a plan: each looks at every field of every message, so no kind of node is left out. */
object Plans {
    /** A scan of a table, with the projection right above it: filters may stand between the two. */
    class Scan(
        val table: QualifiedName,
        val columns: List<ColumnRef>,
        val projection: List<NamedExpression>?,
        val filters: List<Expression>,
    ) {
        /**
         * What the projection has for the table's own [column]. It has one expression for each column of the scan, in
         * their order: a scan that renames its columns may leave that to the projection.
         */
        fun shown(column: String): Expression? =
            projection
                ?.takeIf { it.size == columns.size }
                ?.getOrNull(columns.indexOfFirst { it.name == column })
                ?.expression

        /**
         * Whether [column] goes no further than this projection, which has a value in its place. Translate may have
         * joined the projection with the question's own: then it has other expressions, and the filters under it may be
         * the question's too. None of these may read the column, but for the rule's own where it [narrows] by it: that
         * one stands right above the scan.
         */
        fun masks(
            column: String,
            narrows: Boolean = false,
        ): Boolean {
            val above = projection ?: return false
            val given = columns.firstOrNull { it.name == column }?.let { it.alias.ifEmpty { it.name } } ?: return false

            fun Expression.readsIt() = reads(this, column) || reads(this, given)
            val inItsPlace =
                if (above.size == columns.size) {
                    shown(column)?.hasLiteral() == true
                } else {
                    filters.dropLast(if (narrows) 1 else 0).none { it.readsIt() }
                }
            return inItsPlace && above.none { it.expression.readsIt() }
        }
    }

    fun scans(plan: PlanNode): List<Scan> {
        val found = mutableListOf<Scan>()

        fun visit(
            message: Message,
            above: List<PlanNode>,
        ) {
            if (message is PlanNode && message.scansTable()) {
                val filters = above.takeLastWhile { it.hasFilter() }.map { it.filter.condition }
                // The projection's own input, and not a subquery in one of its expressions.
                val projection =
                    above
                        .getOrNull(above.size - filters.size - 1)
                        ?.takeIf { it.hasProject() && it.project.input.underFilters() == message }
                val table = if (message.hasTableScan()) message.tableScan.table else message.scan.getObject()
                val columns =
                    if (message.hasTableScan()) message.tableScan.outputColumnsList else message.scan.outputColumnsList
                found += Scan(table, columns, projection?.project?.expressionsList, filters)
            }
            val here = if (message is PlanNode) above + message else above
            children(message).forEach { visit(it, here) }
        }
        visit(plan, emptyList())
        return found
    }

    private fun PlanNode.scansTable() = hasTableScan() || (hasScan() && scan.getObject().schemaCode == SchemaCode.DB)

    fun nodes(plan: PlanNode): List<PlanNode> = messages(plan).filterIsInstance<PlanNode>()

    /** The marks that translate sets where it puts in the plan of a stored query. */
    fun marks(plan: PlanNode): List<QualifiedName> =
        nodes(plan).filter { it.hasProject() && it.project.hasExpandedFrom() }.map { it.project.expandedFrom }

    fun messages(message: Message): List<Message> = listOf(message) + children(message).flatMap(::messages)

    private fun reads(
        expression: Expression,
        column: String,
    ) = messages(expression).any { it is ColumnRef && it.name == column }

    /** What the filters on top of this plan read. */
    tailrec fun PlanNode.underFilters(): PlanNode = if (hasFilter()) filter.input.underFilters() else this

    private fun children(message: Message): List<Message> =
        message.allFields
            .filterKeys { it.javaType == FieldDescriptor.JavaType.MESSAGE }
            .values
            .flatMap { if (it is List<*>) it.filterIsInstance<Message>() else listOf(it as Message) }
}
