// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language

/**
 * Questions in TransDSL and in the DataFrame DSL, which are written as JSON. Those of the grid have a twin in SQL: the
 * two ask the same and get the same rows.
 */
object DslQuestions {
    data class Twins(
        val question: Question,
        val sql: Question,
    )

    /** The sides of a join, as a column in its condition names them. */
    private const val LEFT = "\$L"
    private const val RIGHT = "\$R"

    // Before the questions: they are made in the order in which they stand here.
    private val badge = SmallShop.badgeEntity

    /** The same things by their names on the tables and on the entities. */
    private class Names(
        val lane: SchemaCode,
        val salary: QualifiedName,
        val person: String,
        val amount: String,
        val badge: QualifiedName,
        val owner: String,
    ) {
        val from = sql(salary)
        val badges = sql(badge)

        fun twins(
            sql: String,
            question: Question,
        ) = Twins(question, Question(sql, lane, Language.SQL, sql))

        private fun sql(name: QualifiedName) =
            if (lane == SchemaCode.DB) "${name.namespace}.${name.name}" else name.name
    }

    private val tables =
        Names(SchemaCode.DB, SmallShop.salary.name, "person", "amount", SmallShop.badge.name, "salary_id")
    private val entities = Names(SchemaCode.ER, SmallShop.staffPay, "who", "wage", SmallShop.badgeEntity, "salary")
    private val orders = SmallShop.orders.name

    /** Each reads the amount in a place of its own, and its answer hangs on the value of it. */
    private fun Names.grid(): List<Twins> {
        val high = call("gt", column(amount), int(70001))
        val more = """{"alias": "x", "expression": ${call("add", column(amount), int(1))}}"""
        val highest = """{"alias": "x", "expression": ${highest(salary, amount)}}"""
        val anyHigh = call("gt", highest(salary, amount), int(70003))
        val byKey = call("eq", column(owner, LEFT), column("id", RIGHT))
        val byAmount = keys(amount to false, "id" to false)
        return listOf(
            twins("select id, $amount from $from", trans("columns", lane, core(salary), columns("id", amount))),
            twins("select * from $from", trans("the source alone", lane, core(salary))),
            twins(
                "select id from $from where $amount > 70001",
                trans("a filter", lane, core(salary), columns("id"), filter(high)),
            ),
            twins(
                "select $person, sum($amount) as s from $from group by $person",
                trans("a sum by a key", lane, core(salary), sum(person, amount)),
            ),
            twins(
                "select $person, sum($amount) as s from $from group by $person having sum($amount) > 70003",
                trans(
                    "a filter on a sum",
                    lane,
                    core(salary),
                    sum(person, amount),
                    filter(call("gt", column("s"), int(70003))),
                ),
            ),
            twins(
                "select id, $amount + 1 as x from $from",
                trans("a calculation", lane, core(salary), columns("id"), calculations(more)),
            ),
            // The second key has another name in the row of both.
            twins(
                "select b.label, s.$amount from $badges b join $from s on b.$owner = s.id",
                trans(
                    "a join",
                    lane,
                    core(badge, salary),
                    columns("label", amount),
                    filter(call("eq", column(owner), column("id0"))),
                ),
            ),
            twins(
                "select label, (select max($amount) from $from) as x from $badges",
                trans("a subquery in a calculation", lane, core(badge), columns("label"), calculations(highest)),
            ),
            twins(
                "select label from $badges where (select max($amount) from $from) > 70003",
                trans("a subquery in a filter", lane, core(badge), columns("label"), filter(anyHigh)),
            ),
            twins("select id, $amount from $from", frame("columns", lane, from(salary), select("id", amount))),
            twins("select * from $from", frame("the source alone", lane, from(salary))),
            twins(
                "select id, $amount from $from where $amount > 70001",
                frame("a filter", lane, from(salary), select("id", amount), where(high)),
            ),
            twins("select $amount + 1 as x from $from", frame("an assignment", lane, from(salary), assign(more))),
            twins(
                "select id, $amount from $from order by $amount, id",
                frame("a sort", lane, from(salary), select("id", amount), sorted(byAmount)),
            ),
            twins(
                "select id, $amount from $from order by $amount desc, id fetch first 1 rows only",
                frame(
                    "the first row of a sort",
                    lane,
                    from(salary),
                    select("id", amount),
                    sorted(keys(amount to true, "id" to false)),
                    """{"limit": {"n": "1"}}""",
                ),
            ),
            twins(
                "select $person, sum($amount) as s from $from group by $person order by s desc, $person",
                frame(
                    "a sum by a key, sorted by it",
                    lane,
                    from(salary),
                    """{"groupby": {"keys": ["$person"],
                        "aggregates": [{"function": "sum", "args": [{"name": "$amount"}], "alias": "s"}]}}""",
                    sorted(keys("s" to true, person to false)),
                ),
            ),
            twins(
                "select b.label, s.$amount from $badges b join $from s on b.$owner = s.id",
                frame("a join", lane, from(badge), join(salary, byKey), select("label", amount)),
            ),
            twins(
                "select b.label, s.$amount from $badges b left join $from s on b.$owner = s.id",
                frame("a left join", lane, from(badge), join(salary, byKey, "LEFT"), select("label", amount)),
            ),
            twins(
                "select (select max($amount) from $from) as x from $badges",
                frame("a subquery in an assignment", lane, from(badge), assign(highest)),
            ),
            twins(
                "select label from $badges where (select max($amount) from $from) > 70003",
                frame("a subquery in a filter", lane, from(badge), select("label"), where(anyHigh)),
            ),
        )
    }

