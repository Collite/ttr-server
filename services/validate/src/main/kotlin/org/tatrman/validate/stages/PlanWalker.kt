// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.stages

import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.schemaCodeToToken

/**
 * PlanNode tree utilities used by the validator stages.
 *
 * Two kinds of operations live here:
 *   - structural inspection (the tables a plan reads or writes, the columns it touches)
 *   - structural rewriting (put a security Filter or the masks of columns right above a scan).
 *
 * Both are pure: they return a new `PlanNode` and never mutate inputs. Calcite
 * RelNodes are immutable too; this matches that contract.
 *
 * Wrapping policy (used by the SecurityApplier):
 *   - When multiple `TablePredicate`s target the same table the caller AND-s
 *     them into a single Expression first (AndPredicates.merge), then this
 *     walker wraps each TableScan that matches the predicate's table with a
 *     single FilterNode whose condition is the merged expression.
 *   - The FilterNode is inserted directly above the TableScan, before any
 *     Project/Sort/etc., so the security predicate runs on raw rows. Operators
 *     that already wrap the TableScan are preserved above the new Filter.
 */
internal object PlanWalker {
    /**
     * Every table / entity the plan reads (LR C-5·3): the scans in the plan tree — UNION branches
     * included — AND the scans inside expression subqueries (`EXISTS` / `IN` / scalar, in a
     * projection, a filter or a join condition, also under a CAST, a function or a window's OVER).
     *
     * It reads exactly the ground [wrapScans] rewrites — both go through [walk] — so the policy
     * engine can never find a table the wrap does not reach. That disagreement is what this pair
     * replaced: the engine read the tree only (a table in a subquery got no predicate) while the wrap
     * went through the translator's child walker, which has no UNION case (a UNION branch got a
     * predicate nobody placed, and the receipt still said the rule was applied).
     */
    fun scannedTables(plan: PlanNode): Set<QualifiedName> = nodes(plan).mapNotNullTo(LinkedHashSet(), ::scannedTable)

    /**
     * The tables a write plan writes: each `StoreNode`'s `target`. A target is not a scan — no filter
     * can be placed on it — so a row policy that covers one cannot narrow the write (LR C-5·2).
     */
    fun writeTargets(plan: PlanNode): Set<QualifiedName> =
        nodes(plan)
            .flatMap { node ->
                when (node.nodeCase) {
                    PlanNode.NodeCase.STORE -> listOf(node.store.target)
                    PlanNode.NodeCase.ROW_WRITES -> node.rowWrites.rowsList.map { it.target }
                    // It names no table: what the procedure changes is not in the plan. Its own rule alone decides.
                    PlanNode.NodeCase.PROCEDURE_CALL -> emptyList()
                    else -> emptyList()
                }
            }.toCollection(LinkedHashSet())

    /**
     * Every node of [plan], pre-order — the nodes of expression subqueries included. What the
     * detectors and [scannedTables] read: the same ground [wrapScans] rewrites.
     */
    fun nodes(plan: PlanNode): List<PlanNode> =
        buildList {
            walk(plan, onNode = { add(it) }) { it }
        }

    /** Whether [plan] calls a stored procedure, at its root or anywhere under it. */
    fun callsProcedure(plan: PlanNode): Boolean = nodes(plan).any { it.hasProcedureCall() }

    /**
     * [nodes] with every stamped boundary (LQ) as a leaf: the boundary itself, not the logical query's body under
     * it — the plan as it reads with the bodies unexpanded, where the stacked entity was a scan. What column rules
     * read: they keep the ground they had before the expansion.
     */
    fun nodesOutsideBoundaries(plan: PlanNode): List<PlanNode> =
        buildList {
            walk(plan, onNode = { add(it) }, intoBoundaries = false) { it }
        }

