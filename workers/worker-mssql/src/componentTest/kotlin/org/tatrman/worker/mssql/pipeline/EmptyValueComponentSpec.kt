// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.mssql.pipeline

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.toList
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.pojo.ArrowType
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.Value
import org.tatrman.testkit.CiOnly
import org.tatrman.testkit.containers.Containers
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import org.tatrman.worker.mssql.client.TranslatorClient
import org.tatrman.worker.mssql.connection.ConnectionConfig
import org.tatrman.worker.mssql.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ResultBatch
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.math.MathContext
import java.sql.DriverManager
import java.time.LocalDate

/**
 * Questions with one parameter on a real SQL Server, in the words that the translator writes for it. Each is asked with
 * an empty value without a type, with an empty one of a declared type, and with a value. What they find is written by
 * hand from the two rows below. Where SQL Server's own rules make it another answer than PostgreSQL's, the case says so.
 */
@Tags("component")
@EnabledIf(CiOnly::class)
class EmptyValueComponentSpec :
    StringSpec({
        val server = Containers.mssql()
        lateinit var pool: ConnectionPoolManager

        beforeSpec {
            server.start()
            val url =
                "jdbc:sqlserver://${server.host}:${server.firstMappedPort};databaseName=master;" +
                    "encrypt=false;trustServerCertificate=true"
            DriverManager.getConnection(url, server.username, server.password).use { c ->
                c.createStatement().use {
                    it.execute(
                        "CREATE TABLE dbo.item (id int, name varchar(20), qty int, big bigint, amt decimal(24, 4), " +
                            "price float, paid money, tip smallmoney, ok bit, sold_on date, sold_at datetime2(0), " +
                            "stamped datetime)",
                    )
                    it.execute(
                        "INSERT INTO dbo.item VALUES " +
                            "(1, 'ab', 3, 3000000000, 0.1, 1.5, 12.3456, 12.3456, 1, " +
                            "'2026-09-18', '2026-09-18T10:30:00', '2026-09-18T10:30:00'), " +
                            "(2, 'cd', 4, 4, 12345678901234567890.1234, 1234.5678, 0.5, 0.5, 0, " +
                            "'2026-12-01', '2026-12-01T00:00:00', '2026-12-01T00:00:00')",
                    )
                }
            }
            pool =
                ConnectionPoolManager(
                    mapOf("shop" to ConnectionConfig("shop", url, server.username, server.password, "master")),
                )
        }
        afterSpec {
            pool.close()
            server.stop()
        }

        /** What the worker answers to [sql] with [value] for `{p}`, in a few words. */
        suspend fun ask(
            sql: String,
            declared: String,
            sentAs: String,
            value: Value,
        ): String {
            val binding =
                ParameterBinding
                    .newBuilder()
                    .setName("p")
                    .setType(sentAs)
                    .setValue(value)
                    .build()
            val translator =
                object : TranslatorClient {
                    override suspend fun probe() = Unit

                    override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                        translated(sql, declared, binding)
                }
            val request =
                ExecuteRequest
                    .newBuilder()
                    .setPlan(PlanNode.newBuilder().setTableScan(TableScanNode.getDefaultInstance()))
                    .setConnectionId("shop")
                    .build()
            val limits = ExecutePipeline.ExecutionLimits(100, 1_000, 30, 60, 1_048_576)
            return told(ExecutePipeline(pool, translator, limits).execute(request).toList())
        }

        questions().forEach { question ->
            question.name {
                val answers =
                    listOf(
                        "empty, without a type" to ask(question.sql, "", question.named, EMPTY),
                        "empty, a declared ${question.declared}" to
                            ask(question.sql, question.declared, question.declared, EMPTY),
                        "a value" to ask(question.sql, question.declared, question.declared, question.value),
                    )
                assertSoftly {
                    answers.zip(question.answers).forEach { (answer, expected) ->
                        withClue("${question.sql} · ${answer.first}") {
                            if (expected.startsWith(REFUSED)) {
                                answer.second shouldContain REFUSED
                                answer.second shouldContain expected.removePrefix(REFUSED)
                            } else {
                                answer.second shouldBe expected
                            }
                        }
                    }
                }
            }
        }
    })

private const val REFUSED = "refused: "

private val EMPTY: Value = Value.newBuilder().setIsNull(true).build()

