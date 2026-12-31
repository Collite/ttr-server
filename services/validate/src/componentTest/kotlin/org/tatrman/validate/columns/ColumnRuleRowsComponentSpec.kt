// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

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
import org.tatrman.testkit.containers.Containers
import org.tatrman.validate.columns.SmallShop.KEEPER
import org.tatrman.validate.columns.SmallShop.ask
import java.sql.Connection
import java.sql.SQLException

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
                    }.getOrElse { it.toString() }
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
                        val answer = stored.rows(service.ask(question).sql(), true)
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
            val rows = buildList { while (result.next()) add(names.indices.map { result.getString(it + 1) }) }
            Rows(names, if (ordered) rows else rows.sortedBy { it.toString() })
        }
    }