    /**
     * [plan] without the stamps that translate did not set. It ends each of its own where it leads the entities to
     * their tables, and it never puts in a body that reads a table: so one in a plan that scans a table came with the
     * caller's plan, and it is no boundary.
     */
    fun withoutForeignStamps(plan: PlanNode): PlanNode {
        if (nodes(plan).none { it.scansTable() }) return plan
        return walk(
            plan,
            onBoundary = { it.toBuilder().apply { projectBuilder.clearExpandedFrom() }.build() },
        ) { it }
    }

    /**
     * Translate reads either kind of scan as one of a table where the name is a table's. A name without a schema code
     * can be one: it is placed later.
     */
    private fun PlanNode.scansTable(): Boolean =
        hasTableScan() ||
            (hasScan() && scan.getObject().schemaCode in setOf(SchemaCode.DB, SchemaCode.SCHEMA_CODE_UNSPECIFIED))

    private fun PlanNode.scannedColumns(): List<ColumnRef> =
        if (hasTableScan()) tableScan.outputColumnsList else scan.outputColumnsList

    /**
     * The table or entity [node] reads, or null when it reads none itself: a scan, or — LQ (contract L-13) — the
     * boundary Project of an entity stacked on a logical query, stamped `expanded_from` when the translator expanded
     * the query's body in place of the entity's scan. The boundary reads the stacked entity; the scans inside the
     * body are nodes of their own.
     */
    fun scannedTable(node: PlanNode): QualifiedName? =
        when (node.nodeCase) {
            PlanNode.NodeCase.TABLE_SCAN -> node.tableScan.table
            PlanNode.NodeCase.SCAN -> node.scan.getObject()
            PlanNode.NodeCase.PROJECT -> if (node.project.hasExpandedFrom()) node.project.expandedFrom else null
            // It reads no table the plan could name: its own rule alone decides (PolicyEngine).
            PlanNode.NodeCase.PROCEDURE_CALL -> null
            else -> null
        }

    /**
     * Rewrites every scan (DB `TableScanNode` or ER `ScanNode`) for which [predicateFor] returns a
     * predicate into `Filter(condition = predicate, input = Scan(...))`, wherever [scannedTables]
     * would find it — one pass for every restricted table.
     *
     * The FilterNode goes directly above the scan, so the security predicate runs on raw rows and
     * every operator above the scan is preserved. The predicate is written in the leaf's own name
     * space (attribute names for ER scans, column names for DB tables).
     *
     * LQ (L-13) — a stacked entity's stamped boundary Project is wrapped the same way, directly above the
     * boundary: it outputs the entity's attribute names, the predicate's name space. The body under it is walked
     * first, so a scan inside the body is wrapped by its own key and the boundary by the stacked entity's — each
     * node once.
     */
    fun wrapScans(
        plan: PlanNode,
        predicateFor: (QualifiedName) -> Expression?,
    ): PlanNode =
        walk(
            plan,
            onBoundary = { boundary ->
                scannedTable(boundary)?.let(predicateFor)?.let { filterOver(boundary, it) }
                    ?: boundary
            },
        ) { leaf -> scannedTable(leaf)?.let(predicateFor)?.let { wrapInFilter(leaf, it) } ?: leaf }

    /** [wrapScans] with one [predicate] for every scan whose qname satisfies [isMatch]. */
    fun wrapScans(
        plan: PlanNode,
        predicate: Expression,
        isMatch: (QualifiedName) -> Boolean,
    ): PlanNode = wrapScans(plan) { table -> predicate.takeIf { isMatch(table) } }