    /** By the amount itself, in two tables that have a column of that name. */
    private val byAmount =
        "select o.id, s.id as sid from shop.orders o join finance.salary s on o.amount = s.amount".let { sql ->
            val both = """"columns": [{"name": "id"}, {"name": "id0", "alias": "sid"}]"""
            listOf(
                tables.twins(
                    sql,
                    trans(
                        "a join by the amount",
                        SchemaCode.DB,
                        core(orders, SmallShop.salary.name),
                        both,
                        filter(call("eq", column("amount"), column("amount0"))),
                    ),
                ),
                tables.twins(
                    sql,
                    frame(
                        "a join by the amount",
                        SchemaCode.DB,
                        from(orders),
                        join(SmallShop.salary.name, call("eq", column("amount", LEFT), column("amount", RIGHT))),
                        """{"select": {$both}}""",
                    ),
                ),
            )
        }

    val twinsOnTables = tables.grid() + byAmount
    val twinsOnEntities = entities.grid()

    val twinsOnStacked =
        listOf(
            entities.twins(
                "select who, pay from pay_view",
                trans("columns", SchemaCode.ER, core(SmallShop.payView), columns("who", "pay")),
            ),
            entities.twins(
                "select id from pay_view where pay > 70001",
                trans(
                    "a filter",
                    SchemaCode.ER,
                    core(SmallShop.payView),
                    columns("id"),
                    filter(call("gt", column("pay"), int(70001))),
                ),
            ),
            entities.twins(
                "select id, pay from pay_view order by pay, id",
                frame(
                    "a sort",
                    SchemaCode.ER,
                    from(SmallShop.payView),
                    select("id", "pay"),
                    sorted(keys("pay" to false, "id" to false)),
                ),
            ),
        )

    val twinsOnFiltered =
        listOf(SmallShop.goodPay to "wage", SmallShop.highPay to "pay").flatMap { (entity, amount) ->
            val sql = "select id, who, $amount from ${entity.name}"
            val names = arrayOf("id", "who", amount)
            listOf(
                entities.twins(sql, trans("columns", SchemaCode.ER, core(entity), columns(*names))),
                entities.twins(sql, frame("columns", SchemaCode.ER, from(entity), select(*names))),
            )
        }

    /** The key is compared, and the amount is not named. */
    val twinsOnTheKey =
        listOf(tables, entities).flatMap { names ->
            val (salary, badge) = names.salary to names.badge
            val sql =
                "select b.label, s.${names.person} " +
                    "from ${names.badges} b join ${names.from} s on b.${names.owner} = s.id"
            listOf(
                trans(
                    "a join, by the key",
                    names.lane,
                    core(badge, salary),
                    columns("label", names.person),
                    filter(call("eq", column(names.owner), column("id0"))),
                ),
                frame(
                    "a join, by the key",
                    names.lane,
                    from(badge),
                    join(salary, call("eq", column(names.owner, LEFT), column("id", RIGHT))),
                    select("label", names.person),
                ),
            ).map { names.twins(sql, it) }
        }

