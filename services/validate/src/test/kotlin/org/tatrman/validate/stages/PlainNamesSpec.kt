// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.stages

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.JoinNode
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.OverExpression
import org.tatrman.plan.v1.OverOrderKey
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.ScanNode
import org.tatrman.plan.v1.SubqueryExpression
import org.tatrman.plan.v1.TableHint
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.validate.columns.Questions
import org.tatrman.validate.columns.Rules
import org.tatrman.validate.columns.SmallShop
import org.tatrman.validate.columns.SmallShop.ask
import org.tatrman.validate.columns.SmallShop.check
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidationOptions

/** A collation, a type of CONVERT and a table hint have to be plain names, in a question and in a plan alike. */
class PlainNamesSpec :
    StringSpec({
        val service = SmallShop.validateWith(Rules.rule(SmallShop.salary.name))
        val orders = Questions.tableScan(SmallShop.orders.name)

        fun text(value: String): Expression =
            Expression
                .newBuilder()
                .setLiteral(Literal.newBuilder().setStringValue(value).setType("text"))
                .setResultType("text")
                .build()

        fun call(
            operation: String,
            vararg operands: Expression,
        ): Expression =
            Expression
                .newBuilder()
                .setFunction(FunctionCall.newBuilder().setOperation(operation).addAllOperands(operands.toList()))
                .setResultType("text")
                .build()

        val note = Questions.column("note")

        fun collated(name: Expression) = call("collate", note, name)

        fun converted(type: Expression) = call("convert", type, note)

        fun of(expression: Expression): PlanNode = Questions.project(orders, Questions.named("x", expression))

        fun hint(
            name: String,
            vararg options: String,
        ): TableHint =
            TableHint
                .newBuilder()
                .setName(name)
                .addAllOptions(options.toList())
                .build()

        fun hinted(hint: TableHint): PlanNode = orders.toBuilder().apply { tableScanBuilder.addHints(hint) }.build()

        fun refused(
            plan: PlanNode,
            what: String,
        ) = withClue(what) {
            val answer = service.check(plan)
            answer.hasPlan() shouldBe false
            answer.messagesList.map { it.code } shouldBe listOf(PlainNames.NOT_PLAIN)
        }

        // One of these signs is enough, wherever it stands.
        val signs =
            listOf(" ", "\n", ",", ";", "'", "\"", "[", "]", "(", ")", "-", "/", "*", "=", "@", ".", "\\", "\u0000") +
                listOf("\u00E1", "\u02BC", "\u017F", "\u212A")
        val others = signs.flatMap { listOf("${it}Name", "Na${it}me", "Name$it") } + ""

        "a question with another name is refused, on tables and on entities" {
            val onTables =
                listOf(
                    """select id from shop.orders where note collate "a b" = 'x'""",
                    """select id, try_convert("a b", note) as x from shop.orders""",
                    """select id from shop.orders with (nolock, "a b")""",
                ).map(Questions::ofText)
            val onEntities =
                listOf(
                    """select id from staff_pay where note collate "a b" = 'x'""",
                    """select id, try_convert("a b", note) as x from staff_pay""",
                    """select id from staff_pay with (nolock, "a b")""",
                ).map(Questions::ofEntities)
            for (question in onTables + onEntities) {
                withClue(question) {
                    val answer = service.ask(question)
                    answer.plan shouldBe null
                    answer.codes shouldContain PlainNames.NOT_PLAIN
                    // It is refused at the first plan that validate is given.
                    answer.given.size shouldBe 1
                }
            }
        }

        "a plan with another name is refused, whatever signs it has" {
            for (name in others) {
                refused(of(collated(text(name))), "collation <$name>")
                refused(of(converted(text(name))), "type <$name>")
                refused(hinted(hint(name)), "hint <$name>")
            }
            val types = listOf("VARCHAR(10", "VARCHAR 10)", "VARCHAR()", "VARCHAR(x)", "DECIMAL(1, 2, 3)", "dbo.Name")
            for (type in types) {
                refused(of(converted(text(type))), "type <$type>")
            }
            val hints = listOf("OWN_HINT", "NOLOCK(1)", "NOLOCK x", "NOLOCK /* x */", "INDEX", "INDEX()", "INDEX([x)")
            for (name in hints) {
                refused(hinted(hint(name)), "hint <$name>")
            }
            for (option in listOf("", "a b", "'a'", "[a", "[a]b]", "[]", "[a\nb]")) {
                refused(hinted(hint("INDEX", option)), "hint INDEX with <$option>")
            }
        }

        "the names of the table" {
            val names = namesOfTheTable()
            names.groupingBy { it.kind }.eachCount().keys shouldBe setOf("collation", "type", "hint")
            for ((kind, where, name) in names) {
                val plan =
                    when (kind) {
                        "collation" -> of(collated(text(name)))
                        "type" -> of(converted(text(name)))
                        else -> hinted(hint(name))
                    }
                if (where == "yes") {
                    withClue("$kind <$name>") { service.check(plan).hasPlan() shouldBe true }
                } else {
                    refused(plan, "$kind <$name>")
                }
            }
        }

        "the name of a function counts in capitals and in small letters alike" {
            for (operation in listOf("COLLATE", "Collate")) refused(of(call(operation, note, text("a b"))), operation)
            for (operation in listOf("CONVERT", "TRY_CONVERT", "try_convert", "Try_Convert")) {
                refused(of(call(operation, text("a b"), note)), operation)
            }
        }

        "a name that is no text is refused" {
            val literals =
                listOf(
                    Literal.newBuilder().setIntValue(1).setType("int"),
                    Literal.newBuilder().setIsNull(true).setType("text"),
                    Literal.newBuilder().setIsNull(true).setStringValue("Name"),
                ).map { Expression.newBuilder().setLiteral(it).build() }
            for (other in literals + note + call("upper", text("Name"))) {
                refused(of(collated(other)), "collation: $other")
                refused(of(converted(other)), "type: $other")
            }
            refused(of(call("collate", note)), "no collation")
            refused(of(call("convert")), "no type")
        }

        "the style of CONVERT is a written number, and nothing comes after it" {
            fun literal(change: Literal.Builder.() -> Unit): Expression =
                Expression.newBuilder().setLiteral(Literal.newBuilder().apply(change)).build()

            val type = text("VARCHAR(10)")
            val number = literal { setIntValue(120).setType("int") }
            for (operation in listOf("convert", "try_convert")) {
                withClue(operation) { service.check(of(call(operation, type, note, number))).hasPlan() shouldBe true }
                val others =
                    listOf(
                        text("120"),
                        note,
                        call("upper", text("120")),
                        literal { setIsNull(true).setType("int") },
                        literal { setIntValue(-1).setType("int") },
                        literal { setFloatValue(1.0).setType("float") },
                    )
                for (other in others) refused(of(call(operation, type, note, other)), "$operation with $other")
                refused(of(call(operation, type)), "$operation without a value")
                refused(of(call(operation, type, note, number, number)), "$operation with one more")
            }
        }

        "it is found in every part of a plan" {
            val name = collated(text("a b"))
            val inner = of(name)
            val subquery =
                Expression
                    .newBuilder()
                    .setSubquery(SubqueryExpression.newBuilder().setSubquery(inner).setKind("scalar"))
                    .build()
            val operand =
                Expression
                    .newBuilder()
                    .setSubquery(
                        SubqueryExpression
                            .newBuilder()
                            .setSubquery(orders)
                            .setKind("in")
                            .addOperands(name),
                    ).build()

            fun over(change: OverExpression.Builder.() -> Unit): Expression =
                Expression.newBuilder().setOver(OverExpression.newBuilder().setAggregate("max").apply(change)).build()

            fun write(change: RowWrite.Builder.() -> Unit): PlanNode =
                PlanNode
                    .newBuilder()
                    .setRowWrites(
                        RowWrites.newBuilder().addRows(
                            RowWrite.newBuilder().setTarget(SmallShop.orders.name).apply(change),
                        ),
                    ).build()

            val places =
                mapOf(
                    "a filter" to
                        PlanNode
                            .newBuilder()
                            .setFilter(FilterNode.newBuilder().setInput(orders).setCondition(name))
                            .build(),
                    "a join" to
                        PlanNode
                            .newBuilder()
                            .setJoin(
                                JoinNode
                                    .newBuilder()
                                    .setLeft(orders)
                                    .setRight(orders)
                                    .setCondition(name),
                            ).build(),
                    "the last branch of a union" to Questions.union(orders, orders, inner),
                    "a call in a call" to of(call("upper", call("lower", name))),
                    "a subquery" to of(subquery),
                    "the operand of a subquery" to of(operand),
                    "the operand of a window" to of(over { addOperands(name) }),
                    "the partition of a window" to of(over { addPartitionKeys(name) }),
                    "the order of a window" to of(over { addOrderKeys(OverOrderKey.newBuilder().setExpr(name)) }),
                    "the condition of a written row" to write { setWhere(name) },
                    "the value of a written row" to
                        write { addValues(ColumnValue.newBuilder().setName("note").setValue(name)) },
                    "the hint of the other kind of scan" to
                        PlanNode
                            .newBuilder()
                            .setScan(ScanNode.newBuilder().setObject(SmallShop.staffPay).addHints(hint("a b")))
                            .build(),
                    "a hint under a projection" to
                        Questions.project(hinted(hint("NOLOCK a b")), Questions.named("x", note)),
                )
            for ((what, plan) in places) refused(plan, what)
        }

        "the options of a request change nothing" {
            val request =
                ValidateRequest
                    .newBuilder()
                    .setPlan(of(collated(text("a b"))))
                    .setContext(PipelineContext.newBuilder().setUserId("ann").addAuthRoles("query-platform-admin"))
                    .setOptions(ValidationOptions.newBuilder().setApplySecurity(false))
                    .build()
            val answer = runBlocking { service.validate(request) }
            answer.hasPlan() shouldBe false
            answer.messagesList.map { it.code } shouldBe listOf(PlainNames.NOT_PLAIN)
        }

        "the refusal says what a name may be, and not the name" {
            val said =
                mapOf(
                    of(collated(text(SAID))) to "The name of a collation can have letters, digits and _ only.",
                    of(converted(text(SAID))) to
                        "The type in CONVERT and TRY_CONVERT has to be one of SQL Server's own, with at most two " +
                        "numbers or MAX in brackets, and the style a written number.",
                    hinted(hint(SAID)) to
                        "A table hint has to be one of SQL Server's own, with names or numbers as options.",
                )
            for ((plan, message) in said) {
                val answer = service.check(plan)
                answer.messagesList.map { it.humanMessage } shouldBe listOf(message)
                answer.toString() shouldNotContain SAID
            }
        }

        "a plain collation goes on as it is written" {
            val names = listOf("Latin1_General_CI_AI", "\"cs_CZ\"", "[Latin1_General_100_CI_AS_SC_UTF8]")
            for (name in names) {
                withClue(name) {
                    val question = "select id from shop.orders where note collate $name = 'x'"
                    val answer = service.ask(Questions.ofText(question))
                    answer.plan.shouldNotBeNull()
                    answer.sql(SqlDialect.MSSQL) shouldContain "COLLATE ${name.trim('"', '[', ']')} = 'x'"
                }
            }
        }

        "a plain type goes on as it is written" {
            val types =
                mapOf(
                    "varchar(10)" to "VARCHAR(10)",
                    "decimal(19, 2)" to "DECIMAL(19, 2)",
                    "nvarchar(max)" to "NVARCHAR(MAX)",
                    "date" to "DATE",
                    "money" to "MONEY",
                    "int" to "INTEGER",
                    "numeric(38, 10)" to "DECIMAL(38, 10)",
                    "float" to "FLOAT",
                    "bit" to "BIT",
                    "nchar(5)" to "NCHAR(5)",
                    "char varying(10)" to "VARCHAR(10)",
                    "binary(8)" to "BINARY(8)",
                    "datetime2(7)" to "DATETIME2(7)",
                    "smalldatetime" to "SMALLDATETIME",
                    "time(3)" to "TIME(3)",
                    "uniqueidentifier" to "UNIQUEIDENTIFIER",
                    "xml" to "xml",
                    "sysname" to "sysname",
                )
            for ((type, written) in types) {
                withClue(type) {
                    val answer = service.ask(Questions.ofText("select try_convert($type, note) as x from shop.orders"))
                    answer.plan.shouldNotBeNull()
                    answer.sql(SqlDialect.MSSQL) shouldContain "TRY_CONVERT($written, "
                }
            }
            val styled = service.ask(Questions.ofText("select convert(varchar(10), note, 120) as x from shop.orders"))
            styled.plan.shouldNotBeNull()
            styled.sql(SqlDialect.MSSQL) shouldContain "CONVERT(VARCHAR(10), [note], 120)"
        }

        "the hints of SQL Server go on as they are written" {
            val hints =
                listOf(
                    "NOLOCK",
                    "NOLOCK, ROWLOCK",
                    "NOLOCK NOWAIT",
                    "INDEX(0)",
                    "INDEX(0, 1), FORCESCAN",
                    "INDEX(IX_A)",
                    "INDEX = [IX_A]",
                    "INDEX =([IX_A])",
                    "INDEX([I,X], [A]]B], [IX_ZÁKAZNÍK])",
                    "FORCESEEK([IX_A] ([A], [B]))",
                    "SPATIAL_WINDOW_MAX_CELLS = 512",
                )
            for (hint in hints) {
                withClue(hint) {
                    val answer = service.ask(Questions.ofText("select id from shop.orders with ($hint)"))
                    answer.plan.shouldNotBeNull()
                    answer.sql(SqlDialect.MSSQL) shouldContain "WITH ($hint)"
                }
            }
        }

        "a very long name is refused, and not by running out of room" {
            val long = "a".repeat(100_000)
            refused(of(collated(text(long))), "collation")
            refused(of(converted(text(long))), "type")
            refused(hinted(hint("INDEX", "[" + "]]".repeat(100_000) + "]")), "hint")
            refused(hinted(hint("INDEX", *Array(100_000) { "0" })), "hint with many options")
            val fits = hinted(hint("INDEX", "[" + "]]".repeat(500) + "]"))
            service.check(fits).messagesList.map { it.code } shouldBe emptyList()
        }
    })

private const val SAID = "what stands in it"

private data class NameOfTheTable(
    val kind: String,
    val where: String,
    val name: String,
)

/** `plain-names.tsv`; its head says how it is written. */
private fun namesOfTheTable(): List<NameOfTheTable> {
    val signs = mapOf("n" to "\n", "t" to "\t", "0" to "\u0000", "s" to " ", "e" to "", "\\" to "\\")
    val file = PlainNamesSpec::class.java.getResource("/plain-names.tsv")!!.readText()
    return file.split("\n").filter { it.isNotEmpty() && !it.startsWith("#") }.map { line ->
        val (kind, where, name) = line.split("\t")
        NameOfTheTable(kind, where, Regex("""\\(.)""").replace(name) { signs.getValue(it.groupValues[1]) })
    }
}