    /**
     * [plan] with a projection right above every scan of a table or entity that has a mask in [masksOf]: each column
     * that the scan names goes on under its own name, a masked one as the mask's value. So whatever stands above, a
     * join, a sort, a group or nothing at all, never had the column. The row filters that [wrapScans] places afterwards
     * come under the projection, onto the raw rows.
     *
     * LQ — a stacked entity's stamped boundary stands for its scan here ([nodesOutsideBoundaries]): it is masked by
     * the attributes that it exposes, and the scans under it are left alone.
     */
    fun maskScans(
        plan: PlanNode,
        masksOf: (QualifiedName) -> List<Mask>,
    ): PlanNode {
        fun masked(node: PlanNode): PlanNode =
            scannedTable(node)?.let(masksOf)?.takeIf { it.isNotEmpty() }?.let { projectMasks(node, it) } ?: node
        return walk(plan, onBoundary = ::masked, intoBoundaries = false, onLeaf = ::masked)
    }

    /** [column] of a scan is given out as [value]. */
    class Mask(
        val column: String,
        val value: Expression,
    )

    /**
     * A scan that renames its columns leaves the renaming to the projection and names them as the table does: a row
     * filter names them so too, and needs no renaming of its own then ([wrapInFilter]).
     */
    private fun projectMasks(
        node: PlanNode,
        masks: List<Mask>,
    ): PlanNode {
        fun column(
            name: String,
            type: String,
            alias: String,
        ): NamedExpression {
            val mask = masks.firstOrNull { it.column.equals(name, ignoreCase = true) }
            return NamedExpression
                .newBuilder()
                .setExpression(mask?.value?.nullOf(type) ?: columnOf(name, type))
                .setAlias(alias)
                .build()
        }

        val project = ProjectNode.newBuilder()
        if (node.hasProject()) {
            for (exposed in node.project.expressionsList) {
                val type = exposed.expression.resultType.ifEmpty { exposed.expression.columnRef.type }
                project.addExpressions(column(exposed.alias, type, exposed.alias))
            }
            return PlanNode.newBuilder().setProject(project.setInput(node)).build()
        }
        node.scannedColumns().forEach {
            project.addExpressions(column(it.name, it.type, it.alias.ifEmpty { it.name }))
        }
        val bare = node.toBuilder()
        val own =
            if (node.hasTableScan()) {
                bare.tableScanBuilder.outputColumnsBuilderList
            } else {
                bare.scanBuilder.outputColumnsBuilderList
            }
        own.forEach { it.clearAlias() }
        return PlanNode.newBuilder().setProject(project.setInput(bare)).build()
    }

    /**
     * A NULL takes the [type] of the column that it stands for, so that a question can go on computing with it. Over a
     * stored query the plan has no type for a column, and the NULL has none then.
     */
    private fun Expression.nullOf(type: String): Expression =
        if (!hasLiteral() || !literal.isNull) {
            this
        } else {
            toBuilder().setLiteral(literal.toBuilder().setType(type)).setResultType(type).build()
        }