    private fun Names.withoutTheAmount(): List<Twins> {
        val ann = call("eq", column(person), """{"literal": {"stringValue": "ann", "type": "text"}}""")
        val sql = "select id, $person from $from"
        return listOf(
            twins(sql, trans("other columns", lane, core(salary), columns("id", person))),
            twins(
                "$sql where $person = 'ann'",
                trans("a filter on another column", lane, core(salary), columns("id", person), filter(ann)),
            ),
            twins(sql, frame("other columns", lane, from(salary), select("id", person))),
            twins(
                "$sql where $person = 'ann' order by id",
                frame(
                    "a filter on another column",
                    lane,
                    from(salary),
                    select("id", person),
                    where(ann),
                    sorted(keys("id" to false)),
                ),
            ),
        )
    }

    /** They read the table, and never name the amount. */
    val twinsWithoutTheAmount = tables.withoutTheAmount() + entities.withoutTheAmount()

    /** A question that a caller marked as only translate may, and the same one without the mark. */
    val markedOnEntities: List<Pair<Question, Question>> =
        listOf<(QualifiedName?) -> Question>(
            { trans("a mark in a calculation", SchemaCode.ER, core(badge), columns("label"), calculations(x(it))) },
            { trans("a mark in a filter", SchemaCode.ER, core(badge), columns("label"), filter(anyHigh(it))) },
            { frame("a mark in an assignment", SchemaCode.ER, from(badge), assign(x(it))) },
            { frame("a mark in a filter", SchemaCode.ER, from(badge), select("label"), where(anyHigh(it))) },
        ).map { it(badge) to it(null) }

    /** As [markedOnEntities], where a join says its condition. */
    val markedInJoin: Pair<Question, Question> =
        { mark: QualifiedName? ->
            val byKey = call("eq", column("salary", LEFT), column("id", RIGHT))
            val on = call("and", byKey, anyHigh(mark))
            frame(
                "a mark in a join's condition",
                SchemaCode.ER,
                from(badge),
                join(SmallShop.staffPay, on),
                select("label", "who"),
            )
        }.let { it(badge) to it(null) }

    private fun x(mark: QualifiedName?) =
        """{"alias": "x", "expression": ${highest(SmallShop.staffPay, "wage", mark)}}"""

    private fun anyHigh(mark: QualifiedName?) = call("gt", highest(SmallShop.staffPay, "wage", mark), int(70003))

    /** Questions on tables that name [other] in each place that takes a name; [amount] is one of its columns. */
    fun naming(
        other: QualifiedName,
        amount: String,
    ): List<Question> {
        val salary = SmallShop.salary.name
        val key = call("eq", column("id", LEFT), column("id", RIGHT))
        val subqueries = listOf("tableScan", "scan").map { highest(other, amount, scan = it) }
        return listOf(
            trans("the source", SchemaCode.DB, core(other), columns("id")),
            trans("the source, and all of it", SchemaCode.DB, core(other)),
            trans(
                "one of two sources",
                SchemaCode.DB,
                core(salary, other),
                columns("id"),
                filter(call("eq", column("id"), column("id0"))),
            ),
            frame("the source", SchemaCode.DB, from(other), select("id")),
            frame("the right side of a join", SchemaCode.DB, from(salary), join(other, key), select("id")),
            frame("the left side of a join", SchemaCode.DB, from(other), join(salary, key), select("id")),
        ) +
            subqueries.flatMap {
                val high = call("gt", it, int(70003))
                val x = """{"alias": "x", "expression": $it}"""
                listOf(
                    trans("a subquery of a filter", SchemaCode.DB, core(salary), columns("id"), filter(high)),
                    trans("a subquery of a calculation", SchemaCode.DB, core(salary), columns("id"), calculations(x)),
                    frame("a subquery of a filter", SchemaCode.DB, from(salary), select("id"), where(high)),
                    frame("a subquery of an assignment", SchemaCode.DB, from(salary), assign(x)),
                )
            }
    }

    /** The columns [names] of [source] as it is stated in [lane]. */
    fun columnsOf(
        source: QualifiedName,
        lane: SchemaCode,
        vararg names: String,
    ) = listOf(
        trans("columns", lane, core(source), columns(*names)),
        frame("columns", lane, from(source), select(*names)),
    )

    /** `finance.paper` and `finance.salary` or, [without] a foreign key, `finance.badge` instead of the first. */
    fun severalTables(without: Boolean = false) =
        trans(
            "two tables, the filter is not their key",
            SchemaCode.DB,
            core((if (without) SmallShop.badge else SmallShop.paper).name, SmallShop.salary.name),
            columns("label", "person"),
            filter(call("gt", column("amount"), int(70001))),
        )

