// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.postgresql.ds.PGSimpleDataSource
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.testkit.containers.Containers
import org.tatrman.validate.columns.SmallShop.KEEPER
import org.tatrman.validate.columns.SmallShop.ask
import org.tatrman.validate.columns.SmallShop.check
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types

/**
 * Who is under a column rule gets the answer that anybody gets from a table that really holds the rule's value. So
 * there are two databases: `stored` has the tables as they are, and in `shown` the column has been overwritten. The
 * SQL of a question under the rules, run on the first, has to give what the SQL of the same question without a rule
 * gives on the second. No question needs an expected answer of its own.
 */
@Tags("component")
class ColumnRuleRowsComponentSpec :
    StringSpec({
        val postgres = Containers.postgres()
        lateinit var stored: Connection
        lateinit var shown: Connection
        val free = SmallShop.validateWith()

        beforeSpec {
            postgres.start()
            // For PostgreSQL translate writes a table without its schema.
            val schemas = SmallShop.tables.map { it.name.namespace }.distinct()

            fun connect(database: String): Connection =
                PGSimpleDataSource()
                    .apply {
                        setURL(postgres.jdbcUrl)
                        user = postgres.username
                        password = postgres.password
                        databaseName = database
                        currentSchema = schemas.joinToString(",")
                    }.connection
            stored = connect(postgres.databaseName)
            stored.run("create database shown")
            shown = connect("shown")
            for (database in listOf(stored, shown)) {
                schemas.forEach { database.run("create schema $it") }
                for (table in SmallShop.tables) {
                    val columns = table.columns.joinToString { "${it.name} ${it.type}" }
                    database.run("create table ${table.sqlName()} ($columns)")
                }
            }
            stored.fill()
        }

        afterSpec { postgres.stop() }

        /** `shown` as a caller under [rules] sees it. */
        fun show(rules: Rules) {
            shown.fill()
            val table = SmallShop.salary.sqlName()
            shown.run("delete from $table where not (${rules.rows})")
            for ((column, value) in rules.shown) shown.run("update $table set $column = $value")
        }

        /** What is wrong with the answers to [questions] under [rules]. */
        fun wrongs(
            rules: Rules,
            questions: List<Question>,
        ): List<String> {
            show(rules)
            val service = SmallShop.validateWith(*rules.policies.toTypedArray())
            return questions.mapNotNull { question ->
                val wrong =
                    runCatching {
                        // The order of rows with the same key is the database's.
                        val ordered = question.ordered && "id" !in rules.shown
                        val answer = stored.rows(service.ask(question).sql(), ordered)
                        val expected = shown.rows(free.ask(question).sql(), ordered)
                        "$answer instead of $expected".takeIf { answer != expected }
                    }.getOrElse { if (it.refusesNull(rules, question)) null else it.toString() }
                wrong?.let { "$rules | $question | $it" }
            }
        }

        val overTheTable = Questions.onTables + Questions.onEntities + Questions.onStacked + Questions.markedOnEntities

        "each question of the grid hangs on the stored value" {
            for (rules in Rules.onTheTable.take(2)) {
                show(rules)
                val same =
                    overTheTable.filter {
                        val sql = free.ask(it).sql()
                        stored.rows(sql, it.ordered) == shown.rows(sql, it.ordered)
                    }
                withClue(rules) { same.shouldBeEmpty() }
            }
        }

        "under a rule on the table each question gets the answer of a table that holds the rule's value" {
            Rules.onTheTable.flatMap { wrongs(it, overTheTable) }.shouldBeEmpty()
        }

        "under a rule on the entity, too" {
            Rules.onTheEntity.flatMap { wrongs(it, Questions.onEntities) }.shouldBeEmpty()
        }

        "under a rule on an entity over a stored query, too" {
            wrongs(Rules.onTheStackedEntity, Questions.onStacked).shouldBeEmpty()
        }

        "a question that does not name the masked column gets the rows that the rule leaves" {
            val onEntities = Questions.withoutTheAmount.filter { it.lane == SchemaCode.ER }
            val wrong =
                Rules.onTheTable.flatMap { wrongs(it, Questions.withoutTheAmount) } +
                    Rules.onTheEntity.flatMap { wrongs(it, onEntities) }
            wrong.shouldBeEmpty()
        }

        "without a rule a question in TransDSL or DataFrame DSL gets the rows of its twin in SQL" {
            val twins =
                DslQuestions.twinsOnTables + DslQuestions.twinsOnEntities + DslQuestions.twinsOnStacked +
                    DslQuestions.twinsOnFiltered + DslQuestions.twinsOnTheKey + DslQuestions.twinsWithoutTheAmount
            val wrong =
                twins.mapNotNull { (question, sql) ->
                    val ordered = question.ordered && sql.ordered
                    val answers =
                        listOf(question, sql).map { runCatching { stored.rows(free.ask(it).sql(), ordered) } }
                    "$question: ${answers.first()} instead of ${answers.last()}".takeIf {
                        answers.any { it.isFailure } || answers.distinct().size > 1
                    }
                }
            wrong.shouldBeEmpty()
        }

        // The condition of their one foreign key, as a comma list in SQL gets it. Without one it stays the product.
        "a TransDSL question on two tables gets the rows that belong together" {
            fun rows(question: Question) = stored.rows(free.ask(question).sql(), false).rows
            rows(DslQuestions.severalTables()) shouldBe listOf(listOf<String?>("p1", "ann"), listOf("p3", "ann"))
            rows(DslQuestions.severalTables(without = true)).size shouldBe SmallShop.badge.rows.size * 3
        }

        "a rule on the rows of an entity holds in a question on one that is made from it, in each language" {
            val narrowed = Rules.not("wage", "70001", "int")
            val service = SmallShop.validateWith(Rules.rule(SmallShop.staffPay, narrowed = narrowed))
            for (question in DslQuestions.columnsOf(SmallShop.payView, SchemaCode.ER, "id", "pay") +
                Questions.ofEntities("select id, pay from pay_view")) {
                withClue(question) {
                    stored.rows(service.ask(question).sql(), false).rows shouldBe
                        listOf(listOf<String?>("1", "70003"), listOf("3", "70004"), listOf("4", "70002"))
                }
            }
        }

        "a stored query over a table gives by its name the rows of the same question in SQL, also under a rule" {
            val masked = Rules.rule(SmallShop.salary.name, Rules.mask("amount"))
            for (rules in listOf(emptyList<String>(), listOf(masked))) {
                val service = SmallShop.validateWith(*rules.toTypedArray())

                fun rows(question: Question) = stored.rows(service.ask(question).sql(), false).rows
                val inSql = rows(Questions.ofText("select id, amount from obj.query.good_pay__filter"))
                for (question in DslQuestions.columnsOf(SmallShop.goodPayByName, SchemaCode.DB, "id", "amount")) {
                    withClue("$question | $rules") { rows(question) shouldBe inSql }
                }
            }
        }

        // The rule on an entity is about the questions that name it; the one on the table closes the value.
        "through an entity over a stored query a rule on the inner entity does not hold, the same on its table does" {
            val inner = Rules.onTheEntity.first()
            val table = Rules.onTheTable.first()
            show(table)
            for (question in Questions.onStacked) {
                withClue(question) {
                    val sql = free.ask(question).sql()
                    val open = SmallShop.validateWith(*inner.policies.toTypedArray()).ask(question).sql()
                    stored.rows(open, question.ordered) shouldBe stored.rows(sql, question.ordered)
                    val closed = SmallShop.validateWith(*table.policies.toTypedArray()).ask(question).sql()
                    stored.rows(closed, question.ordered) shouldBe shown.rows(sql, question.ordered)
                }
            }
        }

        "a join by a masked key goes by the rule's value" {
            Rules.onTheKey.flatMap { wrongs(it, Questions.onTheKey) }.shouldBeEmpty()
        }

        "in no answer stands a stored amount" {
            val seen = mutableListOf<String>()
            for ((sets, questions) in listOf(
                Rules.onTheTable to overTheTable,
                Rules.onTheEntity to Questions.onEntities,
                listOf(Rules.onTheStackedEntity) to Questions.onStacked,
            )) {
                for (rules in sets) {
                    val service = SmallShop.validateWith(*rules.policies.toTypedArray())
                    for (question in questions) {
                        val answer =
                            try {
                                stored.rows(service.ask(question).sql(), true)
                            } catch (refused: SQLException) {
                                if (refused.refusesNull(rules, question)) continue
                                throw refused
                            }
                        val cells = answer.rows.flatten().filterNotNull()
                        if (cells.any { cell -> SmallShop.rawAmounts.any { it in cell } }) seen += "$rules | $question"
                    }
                }
            }
            seen.shouldBeEmpty()
        }

        "a mask without a value is a NULL that a question can go on with, for each type" {
            val wrong =
                SmallShop.typed.keys.flatMap { column ->
                    val rules =
                        Rules(
                            "no value for $column",
                            listOf(Rules.rule(SmallShop.salary.name, Rules.mask(column, null))),
                            mapOf(column to "null"),
                        )
                    // A date and a timestamp are one type in a plan, so their NULL has none: a database may refuse to
                    // compute with it.
                    val untyped = SmallShop.typed.getValue(column) == "datetime"
                    wrongs(rules, Questions.onType(column)) +
                        if (untyped) emptyList() else wrongs(rules, Questions.computing(column))
                }
            wrong.shouldBeEmpty()
        }

        "a question that computes with the NULL of a date or a timestamp gets the right answer or a refusal" {
            for (column in SmallShop.typed.filterValues { it == "datetime" }.keys) {
                val service = SmallShop.validateWith(Rules.rule(SmallShop.salary.name, Rules.mask(column, null)))
                for (question in Questions.computing(column)) {
                    withClue(question) {
                        val sql = service.ask(question).sql()
                        val answer =
                            try {
                                stored.rows(sql, true).rows
                            } catch (refused: SQLException) {
                                refused.sqlState shouldNotBe null
                                listOf(listOf<String?>(null))
                            }
                        answer shouldBe listOf(listOf<String?>(null))
                    }
                }
            }
        }

        "over a stored query a NULL without a type can be shown, compared, sorted, grouped, counted and united" {
            val more =
                listOf(
                    "select id from pay_view where pay > 0",
                    "select id from pay_view where pay is null",
                    "select count(pay) as n from pay_view",
                    "select id, pay from pay_view union all select id, salary from badge",
                ).map(Questions::ofEntities)
            wrongs(Rules.noValueOnTheStackedEntity, Questions.onStacked + more).shouldBeEmpty()
        }

        "a sum over it is refused" {
            val service = SmallShop.validateWith(*Rules.noValueOnTheStackedEntity.policies.toTypedArray())
            val sql = service.ask(Questions.ofEntities("select sum(pay) as s from pay_view")).sql()
            shouldThrow<SQLException> { stored.rows(sql, true) }.sqlState shouldBe "42725"
        }

        // The filter stands above the scan of the table, so it goes by the value too.
        "an entity that leaves rows out by a masked column of its table goes by the rule's value" {
            val counts = listOf("good_pay", "high_pay").map { Questions.ofEntities("select count(*) as n from $it") }
            for (question in counts) {
                stored.rows(free.ask(question).sql(), true).rows shouldBe listOf(listOf<String?>("2"))
            }
            for ((rules, left) in Rules.onTheFiltered.zip(listOf("0", "4"))) {
                wrongs(rules, Questions.onFiltered + counts).shouldBeEmpty()
                val service = SmallShop.validateWith(*rules.policies.toTypedArray())
                for (question in counts) {
                    withClue("$rules | $question") {
                        stored.rows(service.ask(question).sql(), true).rows shouldBe listOf(listOf<String?>(left))
                    }
                }
            }
        }

        "a scan of either kind that swaps the names of two columns gives the value under the new name" {
            for (rules in Rules.onTheTable.filterNot { "no value" in it.name }) {
                show(rules)
                val service = SmallShop.validateWith(*rules.policies.toTypedArray())
                for (plan in Questions.swapped) {
                    withClue("$rules | $plan") {
                        val checked = service.check(plan)
                        checked.messagesList.shouldBeEmpty()
                        stored.rows(sql(checked.plan), false) shouldBe shown.rows(sql(plan), false)
                    }
                }
            }
        }

        "a scan of either kind that swaps them leaves out the rows that a rule on rows says" {
            val rule = Rules.rule(SmallShop.salary.name, narrowed = Rules.not("amount", "70001", "int"))
            for (plan in Questions.swapped) {
                withClue(plan) {
                    val answer = stored.rows(sql(SmallShop.validateWith(rule).check(plan).plan), false)
                    answer.rows.map { it[answer.names.indexOf("id")] }.sortedBy { it } shouldBe
                        listOf("70002", "70003", "70004")
                }
            }
        }

        // The value is written as the rule says it, also where it is a text and the column a number.
        "a text over a number is shown, and never the number" {
            val text = Rules.mask("amount", "\"***\"", "text")
            val service = SmallShop.validateWith(Rules.rule(SmallShop.salary.name, text))
            val shows =
                listOf(
                    "select id, amount from finance.salary",
                    "select amount, count(*) as n from finance.salary group by amount",
                    "select distinct amount from finance.salary",
                )
            for (sql in shows) {
                withClue(sql) {
                    val rows = stored.rows(service.ask(Questions.ofText(sql)).sql(), false).rows
                    rows.shouldNotBeEmpty()
                    rows.flatten().filterNotNull().contains("***") shouldBe true
                }
            }
            for (question in overTheTable) {
                // Translate or the database refuses what computes with a text here.
                val answer = runCatching { stored.rows(service.ask(question).sql(), true) }.getOrNull()
                val cells =
                    answer
                        ?.rows
                        .orEmpty()
                        .flatten()
                        .filterNotNull()
                withClue(question) {
                    cells.filter { cell -> SmallShop.rawAmounts.any { it in cell } }.shouldBeEmpty()
                }
            }
        }

        "over a masked key a comma list stays a product, without a key in it" {
            val question = Questions.byForeignKey(bare = false)
            val service = SmallShop.validateWith(*Rules.onTheEntitysKey.policies.toTypedArray())
            val answer = stored.rows(service.ask(question).sql(), false)
            answer.rows.size shouldBe SmallShop.paper.rows.size * SmallShop.salary.rows.size
        }

        "an exempt caller gets the stored values" {
            val service = SmallShop.validateWith(Rules.rule(SmallShop.salary.name, Rules.mask("amount")))
            for (question in overTheTable) {
                withClue(question) {
                    val answer = stored.rows(service.ask(question, KEEPER).sql(), question.ordered)
                    answer shouldBe stored.rows(free.ask(question).sql(), question.ordered)
                }
            }
        }

        "a mask on one column leaves the index on another in use" {
            val table = SmallShop.salary.sqlName()
            stored.autoCommit = false
            try {
                // In a transaction of its own: the other cases have the small table.
                stored.run(
                    "insert into $table (id, person, amount) " +
                        "select n, 'p' || n, n from generate_series(1000, 40000) as n",
                )
                stored.run("create index salary_person on $table (person)")
                stored.run("analyze $table")
                val question = Questions.ofText("select id, amount from finance.salary where person = 'p7777'")
                val service = SmallShop.validateWith(Rules.rule(SmallShop.salary.name, Rules.mask("amount")))
                for (asked in listOf(free, service)) {
                    val sql = asked.ask(question).sql()
                    val way =
                        stored
                            .rows("explain $sql", true)
                            .rows
                            .flatten()
                            .joinToString("\n")
                    withClue(sql) {
                        way shouldContain "salary_person"
                        way shouldNotContain "Seq Scan"
                    }
                }
            } finally {
                stored.rollback()
                stored.autoCommit = true
            }
        }
    })