    /**
     * The one walk. [onNode] sees every node, pre-order; [onLeaf] sees every leaf — a scan, a
     * workspace ref, VALUES — and its result replaces the leaf; [onBoundary] sees a stamped boundary
     * Project (LQ) after its own parts were walked, or as it is without [intoBoundaries], and its result replaces it. A
     * node none of whose parts changed is returned as it is, so a read-only walk builds nothing.
     */
    private fun walk(
        plan: PlanNode,
        onNode: (PlanNode) -> Unit = {},
        onBoundary: (PlanNode) -> PlanNode = { it },
        intoBoundaries: Boolean = true,
        onLeaf: (PlanNode) -> PlanNode,
    ): PlanNode {
        onNode(plan)
        if (!intoBoundaries && plan.nodeCase == PlanNode.NodeCase.PROJECT && plan.project.hasExpandedFrom()) {
            return onBoundary(plan)
        }

        fun node(n: PlanNode): PlanNode = walk(n, onNode, onBoundary, intoBoundaries, onLeaf)

        fun expr(e: Expression): Expression = walkExpr(e, onNode, onBoundary, intoBoundaries, onLeaf)
        return when (plan.nodeCase) {
            PlanNode.NodeCase.TABLE_SCAN,
            PlanNode.NodeCase.SCAN,
            PlanNode.NodeCase.WORKSPACE_REF,
            PlanNode.NodeCase.VALUES,
            PlanNode.NodeCase.ROW_WRITES,
            PlanNode.NodeCase.PROCEDURE_CALL,
            -> onLeaf(plan)
            PlanNode.NodeCase.NODE_NOT_SET -> plan
            PlanNode.NodeCase.PROJECT -> {
                val p = plan.project
                val input = if (p.hasInput()) node(p.input) else p.input
                val exprs = p.expressionsList.map { ne -> ne.mapExpression(::expr) }
                val walked =
                    if (input === p.input && exprs.sameAs(p.expressionsList)) {
                        plan
                    } else {
                        val b = p.toBuilder().clearExpressions().addAllExpressions(exprs)
                        if (p.hasInput()) b.input = input
                        plan.toBuilder().setProject(b).build()
                    }
                if (p.hasExpandedFrom()) onBoundary(walked) else walked
            }
            PlanNode.NodeCase.FILTER -> {
                val f = plan.filter
                val input = if (f.hasInput()) node(f.input) else f.input
                val condition = if (f.hasCondition()) expr(f.condition) else f.condition
                if (input === f.input && condition === f.condition) {
                    plan
                } else {
                    val b = f.toBuilder()
                    if (f.hasInput()) b.input = input
                    if (f.hasCondition()) b.condition = condition
                    plan.toBuilder().setFilter(b).build()
                }
            }
            PlanNode.NodeCase.JOIN -> {
                val j = plan.join
                val left = if (j.hasLeft()) node(j.left) else j.left
                val right = if (j.hasRight()) node(j.right) else j.right
                val condition = if (j.hasCondition()) expr(j.condition) else j.condition
                if (left === j.left && right === j.right && condition === j.condition) {
                    plan
                } else {
                    val b = j.toBuilder()
                    if (j.hasLeft()) b.left = left
                    if (j.hasRight()) b.right = right
                    if (j.hasCondition()) b.condition = condition
                    plan.toBuilder().setJoin(b).build()
                }
            }
            PlanNode.NodeCase.UNION -> {
                val inputs = plan.union.inputsList.map(::node)
                if (inputs.sameAs(plan.union.inputsList)) {
                    plan
                } else {
                    plan
                        .toBuilder()
                        .setUnion(
                            plan.union
                                .toBuilder()
                                .clearInputs()
                                .addAllInputs(inputs),
                        ).build()
                }
            }
            PlanNode.NodeCase.AGGREGATE ->
                withInput(plan, plan.aggregate.hasInput(), plan.aggregate.input, ::node) {
                    plan.toBuilder().setAggregate(plan.aggregate.toBuilder().setInput(it)).build()
                }
            PlanNode.NodeCase.SORT ->
                withInput(plan, plan.sort.hasInput(), plan.sort.input, ::node) {
                    plan.toBuilder().setSort(plan.sort.toBuilder().setInput(it)).build()
                }
            PlanNode.NodeCase.LIMIT_OFFSET ->
                withInput(plan, plan.limitOffset.hasInput(), plan.limitOffset.input, ::node) {
                    plan.toBuilder().setLimitOffset(plan.limitOffset.toBuilder().setInput(it)).build()
                }
            PlanNode.NodeCase.SUBQUERY ->
                withInput(plan, plan.subquery.hasSubquery(), plan.subquery.subquery, ::node) {
                    plan.toBuilder().setSubquery(plan.subquery.toBuilder().setSubquery(it)).build()
                }
            // Store (write-plan root): the rows written are read by `input`, which is filtered like any
            // read plan. The write `target` is a qname field, not a scan — never wrapped; see
            // [writeTargets].
            PlanNode.NodeCase.STORE ->
                withInput(plan, plan.store.hasInput(), plan.store.input, ::node) {
                    plan.toBuilder().setStore(plan.store.toBuilder().setInput(it)).build()
                }
        }
    }