    /** A question that reads a workspace, and one that reads a table beside it. */
    val onWorkspaces =
        listOf(
            trans("a workspace", SchemaCode.DB, """"core": [{"workspaceRef": "w1"}]""", columns("id")),
            frame("a workspace", SchemaCode.DB, """{"from": {"workspaceRef": "w1"}}""", select("id")),
        )
    val besideWorkspaces =
        listOf(
            trans(
                "a table beside a workspace",
                SchemaCode.DB,
                """"core": [{"workspaceRef": "w1"}, {"dataObject": ${SmallShop.salary.name.json()}}]""",
                columns("person"),
                filter(call("eq", column("key"), column("id"))),
            ),
            frame(
                "a table beside a workspace",
                SchemaCode.DB,
                from(SmallShop.salary.name),
                """{"join": {"rightWorkspaceRef": "w1",
                    "on": ${call("eq", column("id", LEFT), column("key", RIGHT))}}}""",
                select("person"),
            ),
        )

    // The JSON of the two languages. An expression is one of a plan, and a subquery in it is any plan.

    private fun trans(
        name: String,
        lane: SchemaCode,
        vararg parts: String,
    ) = Question("TransDSL, $lane: $name", lane, Language.TRANSFORMATION_DSL, "{${parts.joinToString()}}")

    private fun frame(
        name: String,
        lane: SchemaCode,
        vararg operations: String,
    ): Question {
        val source = """{"ops": [${operations.joinToString()}]}"""
        return Question("DataFrame DSL, $lane: $name", lane, Language.DATAFRAME_DSL, source)
    }

    private fun core(vararg names: QualifiedName) =
        """"core": [${names.joinToString { """{"dataObject": ${it.json()}}""" }}]"""

    private fun columns(vararg names: String) = """"columns": [${names.joinToString { """{"name": "$it"}""" }}]"""

    private fun filter(condition: String) = """"filter": $condition"""

    private fun calculations(calculation: String) = """"calculations": [$calculation]"""

    private fun sum(
        key: String,
        column: String,
    ) = """"aggregation": {"group": ["$key"], "sum": [{"name": "$column", "alias": "s"}]}"""

    private fun from(name: QualifiedName) = """{"from": {"table": ${name.json()}}}"""

    private fun select(vararg names: String) = """{"select": {${columns(*names)}}}"""

    private fun where(condition: String) = """{"filter": {"condition": $condition}}"""

    private fun assign(expression: String) = """{"assign": {"expressions": [$expression]}}"""

    private fun sorted(keys: String) = """{"orderby": {"keys": [$keys]}}"""

    /** Each column, and whether it goes down. */
    private fun keys(vararg columns: Pair<String, Boolean>) =
        columns.joinToString { (name, down) -> """{"column": {"name": "$name"}, "descending": $down}""" }

    private fun join(
        right: QualifiedName,
        on: String,
        type: String = "INNER",
    ) = """{"join": {"rightTable": ${right.json()}, "joinType": "$type", "on": $on}}"""

    private fun QualifiedName.json() = """{"schemaCode": "$schemaCode", "namespace": "$namespace", "name": "$name"}"""

    /** A column, in a join's condition with the [side] that it belongs to. */
    private fun column(
        name: String,
        side: String = "",
    ) = """{"columnRef": {"name": "$name", "sourceAlias": "$side"}}"""

    private fun int(value: Int) = """{"literal": {"intValue": "$value", "type": "int"}}"""

    private fun call(
        operation: String,
        vararg operands: String,
    ) = """{"function": {"operation": "$operation", "operands": [${operands.joinToString()}]}}"""

    /** The highest [amount] of [from], as a plan in an expression; [scan] is the kind of node that reads it. */
    private fun highest(
        from: QualifiedName,
        amount: String,
        mark: QualifiedName? = null,
        scan: String = "tableScan",
    ): String {
        val read = if (scan == "scan") "object" else "table"
        val marked = mark?.let { """"expandedFrom": ${it.json()},""" }.orEmpty()
        return """{"subquery": {"kind": "scalar", "subquery": {"aggregate": {
            "aggregates": [{"function": "max", "args": [{"name": "x"}], "alias": "m"}],
            "input": {"project": {$marked "expressions": [{"alias": "x", "expression": ${column(amount)}}],
              "input": {"$scan": {"$read": ${from.json()}}}}}}}}}"""
    }
}
