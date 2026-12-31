// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import org.tatrman.plan.v1.AggregateCall
import org.tatrman.plan.v1.AggregateNode
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FrameBound
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.LimitOffsetNode
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.OverExpression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.ScanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.SortKey
import org.tatrman.plan.v1.SortNode
import org.tatrman.plan.v1.SubqueryExpression
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.UnionNode
import org.tatrman.plan.v1.WindowFrame
import org.tatrman.translate.v1.Language

/** What a caller asks: [source], on tables or on entities. */
class Question(
    val name: String,
    val lane: SchemaCode,
    val language: Language,
    val source: String,
) {
    /** Whether the order of the answer's rows is part of the answer. */
    val ordered: Boolean = language == Language.SQL && Regex("order by [^)]*$").containsMatchIn(source)

    override fun toString() = name
}

/**
 * The questions of the grid. Each reads `finance.salary.amount`, the attribute `wage`, in a place of its own, and
 * its answer hangs on the value of it.
 */
object Questions {
    private fun tables(sql: String) = Question(sql, SchemaCode.DB, Language.SQL, sql)

    private fun entities(sql: String) = Question(sql, SchemaCode.ER, Language.SQL, sql)

    private fun plan(
        name: String,
        plan: PlanNode,
        lane: SchemaCode = SchemaCode.DB,
    ) = Question("plan: $name", lane, Language.REL_NODE, SmallShop.bytes(plan))

    private val inSql =
        listOf(
            "select * from finance.salary",
            "select id, amount from finance.salary",
            "select amount as x from finance.salary",
            "select x from (select amount as x from finance.salary) t",
            "with c as (select amount as x, id from finance.salary) select max(x) as m from c",
            "select distinct amount from finance.salary",
            "select id, amount + 1 as more from finance.salary",
            "select id, 'is ' || cast(amount as varchar(20)) as said from finance.salary",
            "select id, case when amount > 70002 then 'high' else 'low' end as band from finance.salary",
            "select id, coalesce(amount, 0) as known from finance.salary",
            // Filter and sort.
            "select id from finance.salary where amount > 0",
            "select id, amount from finance.salary where person = 'ann'",
            "select id from finance.salary order by amount, id",
            "select id from finance.salary order by amount desc, id fetch first 1 rows only",
            // Group and aggregate.
            "select amount, count(*) as n from finance.salary group by amount",
            "select person, amount, count(*) as n from finance.salary group by person, amount",
            "select max(amount) as m, sum(amount) as s, count(distinct amount) as d from finance.salary",
            "select person, max(amount) as m from finance.salary group by person having max(amount) > 0",
            // Windows.
            "select id, sum(amount) over (partition by person) as s from finance.salary",
            "select id, row_number() over (order by amount, id) as n from finance.salary",
            "select id, count(*) over (partition by amount) as n from finance.salary",
            "select id, avg(amount) over (partition by person) as a from finance.salary",
            // Joins: a table with a column of the same name, the table twice, a side that may be missing.
            "select o.id, o.amount as own, s.amount from shop.orders o join finance.salary s on o.id = s.id",
            "select * from shop.orders o join finance.salary s on o.id = s.id",
            "select a.amount, b.amount as other from finance.salary a join finance.salary b on a.id = b.id",
            "select a.id, b.id as other from finance.salary a join finance.salary b on a.amount = b.amount",
            "select o.id, s.id as sid from shop.orders o join finance.salary s on o.amount = s.amount",
            "select o.id, s.amount from shop.orders o left join finance.salary s on o.id = s.id",
            "select o.id, s.id as sid, s.amount from shop.orders o full join finance.salary s on o.id = s.id",
            // Subqueries.
            "select o.id, (select max(s.amount) from finance.salary s where s.id = o.id) as m from shop.orders o",
            "select id from shop.orders where amount in (select amount from finance.salary)",
            "select o.id from shop.orders o " +
                "where exists (select 1 from finance.salary s where s.id = o.id and s.amount > 0)",
            // Unions.
            "select id, amount from shop.orders union all select id, amount from finance.salary",
            "select amount from finance.salary union select amount from shop.orders",
        ).map(::tables)