    /** A single-input node: [plan] itself when its input did not change, else [rebuild] with the new one. */
    private inline fun withInput(
        plan: PlanNode,
        hasInput: Boolean,
        input: PlanNode,
        node: (PlanNode) -> PlanNode,
        rebuild: (PlanNode) -> PlanNode,
    ): PlanNode {
        if (!hasInput) return plan
        val walked = node(input)
        return if (walked === input) plan else rebuild(walked)
    }

    /** Every expression kind that can hold a nested expression — a subquery can sit under any of them. */
    private fun walkExpr(
        e: Expression,
        onNode: (PlanNode) -> Unit,
        onBoundary: (PlanNode) -> PlanNode,
        intoBoundaries: Boolean,
        onLeaf: (PlanNode) -> PlanNode,
    ): Expression {
        fun expr(x: Expression): Expression = walkExpr(x, onNode, onBoundary, intoBoundaries, onLeaf)
        return when (e.exprCase) {
            Expression.ExprCase.SUBQUERY -> {
                val sq = e.subquery
                val inner =
                    if (sq.hasSubquery()) walk(sq.subquery, onNode, onBoundary, intoBoundaries, onLeaf) else sq.subquery
                val operands = sq.operandsList.map(::expr)
                if (inner === sq.subquery && operands.sameAs(sq.operandsList)) {
                    e
                } else {
                    val b = sq.toBuilder().clearOperands().addAllOperands(operands)
                    if (sq.hasSubquery()) b.subquery = inner
                    e.toBuilder().setSubquery(b).build()
                }
            }
            Expression.ExprCase.FUNCTION -> {
                val operands = e.function.operandsList.map(::expr)
                if (operands.sameAs(e.function.operandsList)) {
                    e
                } else {
                    e
                        .toBuilder()
                        .setFunction(
                            e.function
                                .toBuilder()
                                .clearOperands()
                                .addAllOperands(operands),
                        ).build()
                }
            }
            Expression.ExprCase.CAST ->
                if (!e.cast.hasValue()) {
                    e
                } else {
                    val value = expr(e.cast.value)
                    if (value === e.cast.value) e else e.toBuilder().setCast(e.cast.toBuilder().setValue(value)).build()
                }
            Expression.ExprCase.OVER -> {
                val o = e.over
                val operands = o.operandsList.map(::expr)
                val partitions = o.partitionKeysList.map(::expr)
                val orders =
                    o.orderKeysList.map { k ->
                        if (!k.hasExpr()) {
                            k
                        } else {
                            val walked = expr(k.expr)
                            if (walked === k.expr) k else k.toBuilder().setExpr(walked).build()
                        }
                    }
                if (operands.sameAs(o.operandsList) &&
                    partitions.sameAs(o.partitionKeysList) &&
                    orders.sameAs(o.orderKeysList)
                ) {
                    e
                } else {
                    e
                        .toBuilder()
                        .setOver(
                            o
                                .toBuilder()
                                .clearOperands()
                                .addAllOperands(operands)
                                .clearPartitionKeys()
                                .addAllPartitionKeys(partitions)
                                .clearOrderKeys()
                                .addAllOrderKeys(orders),
                        ).build()
                }
            }
            Expression.ExprCase.COLUMN_REF,
            Expression.ExprCase.LITERAL,
            Expression.ExprCase.PARAMETER,
            Expression.ExprCase.EXPR_NOT_SET,
            -> e
        }
    }

    private fun NamedExpression.mapExpression(f: (Expression) -> Expression): NamedExpression {
        if (!hasExpression()) return this
        val walked = f(expression)
        return if (walked === expression) this else toBuilder().setExpression(walked).build()
    }

    /** Element-wise identity: the walk changed nothing in this list. */
    private fun <T> List<T>.sameAs(other: List<T>): Boolean =
        size == other.size && indices.all { this[it] === other[it] }

