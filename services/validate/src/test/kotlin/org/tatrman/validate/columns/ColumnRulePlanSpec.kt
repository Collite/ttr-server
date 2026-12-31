// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.validate.columns.SmallShop.KEEPER
import org.tatrman.validate.columns.SmallShop.ask
import org.tatrman.validate.columns.SmallShop.check
import org.tatrman.validate.grpc.ValidateServiceImpl

/**
 * A column rule is placed at the scan, so it holds for whatever stands above: each question of the grid goes through
 * the real translate and validate, and the plan that would run is looked at. The rows are in
 * `ColumnRuleRowsComponentSpec`.
 */
class ColumnRulePlanSpec :
    StringSpec({
        val salary = SmallShop.salary.name
        val overTheTable = Questions.onTables + Questions.onEntities + Questions.onStacked + Questions.markedOnEntities

        // Several cases look at one answer.
        val services = HashMap<Rules, ValidateServiceImpl>()
        val answers = HashMap<Pair<Rules, Question>, SmallShop.Answer>()

        fun Rules.answer(question: Question): SmallShop.Answer =
            answers.getOrPut(this to question) {
                services.getOrPut(this) { SmallShop.validateWith(*policies.toTypedArray()) }.ask(question)
            }

        /** What is wrong with the plans that [questions] get under [rules]. */
        fun wrongs(
            rules: Rules,
            questions: List<Question>,
        ): List<String> =
            questions.mapNotNull { question ->
                val answer = rules.answer(question)
                val scans =
                    answer.plan
                        ?.let(Plans::scans)
                        .orEmpty()
                        .filter { it.table == salary }
                val wrong =
                    when {
                        answer.plan == null -> "refused: ${answer.codes}"
                        scans.isEmpty() -> "does not read the table"
                        else -> {
                            val open = rules.shown.keys.filterNot { column -> scans.all { it.masks(column) } }
                            open.takeIf { it.isNotEmpty() }?.let { "open: $it" }
                        }
                    }
                wrong?.let { "$rules | $question | $it" }
            }

        "a rule on the table masks at each scan of it, whatever the question" {
            Rules.onTheTable.flatMap { wrongs(it, overTheTable) }.shouldBeEmpty()
        }

        "a rule on the entity masks at each scan that the entity is read by" {
            Rules.onTheEntity.flatMap { wrongs(it, Questions.onEntities) }.shouldBeEmpty()
        }

        "a masked key is masked where a join compares it, too" {
            Rules.onTheKey.flatMap { wrongs(it, Questions.onTheKey) }.shouldBeEmpty()
        }

        "each of these plans is SQL in every dialect" {
            val failed =
                (Rules.onTheTable + Rules.onTheKey).flatMap { rules ->
                    val questions = if (rules in Rules.onTheKey) Questions.onTheKey else overTheTable
                    questions.flatMap { question ->
                        val answer = rules.answer(question)
                        listOf(
                            SqlDialect.POSTGRESQL,
                            SqlDialect.MSSQL,
                            SqlDialect.MYSQL_MARIADB,
                            SqlDialect.DUCKDB,
                        ).mapNotNull { dialect ->
                            runCatching { answer.sql(dialect) }
                                .exceptionOrNull()
                                ?.let { "$rules | $question | $dialect: ${it.message}" }
                        }
                    }
                }
            failed.shouldBeEmpty()
        }

        "deny refuses each question on the table, by a rule on it or on the entity" {
            val byRule =
                mapOf(
                    Rules.rule(salary, Rules.deny("amount")) to overTheTable,
                    Rules.rule(SmallShop.staffPay, Rules.deny("wage")) to Questions.onEntities,
                    Rules.rule(SmallShop.payView, Rules.deny("pay")) to Questions.onStacked,
                )
            for ((rule, questions) in byRule) {
                val service = SmallShop.validateWith(rule)
                for (question in questions) {
                    withClue("$rule | $question") {
                        val answer = service.ask(question)
                        answer.plan shouldBe null
                        answer.codes shouldContain "column_denied"
                    }
                }
            }
        }

        // The plan of a question names every column of the table at its scan.
        "deny on one column closes its table, also to a question that does not name the column" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.deny("amount")))
            service.ask(Questions.ofText("select id, person from finance.salary")).codes shouldContain "column_denied"
            service.ask(Questions.ofText("select id, amount from shop.orders")).plan shouldNotBe null
        }

        "deny holds for a scan that names no columns" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.deny("amount")))
            val answer = service.check(Questions.tableScan(salary))
            answer.hasPlan() shouldBe false
            answer.messagesList.map { it.code } shouldContain "column_denied"
        }

        "the rule's filter stands under the mask, on the stored value" {
            val rules = Rules.onTheTable.single { "itself" in it.name }
            for (question in overTheTable) {
                withClue(question) {
                    val scans = Plans.scans(checkNotNull(rules.answer(question).plan)).filter { it.table == salary }
                    scans.shouldNotBeEmpty()
                    scans.map { it.filters }.distinct() shouldBe listOf(1)
                }
            }
        }

        "another table with a column of that name is left as it is" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            val both = overTheTable.filter { "orders" in it.source }
            both.shouldNotBeEmpty()
            for (question in both) {
                withClue(question) {
                    val others =
                        Plans.scans(checkNotNull(service.ask(question).plan)).filter {
                            it.table == SmallShop.orders.name
                        }
                    others.shouldNotBeEmpty()
                    others.filter { it.masks("amount") }.shouldBeEmpty()
                }
            }
        }

        "a mask without a value is a NULL of the column's type" {
            for ((column, type) in SmallShop.typed) {
                val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask(column, null)))
                for (question in Questions.onType(column) + Questions.computing(column)) {
                    withClue("$column | $question") {
                        val scans = Plans.scans(checkNotNull(service.ask(question).plan)).filter { it.table == salary }
                        scans.shouldNotBeEmpty()
                        for (scan in scans) {
                            val value = checkNotNull(scan.shown(column)).literal
                            value.isNull shouldBe true
                            value.type shouldBe type
                        }
                    }
                }
            }
        }

        "a value goes out as the rule writes it" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount", "\"***\"", "text")))
            val plan = checkNotNull(service.ask(Questions.ofText("select id, amount from finance.salary")).plan)
            val value = checkNotNull(Plans.scans(plan).single().shown("amount")).literal
            value.stringValue shouldBe "***"
            value.type shouldBe "text"
        }

        "no question gets the word that a place was not masked" {
            for (rules in Rules.onTheTable + Rules.onTheEntity) {
                val questions = if (rules in Rules.onTheTable) overTheTable else Questions.onEntities
                for (question in questions) {
                    withClue("$rules | $question") {
                        rules.answer(question).codes shouldNotContain "mask_skipped_bare_column_ref"
                    }
                }
            }
        }

        // Translate names every column at a scan. A plan that does not was made by hand.
        "a scan that does not name its columns is refused under a mask" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            val bare = Questions.tableScan(salary)
            val answers =
                listOf(bare, Questions.project(bare, Questions.named("x", Questions.column("amount")))).map {
                    service.check(it)
                }
            for (answer in answers) {
                answer.hasPlan() shouldBe false
                answer.messagesList.map { it.code } shouldContain "plan_part_unknown"
            }
            service.check(bare, KEEPER).plan shouldBe bare
        }

        "a scan that names a part of its columns gives this part and no more" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            val some = Questions.tableScan(salary, "id" to "id", "person" to "person")
            val answer = service.check(some)
            answer.messagesList.shouldBeEmpty()
            answer.plan.project.expressionsList
                .map { it.alias } shouldBe listOf("id", "person")
            answer.plan.project.input shouldBe some
        }

        "on tables a mark in the caller's plan is taken off before anything reads it" {
            val scan =
                Questions.tableScan(salary, "id" to "id", "person" to "person", "amount" to "amount")
            val x = Questions.named("x", Questions.column("amount"))
            val marked = Questions.project(scan, x, mark = SmallShop.badgeEntity)
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            for (plan in listOf(marked, Questions.union(marked, marked))) {
                val checked = service.check(plan)
                checked.messagesList.shouldBeEmpty()
                Plans.marks(checked.plan).shouldBeEmpty()
                Plans.scans(checked.plan).filterNot { it.masks("amount") }.shouldBeEmpty()
            }
            // The rows of a rule and a closed table do not hang on the mark either.
            val deny = SmallShop.validateWith(Rules.rule(salary, Rules.deny("amount")))
            deny.check(marked).messagesList.map { it.code } shouldContain "column_denied"
        }

        "the mark of translate stays in the plan on entities, and the plan that runs has none" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            for (question in Questions.onStacked) {
                withClue(question) {
                    val answer = service.ask(question)
                    val (onEntities, onTables) = answer.taken
                    Plans.marks(onEntities) shouldBe listOf(SmallShop.payView)
                    Plans.marks(onTables).shouldBeEmpty()
                }
            }
        }

        "a rule on an entity stops where another entity is put in over a stored query, one on the table does not" {
            val onStaffPay = SmallShop.validateWith(Rules.rule(SmallShop.staffPay, Rules.mask("wage")))
            val onSalary = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            for (question in Questions.onStacked) {
                withClue(question) {
                    val open = Plans.scans(checkNotNull(onStaffPay.ask(question).plan)).single()
                    open.masks("amount") shouldBe false
                    val closed = Plans.scans(checkNotNull(onSalary.ask(question).plan)).single()
                    closed.masks("amount") shouldBe true
                }
            }
        }

        "a rule on the entity over a stored query masks right above the part that is put in" {
            for (question in Questions.onStacked) {
                withClue(question) {
                    val (onEntities) = Rules.onTheStackedEntity.answer(question).taken
                    val masks =
                        Plans.nodes(onEntities).filter {
                            it.hasProject() &&
                                it.project.input.let { below ->
                                    below.hasProject() && below.project.hasExpandedFrom()
                                }
                        }
                    masks.isEmpty() shouldBe false
                    for (mask in masks) {
                        val pay = mask.project.expressionsList.single { it.alias == "pay" }
                        pay.expression.hasLiteral() shouldBe true
                    }
                }
            }
        }

        "without a column rule for the caller or the table a plan stays the same, byte for byte" {
            fun same(
                plans: List<PlanNode>,
                others: List<PlanNode>,
            ) = plans.map { it.toByteString() } == others.map { it.toByteString() }

            val columnRule = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            val onAnother = SmallShop.validateWith(Rules.rule(SmallShop.paper.name, Rules.mask("label", null)))
            val moved =
                (overTheTable - Questions.marked.toSet() - Questions.markedOnEntities.toSet()).flatMap { question ->
                    listOf("exempt" to columnRule.ask(question, KEEPER), "another table" to onAnother.ask(question))
                        .filterNot { (why, _) -> why == "another table" && "paper" in question.source }
                        .filterNot { (_, answer) -> answer.plan != null && same(answer.given, answer.taken) }
                        .map { (why, _) -> "$why | $question" }
                }
            moved.shouldBeEmpty()
        }

        "a join that needs its condition keeps the word on it, and gets the condition from the foreign key" {
            val service = SmallShop.validateWith(Rules.rule(SmallShop.staffPay, Rules.mask("wage")))
            val answer = service.ask(Questions.byForeignKey(bare = true))
            val (onEntities, onTables) = answer.taken

            fun joins(plan: PlanNode) = Plans.nodes(plan).filter { it.hasJoin() }.map { it.join }
            joins(onEntities).single().conditionRequired shouldBe true
            joins(onTables).single().hasCondition() shouldBe true
        }

        // The key is masked on the entities, before the foreign key can give the condition on it.
        "over a masked key a foreign key gives no condition: a bare join is refused, a comma stays a product" {
            val bare = Rules.onTheEntitysKey.answer(Questions.byForeignKey(bare = true))
            bare.plan shouldBe null
            bare.codes shouldContain "join_unconditioned"
            val comma = Questions.byForeignKey(bare = false)
            wrongs(Rules.onTheEntitysKey, listOf(comma)).shouldBeEmpty()
            Rules.onTheEntitysKey
                .answer(comma)
                .codes
                .filter { it.startsWith("JOIN_") }
                .shouldNotBeEmpty()
        }

        "a group by a masked column, as each dialect says it" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            val question = Questions.ofText("select amount, count(*) as n from finance.salary group by amount")
            val answer = service.ask(question)
            // PostgreSQL would read a number here as the place of a column.
            answer.sql(SqlDialect.POSTGRESQL).contains(Regex("GROUP BY\\s+-77")) shouldBe false
            answer.sql(SqlDialect.POSTGRESQL) shouldContain SmallShop.MASK
        }
    })
