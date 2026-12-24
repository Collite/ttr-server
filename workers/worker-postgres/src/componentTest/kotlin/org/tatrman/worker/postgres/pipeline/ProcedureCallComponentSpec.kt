// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.apache.arrow.memory.RootAllocator
import org.postgresql.util.PSQLException
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.postgres.client.TranslatorClient
import org.tatrman.worker.postgres.connection.ConnectionConfig
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.postgres.pipeline.ProcedureFixture.Companion.call
import org.tatrman.worker.postgres.pipeline.ProcedureFixture.Companion.released
import org.tatrman.worker.postgres.pipeline.ProcedureFixture.Companion.row
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.worker.v1.StatementKind
import java.sql.DriverManager
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.system.measureTimeMillis
import kotlin.time.Duration.Companion.seconds

@Tags("component")
class ProcedureCallComponentSpec :
    StringSpec({
        val db = ProcedureFixture()
        beforeSpec { db.start() }
        afterSpec { db.close() }
        beforeTest { db.reset() }

        // A call needs no translation: whoever asks translate here is wrong.
        val translator =
            object : TranslatorClient {
                override suspend fun probe() = Unit

                override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                    error("a procedure call is not unparsed")
            }

        suspend fun <T> withPipeline(
            connection: ConnectionConfig = db.connection(),
            block: suspend (ExecutePipeline) -> T,
        ): T =
            ConnectionPoolManager(mapOf(connection.id to connection)).use { pool ->
                RootAllocator().use { allocator ->
                    val limits = ExecutePipeline.ExecutionLimits(100, 1000, 30, 60, 1048576)
                    block(ExecutePipeline(pool, translator, limits, allocator))
                }
            }

        suspend fun execute(
            request: ExecuteRequest,
            connection: ConnectionConfig = db.connection(),
        ): List<ResultBatch> = withPipeline(connection) { it.execute(request).toList() }

        fun List<ResultBatch>.refusal(): ResponseMessage {
            single().arrowIpc.isEmpty shouldBe true
            return single().messagesList.single()
        }

        fun keyed(
            order: Long,
            key: String = "a-1",
        ) = listOf("p_order" to order, "p_action_id" to key)

        "one row: the code, then the declared outputs; a second call with the key gets the same row" {
            val first = execute(call("sales.release_order"))
            val row = row(first)
            row.map { it.first } shouldBe listOf("code", "released_at")
            row[0].second shouldBe 0
            row(execute(call("sales.release_order"))) shouldBe row
            db.runs() shouldBe 2L
            db.calls() shouldBe 1L

            val receipt = first.single().receipt
            receipt.statementKind shouldBe StatementKind.SQL_EXECUTED
            receipt.statement shouldBe
                """CALL "sales"."release_order"("p_order" => ?, "p_action_id" => ?, """ +
                """"result_code" => NULL, "released_at" => NULL)"""
            receipt.parametersList.map { it.name to it.type } shouldBe
                listOf("p_order" to "int", "p_action_id" to "text")
            receipt.rowsTotal shouldBe 1L
            first.single().context.userId shouldBe "clerk"
        }

        "a declared refusal comes back as its code" {
            row(execute(call("sales.release_order", keyed(77)))) shouldBe listOf("code" to 2, "released_at" to null)
        }

        "arguments arrive as sent, and outputs are read by their type tag and exact name" {
            val hostile = """x'); DROP TABLE sales.orders; -- "?" $1 {call}"""
            val args =
                listOf(
                    "p_int" to 7L,
                    "p_numeric" to "12345678901234.5678",
                    "p_date" to "2026-02-28",
                    "p_flag" to true,
                    "p_text" to hostile,
                    "p_none" to null,
                    "p_count" to 9_007_199_254_740_993L,
                )
            val outs =
                listOf(
                    "o_numeric" to "text",
                    "o_date" to "text",
                    "o_flag" to "bool",
                    "o_text" to "text",
                    "o_none" to "text",
                    "o_float" to "float",
                    "o_local" to "datetime",
                    "o_zoned" to "datetime",
                    "p_count" to "int",
                )

            fun nanos(utc: String) =
                LocalDateTime.parse(utc).toInstant(ZoneOffset.UTC).let { it.epochSecond * 1_000_000_000L + it.nano }
            row(execute(call("sales.types", args, outs, codeOut = "Code"))) shouldBe
                listOf(
                    "code" to 7,
                    "o_numeric" to "12345678901234.5678",
                    "o_date" to "2026-02-28",
                    "o_flag" to true,
                    "o_text" to hostile,
                    "o_none" to null,
                    "o_float" to 0.5,
                    "o_local" to nanos("2026-03-01T10:00:00.123456"),
                    "o_zoned" to nanos("2026-03-01T08:00:00.123456"),
                    "p_count" to 9_007_199_254_740_994L,
                )
            db.number("SELECT count(*) FROM sales.orders") shouldBe 2L
        }

        "names are quoted, whatever they hold" {
            val odd =
                call(
                    """Odd "Schema".what? ' {call} $1""",
                    args = listOf("p_text" to "v"),
                    outs = listOf("o_text" to "text"),
                    codeOut = "result \"?\"",
                )
            row(execute(odd)) shouldBe listOf("code" to 0, "o_text" to "v")
        }

        "a database error is procedure_failed with its SQLSTATE, and the call is undone" {
            val batch = execute(call("sales.raises", listOf("p_state" to "SP001"), emptyList()))
            val message = batch.refusal()
            message.code shouldBe "procedure_failed"
            message.targetCode shouldBe "SP001"
            message.humanMessage shouldContain "locked by the warehouse"
            batch.single().receipt.statementKind shouldBe StatementKind.SQL_EXECUTED
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "a refusal at the commit is procedure_failed too" {
            val message = execute(call("sales.late_commit", keyed(-1))).refusal()
            message.code shouldBe "procedure_failed"
            message.targetCode shouldBe "23503"
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        // The driver sends such a COMMIT a second time; it finds no transaction, and the database calls that a success.
        "a commit refused with 26000 is a status, never the row" {
            val failed = shouldThrow<StatusException> { execute(call("sales.late_commit", keyed(-2))) }
            failed.status.code shouldBe Status.Code.UNAVAILABLE
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "an error after which the pool drops the connection is procedure_failed too" {
            val message = execute(call("sales.raises", listOf("p_state" to "0A000"), emptyList())).refusal()
            message.code shouldBe "procedure_failed"
            message.targetCode shouldBe "0A000"
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        // The driver tells a lost session by these classes, and so does the worker: nobody knows, although it is alive.
        "a procedure that raises the code of a lost session itself is a status" {
            for (state in listOf("57P01", "08006")) {
                val request = call("sales.raises", listOf("p_state" to state), emptyList())
                val failed = shouldThrow<StatusException> { execute(request) }
                (state to failed.status.code) shouldBe (state to Status.Code.UNAVAILABLE)
            }
            db.runs() shouldBe 2L
            db.calls() shouldBe 0L
        }

        "a parameter left out is the database's error, and nothing runs" {
            val message = execute(call("sales.release_order", listOf("p_order" to 1L))).refusal()
            message.code shouldBe "procedure_failed"
            message.targetCode shouldBe "42883"
            db.runs() shouldBe 0L
        }

        "the worker's own statement time-out is 57014" {
            val message = execute(call("sales.slow", keyed(20), timeoutSeconds = 1)).refusal()
            message.code shouldBe "procedure_failed"
            message.targetCode shouldBe "57014"
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "a node that cannot be bound is procedure_shape, and nothing runs" {
            val noValue = call("sales.release_order").toBuilder()
            noValue.planBuilder.procedureCallBuilder
                .getArgsBuilder(0)
                .clearValue()
            val broken =
                mapOf(
                    "no schema" to call("release_order"),
                    "three parts" to call("db.sales.release_order"),
                    "a blank part" to call("sales. "),
                    "a NUL in a name" to call("sales.release${Char(0)}order"),
                    "no code_out" to call("sales.release_order", codeOut = ""),
                    "an argument twice" to call("sales.release_order", keyed(1) + ("p_order" to 2L)),
                    "an output twice" to call("sales.release_order", outs = released + released),
                    "the code as an output" to
                        call("sales.release_order", outs = released + ("result_code" to "int")),
                    "an unknown type" to call("sales.release_order", outs = listOf("released_at" to "date")),
                    "another connection" to call("sales.release_order", connection = "other"),
                    "an argument without a value" to noValue.build(),
                )
            withPipeline { pipeline ->
                for ((what, request) in broken) {
                    val message = pipeline.execute(request).toList().refusal()
                    (what to message.code) shouldBe (what to "procedure_shape")
                }
            }
            db.runs() shouldBe 0L
        }

        "a row that cannot be read as declared is procedure_shape, and the call is undone" {
            val args =
                listOf(
                    "p_int" to 1L,
                    "p_numeric" to "1.5",
                    "p_date" to "2026-02-28",
                    "p_flag" to true,
                    "p_text" to "t",
                    "p_none" to null,
                    "p_count" to 1L,
                )
            val names = listOf("o_numeric", "o_date", "o_flag", "o_text", "o_none", "o_float", "o_local", "o_zoned")

            fun declared(
                name: String,
                type: String,
            ) = call("sales.types", args, names.map { it to if (it == name) type else "text" }, codeOut = "Code")
            withPipeline { pipeline ->
                for (request in listOf(
                    call("sales.no_code", emptyList(), emptyList()),
                    declared("o_date", "datetime"),
                    // As an integer it would lose its fraction without a word.
                    declared("o_numeric", "int"),
                    declared("o_text", "bool"),
                    declared("o_text", "float"),
                )) {
                    pipeline
                        .execute(request)
                        .toList()
                        .refusal()
                        .code shouldBe "procedure_shape"
                }
            }
            db.runs() shouldBe 5L
            db.calls() shouldBe 0L
        }

        "a procedure without any output is procedure_shape, and the call is undone" {
            val request = call("sales.no_outputs", listOf("p_code" to 1L), emptyList(), codeOut = "p_code")
            execute(request).refusal().code shouldBe "procedure_shape"
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "a connection that is not for procedures refuses, and nothing runs" {
            for (connection in listOf(
                db.connection(readOnly = true),
                db.connection(requiresTenantId = true),
                db.connection(urlSuffix = "&autosave=always"),
            )) {
                execute(call("sales.release_order"), connection).refusal().code shouldBe "procedure_not_started"
            }
            db.runs() shouldBe 0L
        }

        "no database to begin on is procedure_not_started" {
            val nowhere =
                db.connection().copy(jdbcUrl = "jdbc:postgresql://127.0.0.1:1/none", connectionTimeoutMillis = 500)
            execute(call("sales.release_order"), nowhere).refusal().code shouldBe "procedure_not_started"
        }

        "a session the database ended is a status, never a message" {
            shouldThrow<StatusException> {
                execute(call("sales.ends_its_session", emptyList(), emptyList()))
            }.status.code shouldBe Status.Code.UNAVAILABLE
            db.runs() shouldBe 1L
        }

        // Outside a transaction the driver runs a statement again by itself when it fails with SQLSTATE 26000. The
        // first case is the protection. The second shows that the danger is still there: if a driver update makes it
        // fail, the reason for the explicit transaction has changed, not the worker.
        "a procedure that fails with 26000 runs once" {
            val message = execute(call("sales.raises", listOf("p_state" to "26000"), emptyList())).refusal()
            message.targetCode shouldBe "26000"
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }
        "outside a transaction the driver runs the same procedure twice" {
            DriverManager.getConnection(db.pg.jdbcUrl, db.pg.username, db.pg.password).use { c ->
                c.prepareStatement("CALL sales.raises('26000', NULL)").use { s ->
                    shouldThrow<PSQLException> { s.execute() }.sqlState shouldBe "26000"
                }
            }
            db.runs() shouldBe 2L
        }

        "a procedure that commits inside answers 2D000 and leaves nothing" {
            val message = execute(call("sales.commits_inside", emptyList(), emptyList())).refusal()
            message.code shouldBe "procedure_failed"
            message.targetCode shouldBe "2D000"
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "a caller that goes away has its statement cancelled and undone, and the connection serves the next call" {
            withPipeline(db.connection().copy(maxPoolSize = 1)) { pipeline ->
                // More than once: a cancellation sent late would hit the next call on the same connection.
                repeat(5) { round ->
                    coroutineScope {
                        val caller =
                            launch(Dispatchers.IO) {
                                pipeline.execute(call("sales.slow", keyed(25, "gone-$round"))).toList()
                            }
                        eventually(10.seconds) { db.calling() shouldBe 1L }
                        measureTimeMillis { caller.cancelAndJoin() } shouldBeLessThan 5_000L
                    }
                    row(pipeline.execute(call("sales.release_order", keyed(1, "next-$round"))).toList())
                }
                pipeline.activeQueries shouldBe 0
            }
            db.runs() shouldBe 10L
            db.calls() shouldBe 5L
        }

        "a call that returns after its caller has gone is not committed" {
            withPipeline { pipeline ->
                coroutineScope {
                    val caller =
                        launch(Dispatchers.IO) {
                            pipeline.execute(call("sales.swallows_cancel", keyed(25))).toList()
                        }
                    eventually(10.seconds) { db.calling() shouldBe 1L }
                    caller.cancelAndJoin()
                }
            }
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "two calls with one key at the same moment: one record, and both get its row" {
            withPipeline { pipeline ->
                val rows =
                    coroutineScope {
                        List(
                            2,
                        ) { async(Dispatchers.IO) { row(pipeline.execute(call("sales.release_order")).toList()) } }
                            .awaitAll()
                    }
                rows[0] shouldBe rows[1]
                rows[0].first() shouldBe ("code" to 0)
            }
            db.runs() shouldBe 2L
            db.calls() shouldBe 1L
        }
    })
