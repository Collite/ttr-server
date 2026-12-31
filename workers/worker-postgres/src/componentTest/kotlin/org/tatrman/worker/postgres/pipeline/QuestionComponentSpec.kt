// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.Value
import org.tatrman.testkit.containers.Containers
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.postgres.client.TranslatorClient
import org.tatrman.worker.postgres.connection.ConnectionConfig
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ExecutionOptions
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.worker.v1.StatementKind
import java.io.ByteArrayInputStream
import java.sql.DriverManager

/** A question is one statement in a read-only transaction, on a pool that may write as on one that may not. */
@Tags("component")
class QuestionComponentSpec :
    StringSpec({
        val pg = Containers.postgres()

        beforeSpec {
            pg.start()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use {
                    it.execute("CREATE TABLE note (id int)")
                    it.execute(
                        "CREATE FUNCTION add_note() RETURNS int LANGUAGE sql AS " +
                            "'INSERT INTO note VALUES (1) RETURNING id'",
                    )
                    it.execute("CREATE VIEW noted AS SELECT add_note() AS id")
                    it.execute("CREATE SEQUENCE numbers")
                }
            }
        }
        afterSpec { pg.stop() }

        /** One physical connection, so that the second question meets what the first one left. */
        fun pool(
            readOnly: Boolean,
            urlSetting: String = "",
        ) = ConnectionPoolManager(
            mapOf(
                "pg" to
                    ConnectionConfig(
                        id = "pg",
                        jdbcUrl = pg.jdbcUrl + (if ('?' in pg.jdbcUrl) "&" else "?") + urlSetting,
                        username = pg.username,
                        password = pg.password,
                        database = pg.databaseName,
                        maxPoolSize = 1,
                        readOnly = readOnly,
                    ),
            ),
        )

        fun ConnectionPoolManager.ask(
            sql: String,
            options: ExecutionOptions = ExecutionOptions.getDefaultInstance(),
            parameters: List<ParameterBinding> = emptyList(),
        ): List<ResultBatch> {
            val translator =
                object : TranslatorClient {
                    override suspend fun probe() = Unit

                    override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                        UnparseResponse
                            .newBuilder()
                            .setOutput(sql)
                            .setContext(request.context.toBuilder().addAllParameters(parameters))
                            .build()
                }
            val request =
                ExecuteRequest
                    .newBuilder()
                    .setPlan(PlanNode.newBuilder().setTableScan(TableScanNode.getDefaultInstance()))
                    .setConnectionId("pg")
                    .setContext(PipelineContext.getDefaultInstance())
                    .setOptions(options)
                    .build()
            val limits = ExecutePipeline.ExecutionLimits(100, 1_000, 30, 60, 1_048_576)
            return runBlocking { ExecutePipeline(this@ask, translator, limits).execute(request).toList() }
        }

        /** The first column of every row, as text. */
        fun values(batches: List<ResultBatch>): List<String> =
            RootAllocator().use { allocator ->
                batches.filter { !it.arrowIpc.isEmpty }.flatMap { batch ->
                    ArrowStreamReader(ByteArrayInputStream(batch.arrowIpc.toByteArray()), allocator).use { reader ->
                        reader.loadNextBatch()
                        val column = reader.vectorSchemaRoot.fieldVectors.first()
                        (0 until reader.vectorSchemaRoot.rowCount).map { column.getObject(it).toString() }
                    }
                }
            }

        fun admin(text: String) =
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use { it.execute(text) }
            }

        fun notes(): Long =
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use { s ->
                    s.executeQuery("SELECT count(*) FROM note").use {
                        it.next()
                        it.getLong(1)
                    }
                }
            }

        /** [check] on a pool that may only read, and on one that may write. */
        fun onBothPools(check: (ConnectionPoolManager) -> Unit) =
            listOf(true, false).forEach { readOnly ->
                withClue("read-only = $readOnly") { pool(readOnly).use(check) }
            }

        "a question with more than one statement is refused, and none of them runs" {
            onBothPools { pool ->
                listOf(
                    "SELECT 1 AS n; INSERT INTO note VALUES (1)",
                    "SELECT 1 AS n; COMMIT; INSERT INTO note VALUES (1)",
                    "SELECT 1 AS n; ROLLBACK; INSERT INTO note VALUES (1)",
                    "SELECT 1 AS n; SET TRANSACTION READ WRITE; INSERT INTO note VALUES (1)",
                    "SET TRANSACTION READ WRITE; WITH w AS (INSERT INTO note VALUES (1) RETURNING id) SELECT id FROM w",
                ).forEach { text ->
                    withClue(text) {
                        val only = pool.ask(text).single()
                        notes() shouldBe 0L
                        val message = only.messagesList.single()
                        message.code shouldBe "more_than_one_statement"
                        message.humanMessage shouldNotContain "note"
                        only.receipt.statementKind shouldBe StatementKind.NONE
                    }
                }
            }
        }

        "a question that writes is refused by the database" {
            onBothPools { pool ->
                listOf(
                    "WITH w AS (INSERT INTO note VALUES (1) RETURNING id) SELECT id FROM w",
                    "SELECT add_note() AS n",
                    "SELECT id FROM noted",
                    "SELECT nextval('numbers') AS n",
                    "INSERT INTO note VALUES (1) RETURNING id",
                    "DO \$\$ BEGIN INSERT INTO note VALUES (1); END \$\$",
                    "DO \$\$ BEGIN COMMIT; INSERT INTO note VALUES (1); END \$\$",
                ).forEach { text ->
                    withClue(text) {
                        val only = pool.ask(text).single()
                        notes() shouldBe 0L
                        only.messagesList.single().code shouldBe "worker_execution_failed"
                    }
                }
            }
        }

        "a question cannot switch its transaction back to writing" {
            onBothPools { pool ->
                val switch = "set_config('transaction_read_only', 'off', true)"
                listOf(
                    "SELECT $switch AS n",
                    "WITH s AS MATERIALIZED (SELECT $switch AS v), " +
                        "w AS (INSERT INTO note VALUES (1) RETURNING id) SELECT id FROM s, w",
                ).forEach { text ->
                    withClue(text) {
                        val only = pool.ask(text).single()
                        notes() shouldBe 0L
                        only.messagesList.single().code shouldBe "worker_execution_failed"
                    }
                }
                values(pool.ask("SELECT current_setting('transaction_read_only') AS n")) shouldBe listOf("on")
            }
        }

        "what a question sets for its session is gone for the next one on the same connection" {
            onBothPools { pool ->
                values(pool.ask("SELECT set_config('worker.note', 'left', false) AS n")) shouldBe listOf("left")
                values(pool.ask("SELECT coalesce(current_setting('worker.note', true), '') AS n")) shouldBe listOf("")
            }
        }

        "a semicolon at the end, in a literal, a name or a comment is no second statement" {
            onBothPools { pool ->
                mapOf(
                    "SELECT 'a' AS n;" to "a",
                    "SELECT 'a' AS n ; ;" to "a",
                    "SELECT 'a;b' AS n" to "a;b",
                    "SELECT 'a''; b' AS n" to "a'; b",
                    "SELECT 'a\\' AS n" to "a\\",
                    "SELECT \$\$a;b\$\$ AS n" to "a;b",
                    "SELECT 'a' AS \"n;m\"" to "a",
                    "SELECT 'a' /* b; c */ AS n -- d; e" to "a",
                ).forEach { (text, value) -> withClue(text) { values(pool.ask(text)) shouldBe listOf(value) } }

                val name =
                    ParameterBinding
                        .newBuilder()
                        .setName("p")
                        .setType("text")
                        .setValue(Value.newBuilder().setStringValue("x; DELETE FROM note"))
                        .build()
                values(pool.ask("SELECT ? || ';' AS n", parameters = listOf(name))) shouldBe
                    listOf("x; DELETE FROM note;")
            }
        }

        "where a backslash escapes, a literal ends where the server ends it" {
            pool(readOnly = true, urlSetting = "options=-c%20standard_conforming_strings%3Doff").use { pool ->
                values(pool.ask("SELECT 'a\\'; b' AS n")) shouldBe listOf("a'; b")
            }
        }

        "an answer larger than one batch comes whole and in order" {
            onBothPools { pool ->
                val batches = pool.ask("SELECT g AS n FROM generate_series(1, 250) g ORDER BY g")
                batches.map { it.batchRowCount } shouldBe listOf(100L, 100L, 50L, 0L)
                values(batches) shouldBe (1..250).map(Int::toString)
                batches.last().isLast shouldBe true
                batches.last().receipt.rowsTotal shouldBe 250L
            }
        }

        "on a read-only pool the time limit covers all rows, also behind the first batch" {
            val options =
                ExecutionOptions
                    .newBuilder()
                    .setBatchSizeRows(10)
                    .setTimeoutSeconds(1)
                    .build()
            listOf("", "defaultRowFetchSize=10").forEach { setting ->
                withClue("URL setting '$setting'") {
                    pool(readOnly = true, urlSetting = setting).use { pool ->
                        // 200 rows of 20 ms each: the first ten are there long before the limit, all after 4 s.
                        val batches = pool.ask("SELECT g AS n, pg_sleep(0.02) FROM generate_series(1, 200) g", options)
                        val answer = batches.last().messagesList.map { it.code to it.humanMessage }
                        answer.map { it.first } shouldBe listOf("worker_execution_failed")
                        answer.single().second shouldContain "canceling statement"
                    }
                }
            }
        }

        "a connection whose URL switches the protection off answers no question" {
            listOf("readOnlyMode=ignore", "preferQueryMode=simple").forEach { setting ->
                listOf(true, false).forEach { readOnly ->
                    withClue("$setting, read-only = $readOnly") {
                        pool(readOnly, setting).use { pool ->
                            val only = pool.ask("SELECT add_note() AS n").single()
                            notes() shouldBe 0L
                            only.messagesList.single().code shouldBe "connection_not_for_questions"
                            only.messagesList.single().humanMessage shouldContain setting
                        }
                    }
                }
            }
        }

        "a question that has run often is answered after a column has changed its type" {
            onBothPools { pool ->
                admin("DROP TABLE IF EXISTS item; CREATE TABLE item (n int); INSERT INTO item VALUES (7)")
                repeat(8) { values(pool.ask("SELECT n FROM item")) shouldBe listOf("7") }
                admin("ALTER TABLE item ALTER n TYPE bigint")
                repeat(2) { values(pool.ask("SELECT n FROM item")) shouldBe listOf("7") }
            }
        }

        "a refused question leaves its connection fit for the next one" {
            onBothPools { pool ->
                pool.ask("SELECT 1 AS n; SELECT 2 AS n").single().messagesCount shouldBe 1
                pool.ask("SELECT no_such_column FROM note").single().messagesCount shouldBe 1
                val next = pool.ask("SELECT 'fine' AS n")
                values(next) shouldBe listOf("fine")
                next.last().receipt.statement shouldNotBe ""
            }
        }
    })