    /**
     * [plan] (a scan) under [predicate]. A policy names its table's PHYSICAL columns, and the filter
     * goes where those columns are visible.
     *
     * A scan that renames its columns is the exception: an ENTITY query's scan carries the ER attribute
     * names as `output_columns` aliases (MAP_TO_PHYSICAL), and the translator projects them at the scan's
     * boundary, so above the scan `cs_warehouse_sk` no longer exists — only `warehouse` does. A filter
     * placed there could not be unparsed (`field [cs_warehouse_sk] not found`), and every query a
     * row-scoped caller asked through the entity layer failed (LR P3b S5, found live). For such a scan
     * the filter goes UNDER the renaming: the bare scan, the filter on its physical columns, and a
     * projection that restores exactly the aliased columns, in their order — what the plan above read
     * before, unchanged. Hints stay on the scan, where the translator expects them.
     */
    private fun wrapInFilter(
        plan: PlanNode,
        predicate: Expression,
    ): PlanNode {
        val columns = plan.scannedColumns()
        if (columns.none { it.alias.isNotEmpty() && it.alias != it.name }) return filterOver(plan, predicate)
        val bare =
            plan
                .toBuilder()
                .apply {
                    if (plan.hasTableScan()) {
                        tableScanBuilder.clearOutputColumns()
                    } else {
                        scanBuilder.clearOutputColumns()
                    }
                }.build()
        val renaming =
            ProjectNode
                .newBuilder()
                .setInput(filterOver(bare, predicate))
                .addAllExpressions(
                    columns.map { column ->
                        NamedExpression
                            .newBuilder()
                            .setExpression(columnOf(column.name, column.type))
                            .setAlias(column.alias.ifEmpty { column.name })
                            .build()
                    },
                )
        return PlanNode.newBuilder().setProject(renaming).build()
    }

    private fun columnOf(
        name: String,
        type: String,
    ): Expression =
        Expression
            .newBuilder()
            .setColumnRef(ColumnRef.newBuilder().setName(name).setType(type))
            .build()

    private fun filterOver(
        plan: PlanNode,
        predicate: Expression,
    ): PlanNode =
        PlanNode
            .newBuilder()
            .setFilter(FilterNode.newBuilder().setInput(plan).setCondition(predicate))
            .build()
}

/** `schema.namespace.name` ("db.dbo.inventory", "er.entity.Order") — how validate names a table in every message. */
internal fun QualifiedName.dotted(): String = "${schemaCodeToToken(schemaCode)}.$namespace.$name"

/**
 * Phase 2.4 — whether a plan reads a session-scoped workspace anywhere (subqueries included). A
 * workspace was filtered when it was produced, so the SecurityApplier never wraps one; the tables
 * the plan reads beside it are filtered as usual. The Validator says so with a
 * `security_skipped_for_workspace` warning.
 */
internal object WorkspaceRefDetector {
    fun hasWorkspaceRef(plan: PlanNode): Boolean =
        PlanWalker.nodes(plan).any { it.nodeCase == PlanNode.NodeCase.WORKSPACE_REF }
}

/**
 * §60 — detects mixed-layer trees (both `ScanNode` with ER schemaCode and `TableScanNode`
 * with DB schemaCode in the same plan — UNION branches, a write's input and expression
 * subqueries included). The Validator rejects such trees with `validator_mixed_layer_tree`
 * before any other processing.
 */
internal object MixedLayerDetector {
    fun hasMixedLayers(plan: PlanNode): Boolean {
        val nodes = PlanWalker.nodes(plan)
        return nodes.any { it.nodeCase == PlanNode.NodeCase.SCAN } &&
            nodes.any { it.nodeCase == PlanNode.NodeCase.TABLE_SCAN }
    }