private fun whole(value: Long): Value = Value.newBuilder().setIntValue(value).build()

private fun number(value: Double): Value = Value.newBuilder().setFloatValue(value).build()

private fun text(value: String): Value = Value.newBuilder().setStringValue(value).build()

private fun time(value: String): Value = Value.newBuilder().setDatetimeValue(value).build()

/**
 * One question, and the three answers to it.
 *
 * [named] is the type that `query` gives to an empty value that came without one (its `ParameterCheck`), and [declared]
 * is the one that `query-mcp` sends for a type that the caller declares, or for a value.
 */
private class Question(
    val name: String,
    val sql: String,
    val named: String,
    val declared: String,
    val value: Value,
    withoutType: String,
    withType: String,
    withValue: String,
) {
    val answers = listOf(withoutType, withType, withValue)
}

/** A column, a [value] that stands in its first row alone, and what the questions make of it. */
private class Column(
    val name: String,
    val named: String,
    val declared: String,
    val value: Value,
    val own: String,
    val withoutTheValue: String,
    /** Beside an empty value of the declared type. SQL Server gives both the type that goes before the other. */
    val besideDeclared: String,
    val theValueTwice: String,
    /** What SQL Server writes when it makes a text of the column. */
    val asText: String,
    /** Beside an empty value without a type: the column as it is, for the value goes as a text, which gives way. */
    val besideNamed: String = own,
)

// A float and an exact number make a float in SQL Server, and a `datetime2` goes before a `date` and a `datetime`. So a
// declared and empty one changes the type of the column, and an exact number of more than 15 digits is cut. An empty
// whole number is always a `bigint`.
private val columns =
    listOf(
        Column(
            name = "qty",
            named = "int",
            declared = "int",
            value = whole(3),
            own = "int32 3, 4",
            withoutTheValue = "int32 null, 4",
            besideDeclared = "int64 3, 4",
            theValueTwice = "int64 3, 3",
            asText = "text 3, 4",
            besideNamed = "int64 3, 4",
        ),
        Column(
            name = "big",
            named = "int",
            declared = "int",
            value = whole(3_000_000_000),
            own = "int64 3000000000, 4",
            withoutTheValue = "int64 null, 4",
            besideDeclared = "int64 3000000000, 4",
            theValueTwice = "int64 3000000000, 3000000000",
            asText = "text 3000000000, 4",
        ),
        Column(
            name = "amt",
            named = "decimal",
            declared = "float",
            value = number(0.1),
            own = "decimal(24,4) 0.1, 12345678901234567890.1234",
            withoutTheValue = "decimal(24,4) null, 12345678901234567890.1234",
            besideDeclared = "float 0.1, 12345678901200000000",
            theValueTwice = "float 0.1, 0.1",
            asText = "text 0.1000, 12345678901234567890.1234",
        ),
        // A float as a text has six digits on SQL Server. PostgreSQL writes 1234.5678.
        Column(
            name = "price",
            named = "decimal",
            declared = "float",
            value = number(1.5),
            own = "float 1.5, 1234.5678",
            withoutTheValue = "float null, 1234.5678",
            besideDeclared = "float 1.5, 1234.5678",
            theValueTwice = "float 1.5, 1.5",
            asText = "text 1.5, 1234.57",
        ),
        // Money as a text has two digits behind the point on SQL Server, of the four that it holds.
        Column(
            name = "paid",
            named = "decimal",
            declared = "float",
            value = number(12.3456),
            own = "decimal(19,4) 12.3456, 0.5",
            withoutTheValue = "decimal(19,4) null, 0.5",
            besideDeclared = "float 12.3456, 0.5",
            theValueTwice = "float 12.3456, 12.3456",
            asText = "text 12.35, 0.50",
        ),
        Column(
            name = "tip",
            named = "decimal",
            declared = "float",
            value = number(12.3456),
            own = "decimal(10,4) 12.3456, 0.5",
            withoutTheValue = "decimal(10,4) null, 0.5",
            besideDeclared = "float 12.3456, 0.5",
            theValueTwice = "float 12.3456, 12.3456",
            asText = "text 12.35, 0.50",
        ),
        // A bit as a text is 1 or 0 on SQL Server. PostgreSQL writes true or false.
        Column(
            name = "ok",
            named = "bool",
            declared = "bool",
            value = Value.newBuilder().setBoolValue(true).build(),
            own = "bool true, false",
            withoutTheValue = "bool null, false",
            besideDeclared = "bool true, false",
            theValueTwice = "bool true, true",
            asText = "text 1, 0",
        ),
        Column(
            name = "name",
            named = "text",
            declared = "text",
            value = text("AB"),
            own = "text ab, cd",
            withoutTheValue = "text null, cd",
            besideDeclared = "text ab, cd",
            theValueTwice = "text AB, AB",
            asText = "text ab, cd",
        ),
        Column(
            name = "sold_on",
            named = "timestamp",
            declared = "datetime",
            value = time("2026-09-18"),
            own = "date 2026-09-18, 2026-12-01",
            withoutTheValue = "date null, 2026-12-01",
            besideDeclared = "timestamp 2026-09-18T00:00, 2026-12-01T00:00",
            theValueTwice = "timestamp 2026-09-18T00:00, 2026-09-18T00:00",
            asText = "text 2026-09-18, 2026-12-01",
        ),
        Column(
            name = "sold_at",
            named = "timestamp",
            declared = "datetime",
            value = time("2026-09-18T10:30:00"),
            own = "timestamp 2026-09-18T10:30, 2026-12-01T00:00",
            withoutTheValue = "timestamp null, 2026-12-01T00:00",
            besideDeclared = "timestamp 2026-09-18T10:30, 2026-12-01T00:00",
            theValueTwice = "timestamp 2026-09-18T10:30, 2026-09-18T10:30",
            asText = "text 2026-09-18 10:30:00, 2026-12-01 00:00:00",
        ),
        // A `datetime` as a text is in English words on SQL Server, without its seconds.
        Column(
            name = "stamped",
            named = "timestamp",
            declared = "datetime",
            value = time("2026-09-18T10:30:00"),
            own = "timestamp 2026-09-18T10:30, 2026-12-01T00:00",
            withoutTheValue = "timestamp null, 2026-12-01T00:00",
            besideDeclared = "timestamp 2026-09-18T10:30, 2026-12-01T00:00",
            theValueTwice = "timestamp 2026-09-18T10:30, 2026-09-18T10:30",
            asText = "text Sep 18 2026 10:30AM, Dec  1 2026 12:00AM",
        ),
    )