    private val salary = tableScan(SmallShop.salary.name)
    private val amount = named("x", column("amount"))
    private val mark = SmallShop.badgeEntity

    private val inPlans =
        listOf(
            plan("the scan alone", salary),
            plan("a filter over the scan", filter(salary, "id", 0)),
            plan("a sort over the scan", sorted(salary, "amount", "id")),
            plan("a limit over the scan", limited(sorted(salary, "amount", "id"), 1)),
            plan("a union of two scans", union(salary, tableScan(SmallShop.orders.name))),
            plan(
                "another name given at the scan",
                project(tableScan(SmallShop.salary.name, "id" to "id", "amount" to "y"), named("x", column("y"))),
            ),
            plan("the scan alone, with another name", tableScan(SmallShop.salary.name, "id" to "id", "amount" to "y")),
            plan("a column by its place", project(salary, named("x", column("\$2")))),
            plan(
                "a subquery in a window",
                project(tableScan(SmallShop.orders.name), named("x", windowOver(highest(salary, amount)))),
            ),
        )

    /** Plans with a mark that only translate may set. */
    val marked =
        listOf(
            plan("a mark over the table", project(salary, amount, mark = mark)),
            plan("a mark on each side of a union", union(marked(salary), marked(salary))),
            plan("a mark over a filter", project(filter(salary, "id", 0), amount, mark = mark)),
            plan(
                "a mark in a subquery in a window",
                project(tableScan(SmallShop.orders.name), named("x", windowOver(highest(salary, amount, mark)))),
            ),
        )

    val onTables = inSql + inPlans + marked

    private val pay = scan(SmallShop.staffPay)
    private val wage = named("x", column("wage"))

    val onEntities =
        listOf(
            "select * from staff_pay",
            "select who, wage from staff_pay",
            "select max(wage) as m, sum(wage) as s from staff_pay",
            "select id from staff_pay order by wage, id",
            "select wage, count(*) as n from staff_pay group by wage",
            "select id from staff_pay where wage > 0",
            "select id, sum(wage) over (partition by who) as s from staff_pay",
            "select id, wage from staff_pay union all select id, salary from badge",
            "select a.wage, b.wage as other from staff_pay a join staff_pay b on a.id = b.id",
            "select b.label, (select max(s.wage) from staff_pay s where s.id = b.salary) as m from badge b",
            // The condition comes from the relation, and from the foreign key where the relation names nothing.
            "select badge.label, staff_pay.wage from badge join staff_pay",
            "select badge.label, staff_pay.wage from badge, staff_pay",
            "select paper.label, staff_pay.wage from paper join staff_pay",
            // A stored query by its name: its plan stands in the question's own.
            "select r.who, r.wage from obj.query.all_pay r",
        ).map(::entities) +
            plan("the scan of an entity alone", pay, SchemaCode.ER) +
            plan("a sort over an entity", sorted(pay, "wage", "id"), SchemaCode.ER)

    /** An entity over a stored query, whose plan translate puts in under a mark. */
    val onStacked =
        listOf(
            "select * from pay_view",
            "select who, pay from pay_view",
            "select max(pay) as m from pay_view",
            "select id from pay_view order by pay, id",
            "select pay, count(*) as n from pay_view group by pay",
        ).map(::entities)

    /** Entities that leave rows out, by a filter of the binding and by one of the stored query. */
    val onFiltered =
        listOf(
            "select id from good_pay",
            "select id, who, wage from good_pay",
            "select id from high_pay",
            "select id, who, pay from high_pay",
        ).map(::entities)