/** The SQL of a plan as it is, without translate before it. */
private fun sql(plan: PlanNode): String = SmallShop.Answer(plan, emptyList(), emptyList(), emptyList()).sql()

/**
 * In a window translate writes the NULL of a mask without its type, and PostgreSQL does not know which `sum` or `avg`
 * is meant. It refuses the question with "ambiguous function" then: no answer is a wrong one.
 */
private fun Throwable.refusesNull(
    rules: Rules,
    question: Question,
): Boolean =
    this is SQLException &&
        sqlState == "42725" &&
        "null" in rules.shown.values &&
        ("sum(" in question.source || "avg(" in question.source) &&
        " over (" in question.source

private fun SmallShop.Table.sqlName() = "${name.namespace}.${name.name}"

/** An answer: the names of its columns, and its rows with each value as text. */
private data class Rows(
    val names: List<String>,
    val rows: List<List<String?>>,
)

private fun Connection.run(sql: String) {
    createStatement().use { it.execute(sql) }
}

/** The rows of the model's tables, and no others. */
private fun Connection.fill() {
    for (table in SmallShop.tables) {
        run("truncate ${table.sqlName()}")
        for (row in table.rows) run("insert into ${table.sqlName()} values ($row)")
    }
}

/** The answer to [sql]; [ordered] keeps the rows as they come. */
private fun Connection.rows(
    sql: String,
    ordered: Boolean,
): Rows =
    createStatement().use { statement ->
        statement.executeQuery(sql).use { result ->
            val names = (1..result.metaData.columnCount).map { result.metaData.getColumnLabel(it) }
            // A number counts by its value: a NULL beside it in a UNION can change how many decimals are written.
            val numbers =
                names.indices.map { result.metaData.getColumnType(it + 1) in setOf(Types.NUMERIC, Types.DOUBLE) }

            fun cell(index: Int): String? =
                if (numbers[index]) {
                    result.getBigDecimal(index + 1)?.stripTrailingZeros()?.toPlainString()
                } else {
                    result.getString(index + 1)
                }
            val rows = buildList { while (result.next()) add(names.indices.map(::cell)) }
            Rows(names, if (ordered) rows else rows.sortedBy { it.toString() })
        }
    }