private fun questions(): List<Question> = columns.flatMap(::besideAColumn) + inOtherPlaces

private fun besideAColumn(column: Column): List<Question> {
    val c = column.name

    fun question(
        name: String,
        sql: String,
        withoutType: String,
        withType: String,
        withValue: String,
        named: String = column.named,
    ) = Question("$c: $name", sql, named, column.declared, column.value, withoutType, withType, withValue)

    return listOf(
        question(
            "an optional filter",
            "SELECT id FROM item WHERE {p} IS NULL OR $c = {p}",
            "1, 2",
            "1, 2",
            "1",
        ),
        question("a filter", "SELECT id FROM item WHERE $c = {p}", "", "", "1"),
        question(
            "NULLIF",
            "SELECT id, NULLIF($c, {p}) AS r FROM item",
            column.own,
            column.own,
            column.withoutTheValue,
        ),
        question(
            "CASE",
            "SELECT id, CASE WHEN {p} IS NOT NULL THEN {p} ELSE $c END AS r FROM item",
            column.besideNamed,
            column.besideDeclared,
            column.theValueTwice,
        ),
        // Without a declared type the plan names none here, and the translator makes a text of the column.
        question(
            "COALESCE",
            "SELECT id, COALESCE({p}, $c) AS r FROM item",
            column.asText,
            column.besideDeclared,
            column.theValueTwice,
            named = "",
        ),
    )
}