    /**
     * §62 — collects all model object qnames (ER entities, DB tables) referenced by leaf scans
     * in the plan — and by the stamped boundary of an entity stacked on a logical query (LQ), so the
     * stacked entity is listed beside the entities its body reads. A procedure call is listed as its connection and
     * name, without its arguments. Used to populate
     * `PipelineContext.used_objects` for audit and lineage tracking.
     */
    fun collectUsedObjects(plan: PlanNode): List<org.tatrman.plan.v1.ObjectRef> =
        PlanWalker.nodes(plan).mapNotNull { node ->
            if (node.hasProcedureCall()) {
                return@mapNotNull org.tatrman.plan.v1.ObjectRef
                    .newBuilder()
                    .setSchemaCode(org.tatrman.plan.v1.SchemaCode.DB)
                    .setKind("procedure")
                    .setQualifiedName("${node.procedureCall.connection}/${node.procedureCall.procedure}")
                    .build()
            }
            val table = PlanWalker.scannedTable(node) ?: return@mapNotNull null
            org.tatrman.plan.v1.ObjectRef
                .newBuilder()
                .setSchemaCode(table.schemaCode)
                .setKind(if (node.nodeCase == PlanNode.NodeCase.TABLE_SCAN) "table" else "entity")
                .setQualifiedName(table.dotted())
                .build()
        }
}

/**
 * DF-V01 — the (table, column) surface a plan touches, by which the enforcer decides whether a `DENY` rule fires.
 * Conservative: a denied `(T, c)` fires if T is in `tableQnames(plan)` and `c` is in `columnNames(plan)`. Without
 * RESOLVE-stage column qualification (Phase 08) we can't always disambiguate which TableScan a bare `ColumnRef`
 * belongs to; this errs toward denying (safer posture for v1).
 */
internal object ColumnUsage {
    /**
     * The tables and entities a plan reads (DB and ER scans, UNION branches, subqueries) and the tables it writes.
     * A DENY rule fires on either surface: conservative (deny-leaning) posture.
     *
     * LQ — a stacked entity's stamped boundary counts as a read of the stacked entity, and the logical query's body
     * under it is not read here ([PlanWalker.nodesOutsideBoundaries]): column rules keep the ground they had with
     * the body unexpanded, where the stacked entity was a scan. (Row policies do reach into the body — L-13.) A rule
     * on an entity the body reads therefore does not reach through the stacked entity, as before the expansion.
     */
    fun tableQnames(plan: PlanNode): Set<QualifiedName> =
        PlanWalker.nodesOutsideBoundaries(plan).mapNotNullTo(LinkedHashSet(), PlanWalker::scannedTable) +
            PlanWalker.writeTargets(plan)

    /** The tables and entities that a scan reads without naming a column: it gives them all, and does not say which. */
    fun scannedWithoutColumns(plan: PlanNode): Set<QualifiedName> =
        PlanWalker
            .nodesOutsideBoundaries(plan)
            .filter {
                (it.hasTableScan() && it.tableScan.outputColumnsCount == 0) ||
                    (it.hasScan() && it.scan.outputColumnsCount == 0)
            }.mapNotNullTo(LinkedHashSet(), PlanWalker::scannedTable)

    /** Every column name the plan's nodes touch, on the same ground as [tableQnames]. */
    fun columnNames(plan: PlanNode): Set<String> =
        buildSet {
            PlanWalker.nodesOutsideBoundaries(plan).forEach { node -> collectColumns(node, this) }
        }

    /** Columns in an expression; a subquery's separate plan is outside this expression. */
    fun columnNames(expression: Expression): Set<String> = buildSet { collectColumnsInExpr(expression, this) }

