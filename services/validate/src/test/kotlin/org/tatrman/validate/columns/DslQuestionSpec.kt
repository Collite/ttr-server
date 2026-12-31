// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translator.codec.dfdsl.DfDslCodec
import org.tatrman.translator.codec.transdsl.TransDslCodec
import org.tatrman.validate.columns.SmallShop.KEEPER
import org.tatrman.validate.columns.SmallShop.ask

/**
 * A question in TransDSL or in the DataFrame DSL goes through the same steps as one in SQL. The grids of
 * [ColumnRulePlanSpec] have these languages too; here is what is theirs alone.
 */
class DslQuestionSpec :
    StringSpec({
        val salary = SmallShop.salary.name
        val free = SmallShop.validateWith()

        fun joins(plan: PlanNode) = Plans.nodes(plan).filter { it.hasJoin() }.map { it.join }

        "its plan names the columns of each table and entity that it reads" {
            val questions =
                DslQuestions.twinsOnTables + DslQuestions.twinsOnEntities + DslQuestions.twinsOnStacked +
                    DslQuestions.twinsOnFiltered + DslQuestions.twinsOnTheKey + DslQuestions.twinsWithoutTheAmount
            for ((question) in questions) {
                withClue(question) {
                    val plan = SmallShop.parsed(question).plan
                    val named =
                        Plans.nodes(plan).mapNotNull {
                            when {
                                it.hasTableScan() -> it.tableScan.outputColumnsList
                                it.hasScan() -> it.scan.outputColumnsList
                                else -> null
                            }
                        }
                    named.shouldNotBeEmpty()
                    named.filter { it.isEmpty() }.shouldBeEmpty()
                }
            }
        }

        "a rule on a table holds in a question that is stated on entities and names the table" {
            val service = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            for (question in DslQuestions.columnsOf(salary, SchemaCode.ER, "id", "amount")) {
                withClue(question) {
                    val scan = Plans.scans(checkNotNull(service.ask(question).plan)).single()
                    scan.table shouldBe salary
                    scan.masks("amount") shouldBe true
                }
            }
        }

        // The mark is translate's own to set.
        "a mark that the caller writes changes nothing" {
            for (rules in Rules.onTheEntity) {
                val service = SmallShop.validateWith(*rules.policies.toTypedArray())
                for ((marked, clean) in DslQuestions.markedOnEntities) {
                    withClue("$rules | $marked") {
                        ("expandedFrom" in marked.source) shouldBe true
                        ("expandedFrom" in clean.source) shouldBe false
                        val answer = service.ask(marked)
                        answer.plan shouldBe checkNotNull(service.ask(clean).plan)
                        // Translate itself has taken it off.
                        SmallShop.parsed(marked).plan shouldBe SmallShop.parsed(clean).plan
                        val scans = Plans.scans(checkNotNull(answer.plan)).filter { it.table == salary }
                        scans.shouldNotBeEmpty()
                        scans.filterNot { it.masks("amount", narrows = "amount" in rules.rows) }.shouldBeEmpty()
                    }
                }
                val (marked, clean) = DslQuestions.markedInJoin
                withClue("$rules | $marked") {
                    val (answer, other) = service.ask(marked) to service.ask(clean)
                    answer.codes shouldBe other.codes
                    answer.plan shouldBe other.plan
                    val scans =
                        answer.plan
                            ?.let(Plans::scans)
                            .orEmpty()
                            .filter { it.table == salary }
                    scans.filterNot { it.masks("amount", narrows = "amount" in rules.rows) }.shouldBeEmpty()
                }
            }
        }

        "a question on tables that names an entity, or a stored query over one, is refused by its name" {
            val onEntity = SmallShop.validateWith(Rules.rule(SmallShop.staffPay, Rules.mask("wage")))
            for (other in listOf(SmallShop.staffPay, SmallShop.allPayByName)) {
                for (question in DslQuestions.naming(other, "wage")) {
                    for (service in listOf(free, onEntity)) {
                        withClue("$question | ${other.name}") {
                            val answer = service.ask(question)
                            answer.plan shouldBe null
                            answer.codes shouldBe listOf("schema_mixed")
                            answer.given.shouldBeEmpty()
                            val text =
                                SmallShop
                                    .parsed(question)
                                    .messagesList
                                    .single()
                                    .humanMessage
                            text shouldContain "staff_pay"
                            text shouldContain "entities"
                        }
                    }
                }
            }
        }

        "the same question with a table in that place is answered" {
            for (question in DslQuestions.naming(SmallShop.orders.name, "amount")) {
                withClue(question) {
                    val answer = free.ask(question)
                    answer.plan shouldNotBe null
                    answer.codes.filterNot { it.startsWith("JOIN_") }.shouldBeEmpty()
                }
            }
        }

        "a stored query over a table is answered by its name as in SQL, and the rules on the table hold" {
            for (rules in listOf(emptyList<String>(), listOf(Rules.rule(salary, Rules.mask("amount"))))) {
                val service = SmallShop.validateWith(*rules.toTypedArray())
                val inSql = service.ask(Questions.ofText("select id, amount from obj.query.good_pay__filter"))
                for (question in DslQuestions.columnsOf(SmallShop.goodPayByName, SchemaCode.DB, "id", "amount")) {
                    withClue("$question | $rules") {
                        val answer = service.ask(question)
                        answer.sql() shouldBe inSql.sql()
                        val scans = Plans.scans(checkNotNull(answer.plan))
                        scans.map { it.table }.distinct() shouldBe listOf(salary)
                        scans.all { it.masks("amount") } shouldBe rules.isNotEmpty()
                    }
                }
            }
        }

        "a stored query in one of these languages that reads another stored query is refused by the name of that one" {
            val onEntity = SmallShop.validateWith(Rules.rule(SmallShop.staffPay, Rules.mask("wage")))
            for (stored in SmallShop.payInDslByName) {
                for (question in DslQuestions.naming(stored, "wage")) {
                    for (service in listOf(free, onEntity)) {
                        withClue("$question | ${stored.name}") {
                            val answer = service.ask(question)
                            answer.plan shouldBe null
                            answer.codes shouldBe listOf("schema_mixed")
                            val text =
                                SmallShop
                                    .parsed(question)
                                    .messagesList
                                    .single()
                                    .humanMessage
                            text shouldContain "obj.query.all_pay"
                            text shouldContain "in SQL"
                        }
                    }
                }
            }
        }

        "one that reads a table is answered, and the rules on the table hold" {
            val masked = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            for (stored in SmallShop.salaryInDslByName) {
                for (question in DslQuestions.naming(stored, "amount")) {
                    withClue("$question | ${stored.name}") {
                        free.ask(question).plan shouldNotBe null
                        val scans = Plans.scans(checkNotNull(masked.ask(question).plan))
                        scans.filter { it.table == salary }.shouldNotBeEmpty()
                        scans.filterNot { it.masks("amount") }.shouldBeEmpty()
                    }
                }
            }
        }

        "a rule on the rows of an entity holds in a question on one that is made from it" {
            val narrowed = Rules.not("wage", "70001", "int")
            val service = SmallShop.validateWith(Rules.rule(SmallShop.staffPay, narrowed = narrowed))
            val inSql = service.ask(Questions.ofEntities("select id, pay from pay_view"))
            for (question in DslQuestions.columnsOf(SmallShop.payView, SchemaCode.ER, "id", "pay")) {
                withClue(question) {
                    val answer = service.ask(question)
                    Plans
                        .scans(checkNotNull(answer.plan) { answer.codes })
                        .single()
                        .filters.size shouldBe 1
                    answer.sql() shouldBe inSql.sql()
                }
            }
        }

        "an entity that is closed to the caller closes the one that is made from it, in each language" {
            val nobodys = """type = "eq", column = "who", value { kind = "user-attr", attribute = "nobody_has_it" }"""
            val service = SmallShop.validateWith(Rules.rule(SmallShop.staffPay, narrowed = nobodys))
            for (question in DslQuestions.columnsOf(SmallShop.payView, SchemaCode.ER, "id", "pay") +
                Questions.ofEntities("select id, pay from pay_view")) {
                withClue(question) {
                    val refused = service.ask(question)
                    refused.plan shouldBe null
                    refused.codes shouldContain "access_denied"
                    service.ask(question, KEEPER).plan shouldNotBe null
                }
            }
        }

        // As a comma list in SQL gets it. The question's own filter is another one.
        "two tables of a TransDSL question are joined by their one foreign key" {
            val answer = free.ask(DslQuestions.severalTables())
            answer.codes.shouldBeEmpty()
            joins(checkNotNull(answer.plan)).single().hasCondition() shouldBe true
            val inSql = "select label, person from finance.paper, finance.salary where amount > 70001"
            answer.sql() shouldBe free.ask(Questions.ofText(inSql)).sql()
        }

        "without a foreign key they stay a product, with the warning that SQL has for it" {
            val answer = free.ask(DslQuestions.severalTables(without = true))
            answer.codes shouldBe listOf("JOIN_NO_RELATION")
            joins(checkNotNull(answer.plan)).single().hasCondition() shouldBe false
        }

        "a question that reads a workspace keeps its plan" {
            val masked = SmallShop.validateWith(Rules.rule(salary, Rules.mask("amount")))
            for (question in DslQuestions.onWorkspaces + DslQuestions.besideWorkspaces) {
                withClue(question) {
                    val written =
                        if (question.language == Language.TRANSFORMATION_DSL) {
                            TransDslCodec.parseJson(question.source)
                        } else {
                            DfDslCodec.parseJson(question.source)
                        }
                    val answer = SmallShop.parsed(question)
                    answer.messagesList.shouldBeEmpty()
                    answer.plan shouldBe written
                    free.ask(question).plan shouldBe written
                }
            }
            for (question in DslQuestions.onWorkspaces) {
                withClue(question) { masked.ask(question).plan shouldNotBe null }
            }
            // The table beside it names no columns.
            for (question in DslQuestions.besideWorkspaces) {
                withClue(question) { masked.ask(question).codes shouldContain "plan_part_unknown" }
            }
        }

        "a name that the model does not have is refused before validate" {
            val unknown =
                listOf(
                    SmallShop.name(SchemaCode.DB, "finance", "nothing") to "id",
                    salary to "nothing",
                    SmallShop.name(SchemaCode.ER, "entity", "nothing") to "id",
                    SmallShop.staffPay to "nothing",
                )
            for ((source, column) in unknown) {
                for (question in DslQuestions.columnsOf(source, source.schemaCode, column)) {
                    withClue("$question | ${source.name}.$column") {
                        val answer = free.ask(question)
                        answer.codes shouldBe listOf("rel_node_schema_resolution_failed")
                        answer.given.shouldBeEmpty()
                    }
                }
            }
        }
    })