private val inOtherPlaces =
    listOf(
        Question(
            "a sine of CASE",
            "SELECT id, SIN(CASE WHEN {p} IS NOT NULL THEN {p} ELSE price END) AS r FROM item",
            "decimal",
            "float",
            number(1.5),
            "float 0.997494986604, 0.0780334492",
            "float 0.997494986604, 0.0780334492",
            "float 0.997494986604, 0.997494986604",
        ),
        Question(
            "a square root of CASE",
            "SELECT id, SQRT(CASE WHEN {p} IS NOT NULL THEN {p} ELSE price END) AS r FROM item",
            "decimal",
            "float",
            number(2.25),
            "float 1.22474487139, 35.1364170057",
            "float 1.22474487139, 35.1364170057",
            "float 1.5, 1.5",
        ),
        Question(
            "a product",
            "SELECT id, price * {p} AS r FROM item",
            "decimal",
            "float",
            number(2.0),
            "float null, null",
            "float null, null",
            "float 3, 2469.1356",
        ),
        Question(
            "a sum of two whole numbers",
            "SELECT id, qty + {p} AS r FROM item",
            "int",
            "int",
            whole(10),
            "int64 null, null",
            "int64 null, null",
            "int64 13, 14",
        ),
        Question(
            "a difference with COALESCE",
            "SELECT id, amt - COALESCE({p}, 0) AS r FROM item",
            "",
            "float",
            number(0.5),
            "decimal(38,18) 0.1, 12345678901234567890.1234",
            "float 0.1, 12345678901200000000",
            "float -0.4, 12345678901200000000",
        ),
        // The text of the amount becomes a number with 19 digits behind the point, which leaves room for 19 before it.
        Question(
            "a total with COALESCE over an amount of 20 digits",
            "SELECT 1 AS id, SUM(COALESCE({p}, amt)) AS r FROM item",
            "",
            "float",
            number(1.5),
            "${REFUSED}data type numeric",
            "float 12345678901200000000",
            "float 3",
        ),
        Question(
            "a total with COALESCE over a small amount",
            "SELECT 1 AS id, SUM(COALESCE({p}, amt)) AS r FROM item WHERE id = 1",
            "",
            "float",
            number(1.5),
            "decimal(38,19) 0.1",
            "float 0.1",
            "float 1.5",
        ),
        // 12.8456 is right. Without a declared type the money goes through a text, and that has two digits.
        Question(
            "a total with COALESCE over money",
            "SELECT 1 AS id, SUM(COALESCE({p}, paid)) AS r FROM item",
            "",
            "float",
            number(1.5),
            "decimal(38,19) 12.85",
            "float 12.8456",
            "float 3",
        ),
        Question(
            "a list",
            "SELECT id FROM item WHERE qty IN ({p}, 3)",
            "int",
            "int",
            whole(4),
            "1",
            "1",
            "1, 2",
        ),
        // The plan names no type for two kinds of number. PostgreSQL refuses the text that is sent then.
        Question(
            "one parameter beside two kinds of number",
            "SELECT id FROM item WHERE qty = {p} OR amt = {p}",
            "",
            "int",
            whole(4),
            "",
            "",
            "2",
        ),
        Question(
            "a greater number",
            "SELECT id FROM item WHERE qty > {p}",
            "int",
            "int",
            whole(3),
            "",
            "",
            "2",
        ),
        Question(
            "a range",
            "SELECT id FROM item WHERE amt BETWEEN {p} AND {p}",
            "decimal",
            "float",
            number(0.1),
            "",
            "",
            "1",
        ),
        // `B` finds `ab`: SQL Server's usual collation makes no difference between small and capital letters.
        Question(
            "an optional part of a text",
            "SELECT id FROM item WHERE {p} IS NULL OR name LIKE '%' || {p} || '%'",
            "",
            "text",
            text("B"),
            "1, 2",
            "1, 2",
            "1",
        ),
        // CONCAT takes an empty value for a text without letters, so `%%` is left. PostgreSQL finds no row.
        Question(
            "a part of a text",
            "SELECT id FROM item WHERE name LIKE '%' || {p} || '%'",
            "",
            "text",
            text("b"),
            "1, 2",
            "1, 2",
            "1",
        ),
        Question(
            "a rounded parameter",
            "SELECT id, ROUND({p}, 1) AS r FROM item",
            "",
            "float",
            number(1.25),
            "decimal(38,19) null, null",
            "float null, null",
            "float 1.3, 1.3",
        ),
        Question(
            "a sine of the parameter",
            "SELECT id, SIN({p}) AS r FROM item",
            "",
            "float",
            number(1.5),
            "float null, null",
            "float null, null",
            "float 0.997494986604, 0.997494986604",
        ),
        // SQL Server calls it ATN2, and the translator does not know that.
        Question(
            "an angle",
            "SELECT id, ATAN2(price, {p}) AS r FROM item",
            "",
            "float",
            number(1.5),
            "${REFUSED}ATAN2",
            "${REFUSED}ATAN2",
            "${REFUSED}ATAN2",
        ),
        // SQL Server takes the date for its midnight. For PostgreSQL the value becomes a date, and the row is found.
        Question(
            "a date beside a value with a time",
            "SELECT id FROM item WHERE sold_on = {p}",
            "timestamp",
            "datetime",
            time("2026-09-18T10:30:00"),
            "",
            "",
            "",
        ),
        Question(
            "a time beside a value without one",
            "SELECT id FROM item WHERE sold_at >= {p}",
            "timestamp",
            "datetime",
            time("2026-12-01"),
            "",
            "",
            "2",
        ),
    )