    /** The columns ONE node names; its inputs and its subqueries' plans are nodes of their own. */
    private fun collectColumns(
        plan: PlanNode,
        acc: MutableSet<String>,
    ) {
        when (plan.nodeCase) {
            PlanNode.NodeCase.TABLE_SCAN -> plan.tableScan.outputColumnsList.forEach { acc.add(it.name) }
            PlanNode.NodeCase.SCAN -> plan.scan.outputColumnsList.forEach { acc.add(it.name) }
            PlanNode.NodeCase.PROJECT ->
                if (plan.project.hasExpandedFrom()) {
                    // LQ — a stacked entity's boundary stands where its scan stood: the attributes it exposes are
                    // the columns the scan's `output_columns` named (its expressions name the body's columns).
                    plan.project.expressionsList.forEach { acc.add(it.alias) }
                } else {
                    plan.project.expressionsList.forEach { collectColumnsInExpr(it.expression, acc) }
                }
            PlanNode.NodeCase.FILTER -> collectColumnsInExpr(plan.filter.condition, acc)
            PlanNode.NodeCase.JOIN -> collectColumnsInExpr(plan.join.condition, acc)
            PlanNode.NodeCase.AGGREGATE -> {
                plan.aggregate.groupKeysList.forEach { acc.add(it.name) }
                plan.aggregate.aggregatesList.forEach { call ->
                    call.argsList.forEach { acc.add(it.name) }
                    call.withinGroupList.forEach { acc.add(it.column.name) }
                }
            }
            PlanNode.NodeCase.SORT -> plan.sort.sortKeysList.forEach { acc.add(it.column.name) }
            // Store (write-plan root): its `input` read subtree already carries the grain-key + measure
            // columns as a projection, and that subtree is walked as nodes of its own.
            PlanNode.NodeCase.STORE,
            PlanNode.NodeCase.ROW_WRITES,
            // Its parameters are no columns: no column rule reaches a procedure.
            PlanNode.NodeCase.PROCEDURE_CALL,
            PlanNode.NodeCase.UNION,
            PlanNode.NodeCase.LIMIT_OFFSET,
            PlanNode.NodeCase.SUBQUERY,
            PlanNode.NodeCase.WORKSPACE_REF,
            PlanNode.NodeCase.VALUES,
            PlanNode.NodeCase.NODE_NOT_SET,
            -> Unit
        }
    }

    /** Column refs in [e]; a subquery's own plan is walked as nodes, its LHS operands here. */
    private fun collectColumnsInExpr(
        e: Expression,
        acc: MutableSet<String>,
    ) {
        when (e.exprCase) {
            Expression.ExprCase.COLUMN_REF -> acc.add(e.columnRef.name)
            Expression.ExprCase.FUNCTION -> e.function.operandsList.forEach { collectColumnsInExpr(it, acc) }
            Expression.ExprCase.OVER -> {
                e.over.operandsList.forEach { collectColumnsInExpr(it, acc) }
                e.over.partitionKeysList.forEach { collectColumnsInExpr(it, acc) }
                e.over.orderKeysList.forEach { collectColumnsInExpr(it.expr, acc) }
            }
            Expression.ExprCase.CAST -> collectColumnsInExpr(e.cast.value, acc)
            Expression.ExprCase.SUBQUERY -> e.subquery.operandsList.forEach { collectColumnsInExpr(it, acc) }
            Expression.ExprCase.LITERAL,
            Expression.ExprCase.PARAMETER,
            Expression.ExprCase.EXPR_NOT_SET,
            -> Unit
        }
    }
}

/**
 * AND-merges a list of structured predicates into a single Expression. The
 * SecurityApplier calls this when multiple policies target the same physical
 * table; the resulting expression becomes the FilterNode condition.
 */
internal object AndPredicates {
    fun merge(predicates: List<Expression>): Expression =
        when (predicates.size) {
            0 -> error("merge() requires at least one predicate")
            1 -> predicates.single()
            else ->
                Expression
                    .newBuilder()
                    .setFunction(
                        FunctionCall
                            .newBuilder()
                            .setOperation("and")
                            .also { fc -> predicates.forEach(fc::addOperands) },
                    ).setResultType("bool")
                    .build()
        }
}
