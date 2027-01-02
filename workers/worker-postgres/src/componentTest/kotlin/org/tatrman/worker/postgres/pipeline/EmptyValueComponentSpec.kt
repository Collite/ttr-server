// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.core.test.Enabled
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.toList
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.Value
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
import org.tatrman.worker.postgres.client.TranslatorClient
import org.tatrman.worker.postgres.connection.ConnectionConfig
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ResultBatch
import java.io.ByteArrayInputStream
import java.sql.DriverManager

/** An empty value of each type, in a filter on a column: a filter for it finds no row, and one that is left out finds all. */
@Tags("component")
class EmptyValueComponentSpec :
    StringSpec({
        val pg = Containers.postgres()
        lateinit var pool: ConnectionPoolManager

        beforeSpec {
            pg.start()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use {
                    it.execute(
                        "CREATE TABLE x (id int, t text, i int, g bigint, n numeric(12, 2), f float8, b boolean, " +
                            "d date, ts timestamp, tz timestamptz)",
                    )
                    it.execute(
                        "INSERT INTO x VALUES (1, '2026-09-18', 1, 1, 1.5, 1.5, true, '2026-09-18', '2026-09-18', " +
                            "'2026-09-18'), (2, '7', 7, 7, 7, 7, false, '2026-12-01', '2026-12-01', '2026-12-01')",
                    )
                }
            }
            pool =
                ConnectionPoolManager(
                    mapOf(
                        "pg" to
                            ConnectionConfig(
                                id = "pg",
                                jdbcUrl = pg.jdbcUrl,
                                username = pg.username,
                                password = pg.password,
                                database = pg.databaseName,
                                readOnly = true,
                            ),
                    ),
                )
        }
        afterSpec {
            pool.close()
            pg.stop()
        }

        /** What the worker answers to [sql], in which every `?` is the same parameter: without a [value] an empty one. */
        suspend fun ask(
            sql: String,
            type: String,
            value: Value = Value.newBuilder().setIsNull(true).build(),
        ): List<ResultBatch> {
            val binding =
                ParameterBinding
                    .newBuilder()
                    .setName("p")
                    .setType(type)
                    .setValue(value)
                    .build()
            val context = PipelineContext.newBuilder()
            repeat(sql.count { it == '?' }) { context.addParameters(binding) }
            val translator =
                object : TranslatorClient {
                    override suspend fun probe() = Unit

                    override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                        UnparseResponse
                            .newBuilder()
                            .setOutput(sql)
                            .setContext(context)
                            .build()
                }
            val request =
                ExecuteRequest
                    .newBuilder()
                    .setPlan(PlanNode.newBuilder().setTableScan(TableScanNode.getDefaultInstance()))
                    .setConnectionId("pg")
                    .build()
            val limits = ExecutePipeline.ExecutionLimits(100, 1_000, 30, 60, 1_048_576)
            return ExecutePipeline(pool, translator, limits).execute(request).toList()
        }

        /** The `id` of every row, or what the worker says went wrong. */
        fun ids(batches: List<ResultBatch>): Any {
            batches.flatMap { it.messagesList }.firstOrNull()?.let { return "${it.code}: ${it.humanMessage}" }
            return RootAllocator().use { allocator ->
                batches.filter { !it.arrowIpc.isEmpty }.flatMap { batch ->
                    ArrowStreamReader(ByteArrayInputStream(batch.arrowIpc.toByteArray()), allocator).use { reader ->
                        reader.loadNextBatch()
                        val column = reader.vectorSchemaRoot.getVector("id")
                        (0 until reader.vectorSchemaRoot.rowCount).map { column.getObject(it) }
                    }
                }
            }
        }

        val columns =
            mapOf(
                listOf("text", "string", "varchar", "char") to listOf("t"),
                listOf("int", "integer", "bigint", "long") to listOf("i", "g", "n"),
                listOf("float", "double", "real") to listOf("f", "n"),
                listOf("decimal", "numeric") to listOf("n", "g"),
                listOf("bool", "boolean") to listOf("b"),
                listOf("date", "timestamp", "datetime") to listOf("d", "ts", "tz"),
            )
        columns.forEach { (names, own) ->
            names.forEach { name ->
                "an empty $name beside a column of its type" {
                    // The translator writes the type at the check of a date or a time.
                    val check = if ("d" in own) "CAST(? AS TIMESTAMP(0))" else "?"
                    listOf(name, name.uppercase()).forEach { written ->
                        own.forEach { column ->
                            withClue("$written beside $column") {
                                ids(ask("SELECT id FROM x WHERE $column = ? ORDER BY id", written)) shouldBe
                                    emptyList<Int>()
                                ids(
                                    ask("SELECT id FROM x WHERE $check IS NULL OR $column = ? ORDER BY id", written),
                                ) shouldBe listOf(1, 2)
                            }
                        }
                    }
                }
            }
        }

        listOf("date", "timestamp", "datetime").forEach { name ->
            "an empty $name beside a column of texts goes on" {
                ids(ask("SELECT id FROM x WHERE t = ? ORDER BY id", name)) shouldBe emptyList<Int>()
                ids(ask("SELECT id FROM x WHERE t = ? OR t = '7' ORDER BY id", name)) shouldBe listOf(2)
                ids(
                    ask("SELECT id FROM x WHERE CAST(? AS TIMESTAMP(0)) IS NULL OR t = ? ORDER BY id", name),
                ) shouldBe listOf(1, 2)
            }
        }

        // PostgreSQL compares a text with no number. It says so for an empty value as it does for one that is there.
        mapOf(
            "decimal" to Value.newBuilder().setFloatValue(7.0).build(),
            "bigint" to Value.newBuilder().setIntValue(7).build(),
            "boolean" to Value.newBuilder().setBoolValue(true).build(),
        ).forEach { (name, value) ->
            "a $name beside a column of texts is refused, empty or not" {
                val filter = "SELECT id FROM x WHERE t = ? ORDER BY id"
                val refusal = ids(ask(filter, name, value)).toString()
                refusal shouldContain "operator does not exist: text = "
                ids(ask(filter, name)).toString() shouldContain "operator does not exist: text = "
            }
        }

        // The check of NULLIF needs its type in the text. A translator that does not write it leaves a bare `? IS NULL`.
        val nullIf = translated("SELECT id FROM x WHERE NULLIF({p}, TIMESTAMP '2026-09-18 00:00:00') IS NULL")
        "an empty date in NULLIF"
            .config(
                enabledOrReasonIf = {
                    if (Regex("""(ELSE|WHEN|WHERE|OR|AND|\()\s*\? IS NULL""") in nullIf) {
                        Enabled.disabled("the translator does not write the type at the check yet")
                    } else {
                        Enabled.enabled
                    }
                },
            ) {
                ids(ask(nullIf, "date")) shouldBe listOf(1, 2)
            }
    })

/** What the translator of this build writes for PostgreSQL, with `{p}` an empty date. */
private fun translated(sql: String): String {
    val table =
        QualifiedName
            .newBuilder()
            .setSchemaCode(SchemaCode.DB)
            .setNamespace("dbo")
            .setName("x")
            .build()
    val translator =
        Translator(InMemoryModelHandle(tables = listOf(ModelTable(table, listOf(ModelColumn("id", SurfaceType.INT))))))
    val read =
        translator.parseToRelNode(
            sql,
            Language.SQL,
            sourceSchema = SchemaCode.DB,
            parameters = listOf(SqlParam("p", "date", null)),
        )
    val empty =
        ParameterBinding
            .newBuilder()
            .setName("p")
            .setType("date")
            .setValue(Value.newBuilder().setIsNull(true))
            .build()
    val written =
        translator.unparseFromRelNode(
            (read as ParseResult.Success).plan,
            Language.SQL,
            SqlDialect.POSTGRESQL,
            parameters = listOf(empty),
        )
    return (written as UnparseResult.Success).output
}