    /** As [marked], over an entity. None in a window: translate leaves the entity there, and validate refuses that. */
    val markedOnEntities = listOf(plan("a mark over the entity", project(pay, wage, mark = mark), SchemaCode.ER))

    /** The key `id` of `finance.salary`, compared where a join has its condition from the caller or from the model. */
    val onTheKey =
        listOf(
            "select b.label, s.person from finance.badge b join finance.salary s on b.salary_id = s.id",
            "select b.label, s.person from finance.badge b left join finance.salary s on b.salary_id = s.id",
            "select id, person from finance.salary",
        ).map(::tables) +
            listOf(
                "select badge.label, staff_pay.who from badge join staff_pay",
                "select paper.label, staff_pay.who from paper join staff_pay",
                "select id, who from staff_pay",
            ).map(::entities)

    /** The key where no attribute pair gives the condition: [bare] says `join`, the other one a comma. */
    fun byForeignKey(bare: Boolean) =
        entities("select paper.label, staff_pay.who from paper ${if (bare) "join" else ","} staff_pay")

    /** What a value of [column] is asked for, by the kinds of question that need its type. */
    fun onType(column: String): List<Question> =
        listOf(
            "select id, $column from finance.salary",
            "select id from finance.salary where $column is null",
            "select $column, count(*) as n from finance.salary group by $column",
            "select count($column) as n from finance.salary",
            "select $column from finance.salary union all select $column from shop.orders",
        ).map(::tables) +
            entities("select id, $column from staff_pay".replace("amount", "wage"))

    /** The questions that compute with the value: a database may refuse them where the type is not known. */
    fun computing(column: String): List<Question> =
        when (SmallShop.typed.getValue(column)) {
            "bool" -> listOf("select id from finance.salary where $column")
            "int", "float" -> listOf("select sum($column) as s, max($column) as m from finance.salary")
            else -> listOf("select max($column) as m from finance.salary")
        }.map(::tables)

    fun ofText(sql: String) = tables(sql)

    fun ofEntities(sql: String) = entities(sql)

    /** A question for the columns [names] of [from], in the two languages that are written as JSON. */
    fun inTransDsl(
        from: QualifiedName,
        vararg names: String,
    ) = inJson(
        from,
        Language.TRANSFORMATION_DSL,
        """{"core": [{"dataObject": ${from.json()}}], "columns": [${names.json()}]}""",
    )

    fun inDataFrameDsl(
        from: QualifiedName,
        vararg names: String,
    ) = inJson(
        from,
        Language.DATAFRAME_DSL,
        """{"ops": [{"from": {"table": ${from.json()}}}, {"select": {"columns": [${names.json()}]}}]}""",
    )

    private fun inJson(
        from: QualifiedName,
        language: Language,
        source: String,
    ) = Question("$language: ${from.name}", from.schemaCode, language, source)

    private fun QualifiedName.json() = """{"schemaCode": "$schemaCode", "namespace": "$namespace", "name": "$name"}"""

    private fun Array<out String>.json() = joinToString { """{"name": "$it"}""" }