/** What the translator of this build writes for SQL Server, as `translate` would answer. */
private fun translated(
    sql: String,
    declared: String,
    binding: ParameterBinding,
): UnparseResponse {
    val types =
        mapOf(
            SurfaceType.INT to listOf("id", "qty", "big"),
            SurfaceType.FLOAT to listOf("amt", "price", "paid", "tip"),
            SurfaceType.BOOL to listOf("ok"),
            SurfaceType.TEXT to listOf("name"),
            SurfaceType.DATETIME to listOf("sold_on", "sold_at", "stamped"),
        )
    val item =
        QualifiedName
            .newBuilder()
            .setSchemaCode(SchemaCode.DB)
            .setNamespace("dbo")
            .setName("item")
            .build()
    val columns = types.flatMap { (type, names) -> names.map { ModelColumn(it, type) } }
    val translator = Translator(InMemoryModelHandle(tables = listOf(ModelTable(item, columns))))
    val read =
        translator.parseToRelNode(
            sql,
            Language.SQL,
            sourceSchema = SchemaCode.DB,
            parameters = listOf(SqlParam("p", declared, null)),
        )
    val written =
        translator.unparseFromRelNode(
            (read as? ParseResult.Success ?: error("$sql: $read")).plan,
            Language.SQL,
            SqlDialect.MSSQL,
            optimize = true,
            parameters = listOf(binding),
        ) as? UnparseResult.Success ?: error("$sql is not written")
    return UnparseResponse
        .newBuilder()
        .setOutput(written.output)
        .setContext(PipelineContext.newBuilder().addAllParameters(written.parameters))
        .build()
}

/**
 * The rows by their `id`: the ids alone, or the type of `r` and its values. A number has no zeros at its end, and a
 * float has twelve digits.
 */
private fun told(batches: List<ResultBatch>): String {
    batches.flatMap { it.messagesList }.firstOrNull()?.let { return "$REFUSED${it.code}: ${it.humanMessage}" }
    var type: ArrowType? = null
    val rows = mutableListOf<Pair<Int, Any?>>()
    RootAllocator().use { allocator ->
        batches.filter { !it.arrowIpc.isEmpty }.forEach { batch ->
            ArrowStreamReader(ByteArrayInputStream(batch.arrowIpc.toByteArray()), allocator).use { reader ->
                reader.loadNextBatch()
                val root = reader.vectorSchemaRoot
                val r = root.schema.fields.firstOrNull { it.name == "r" }
                type = r?.type
                (0 until root.rowCount).forEach { row ->
                    rows += root.getVector("id").getObject(row) as Int to r?.let { root.getVector("r").getObject(row) }
                }
            }
        }
    }
    rows.sortBy { it.first }
    val of = type ?: return rows.joinToString { it.first.toString() }
    return of.told() + " " + rows.joinToString { of.told(it.second) }
}

private fun ArrowType.told(): String =
    when (this) {
        is ArrowType.Int -> "int$bitWidth"
        is ArrowType.Decimal -> "decimal($precision,$scale)"
        is ArrowType.FloatingPoint -> "float"
        is ArrowType.Bool -> "bool"
        is ArrowType.Utf8 -> "text"
        is ArrowType.Date -> "date"
        is ArrowType.Timestamp -> "timestamp"
        else -> toString()
    }

private fun ArrowType.told(value: Any?): String =
    when (value) {
        is Int if this is ArrowType.Date -> LocalDate.ofEpochDay(value.toLong()).toString()
        is BigDecimal -> value.stripTrailingZeros().toPlainString()
        is Double -> BigDecimal(value, MathContext(12)).stripTrailingZeros().toPlainString()
        else -> value.toString()
    }