    fun column(name: String): Expression =
        Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName(name)).build()

    fun named(
        name: String,
        expression: Expression,
    ): NamedExpression =
        NamedExpression
            .newBuilder()
            .setExpression(expression)
            .setAlias(name)
            .build()

    /** A scan that names no columns, or gives each of [columns] the name beside it. */
    fun tableScan(
        table: QualifiedName,
        vararg columns: Pair<String, String>,
    ): PlanNode =
        PlanNode
            .newBuilder()
            .setTableScan(TableScanNode.newBuilder().setTable(table).addAllOutputColumns(outputColumns(columns)))
            .build()

    /** The other kind of scan, which has the name of an entity or of a table. */
    fun scan(
        from: QualifiedName,
        vararg columns: Pair<String, String>,
    ): PlanNode =
        PlanNode
            .newBuilder()
            .setScan(ScanNode.newBuilder().setObject(from).addAllOutputColumns(outputColumns(columns)))
            .build()

    private fun outputColumns(columns: Array<out Pair<String, String>>): List<ColumnRef> =
        columns.map { (own, given) ->
            ColumnRef
                .newBuilder()
                .setName(own)
                .setAlias(if (own == given) "" else given)
                .build()
        }

    /** A scan of either kind that gives the key the name of the amount, and the amount that of the key. */
    val swapped: List<PlanNode> =
        arrayOf("id" to "amount", "person" to "person", "amount" to "id").let {
            listOf(tableScan(SmallShop.salary.name, *it), scan(SmallShop.salary.name, *it))
        }

    fun project(
        input: PlanNode,
        vararg expressions: NamedExpression,
        mark: QualifiedName? = null,
    ): PlanNode {
        val project = ProjectNode.newBuilder().setInput(input).addAllExpressions(expressions.toList())
        if (mark != null) project.setExpandedFrom(mark)
        return PlanNode.newBuilder().setProject(project).build()
    }

    fun union(vararg inputs: PlanNode): PlanNode =
        PlanNode.newBuilder().setUnion(UnionNode.newBuilder().addAllInputs(inputs.toList()).setAll(true)).build()

    private fun marked(input: PlanNode) = project(input, amount, mark = mark)

    private fun filter(
        input: PlanNode,
        column: String,
        above: Long,
    ): PlanNode {
        val value =
            Expression
                .newBuilder()
                .setLiteral(Literal.newBuilder().setIntValue(above).setType("int"))
                .setResultType("int")
        val condition =
            FunctionCall
                .newBuilder()
                .setOperation("gt")
                .addOperands(column(column))
                .addOperands(value)
        return PlanNode
            .newBuilder()
            .setFilter(
                FilterNode
                    .newBuilder()
                    .setInput(input)
                    .setCondition(Expression.newBuilder().setFunction(condition).setResultType("bool")),
            ).build()
    }

    private fun sorted(
        input: PlanNode,
        vararg columns: String,
    ): PlanNode =
        PlanNode
            .newBuilder()
            .setSort(
                SortNode
                    .newBuilder()
                    .setInput(input)
                    .addAllSortKeys(
                        columns.map { SortKey.newBuilder().setColumn(ColumnRef.newBuilder().setName(it)).build() },
                    ),
            ).build()

    private fun limited(
        input: PlanNode,
        limit: Long,
    ): PlanNode =
        PlanNode.newBuilder().setLimitOffset(LimitOffsetNode.newBuilder().setInput(input).setLimit(limit)).build()

    /** The highest value of [column], one of [input]'s. */
    private fun highest(
        input: PlanNode,
        column: NamedExpression,
        mark: QualifiedName? = null,
    ): PlanNode =
        PlanNode
            .newBuilder()
            .setAggregate(
                AggregateNode
                    .newBuilder()
                    .setInput(project(input, column, mark = mark))
                    .addAggregates(
                        AggregateCall
                            .newBuilder()
                            .setFunction("max")
                            .addArgs(ColumnRef.newBuilder().setName(column.alias))
                            .setAlias("m"),
                    ),
            ).build()

    /** A window over the one value of [subquery]. */
    private fun windowOver(subquery: PlanNode): Expression {
        val value =
            Expression
                .newBuilder()
                .setSubquery(SubqueryExpression.newBuilder().setSubquery(subquery).setKind("scalar"))
                .setResultType("int")
        val frame =
            WindowFrame
                .newBuilder()
                .setLower(FrameBound.UNBOUNDED_PRECEDING)
                .setUpper(FrameBound.UNBOUNDED_FOLLOWING)
        return Expression
            .newBuilder()
            .setOver(
                OverExpression
                    .newBuilder()
                    .setAggregate("max")
                    .addOperands(value)
                    .setFrame(frame),
            ).setResultType("int")
            .build()
    }
}
