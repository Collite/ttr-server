// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.grpc

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.mockk
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import org.tatrman.charon.core.CharonMoveExecutor
import org.tatrman.charon.core.ConnectionHandle
import org.tatrman.charon.core.ConnectionRegistry
import org.tatrman.charon.core.DbConnectionProvider
import org.tatrman.charon.core.HikariConnectionProvider
import org.tatrman.charon.core.MovePlanner
import org.tatrman.charon.endpoints.H2TestSupport
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.transfer.v1.CharonServiceGrpc
import org.tatrman.transfer.v1.CopyRequest
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.DbWriteMode
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement

/**
 * What a client is told about a write into a table, against the rows that are stored. Whatever goes wrong after the
 * commit, the answer never says that the move did not start.
 */
class TableWriteAnswerSpec :
    StringSpec({
        val pool = HikariConnectionProvider()
        val source = H2TestSupport.handle("source").copy(poolMax = 10)
        val target = H2TestSupport.handle("target", schemas = setOf("public", "nowhere")).copy(poolMax = 10)

        // Calls of the driver that fail after they have done their work, such as "source.Statement.close".
        val failing = mutableMapOf<String, SQLException>()
        val reset = SQLException("connection reset", "08006")
        val opened = mutableListOf<Connection>()

        fun <T : Any> failingAfter(
            type: Class<T>,
            on: Any,
            owner: String,
        ): T =
            type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                    val result =
                        try {
                            method.invoke(on, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                    failing["$owner.${type.simpleName}.${method.name}"]?.let { throw it }
                    when (method.name) {
                        "createStatement" -> failingAfter(Statement::class.java, result, owner)
                        "prepareStatement" -> failingAfter(PreparedStatement::class.java, result, owner)
                        else -> result
                    }
                },
            )

        val provider =
            object : DbConnectionProvider {
                override fun open(handle: ConnectionHandle): Connection =
                    pool.open(handle).let {
                        opened += it
                        failingAfter(Connection::class.java, it, handle.id)
                    }

                override fun close() = pool.close()
            }

        beforeSpec {
            H2TestSupport.exec(
                pool,
                source,
                "CREATE TABLE public.orders (id BIGINT, region TEXT)",
                "INSERT INTO public.orders VALUES (1, 'north'), (2, 'south')",
            )
            H2TestSupport.exec(pool, target, "CREATE TABLE public.orders (id BIGINT, region TEXT)")
        }
        beforeTest {
            failing.clear()
            opened.clear()
            H2TestSupport.exec(pool, target, "DELETE FROM public.orders")
        }
        afterSpec { pool.close() }

        fun stored(): Int =
            pool.open(target).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM public.orders").use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }

        fun table(
            connection: String,
            schema: String,
            name: String,
        ): Location =
            Location
                .newBuilder()
                .setDbTable(
                    DbTable
                        .newBuilder()
                        .setConnectionId(connection)
                        .setSchema(schema)
                        .setTable(name),
                ).build()

        /** The row count, or the gRPC status with the codes of the response messages. */
        fun move(
            mode: DbWriteMode = DbWriteMode.APPEND,
            schema: String = "public",
            name: String = "orders",
            registry: MeterRegistry = SimpleMeterRegistry(),
        ): String {
            val executor =
                CharonMoveExecutor(
                    s3Client = mockk(),
                    redisOps = mockk(relaxed = true),
                    registry = registry,
                    connectionRegistry = ConnectionRegistry.of(listOf(source, target)),
                    dbProvider = provider,
                )
            val server =
                InProcessServerBuilder
                    .forName("table-write-answer")
                    .addService(CharonServiceImpl(planner = MovePlanner(), executor = executor))
                    .build()
                    .start()
            val channel = InProcessChannelBuilder.forName("table-write-answer").build()
            try {
                val request =
                    CopyRequest
                        .newBuilder()
                        .setSource(table("source", "public", "orders"))
                        .setTarget(table("target", schema, name))
                        .setOptions(MoveOptions.newBuilder().setDbWriteMode(mode))
                        .build()
                return "rows ${CharonServiceGrpc.newBlockingStub(channel).copy(request).rowCount}"
            } catch (e: StatusRuntimeException) {
                val messages = e.trailers?.getAll(RESPONSE_MESSAGES_TRAILER_KEY)
                val codes = messages?.map { ResponseMessage.parseFrom(it).code }
                return "${e.status.code} ${codes.orEmpty()}"
            } finally {
                channel.shutdownNow()
                server.shutdownNow().awaitTermination()
            }
        }

        "a source that fails to close after the commit does not take the answer away" {
            failing["source.Statement.close"] = reset
            move() shouldBe "rows 2"
            stored() shouldBe 2
        }

        "a source statement that fails to close still gives its connection back" {
            failing["source.Statement.close"] = reset
            move()
            opened.map { it.isClosed } shouldBe listOf(true, true)
        }

        "a source that fails to close does not turn an unknown commit into a move not started" {
            failing["source.Statement.close"] = reset
            failing["target.Connection.commit"] = reset
            move() shouldBe "${Status.Code.UNKNOWN} [commit_outcome_unknown]"
            stored() shouldBe 2
        }

        // What the server says in answer to a COMMIT, as the driver hands it on: fields that each end with a zero.
        fun server(
            severity: String,
            state: String,
        ): PSQLException {
            val fields = listOf("S$severity", "C$state", "Mserver conn crashed")
            return PSQLException(ServerErrorMessage(fields.joinToString("") { it + Char(0) }))
        }

        "an error that a pooler or a lost server can give in answer to a commit is unknown" {
            val states = listOf("08P01", "08006", "40003", "57P01", "57014", "25P03", "53300", "58000", "XX000")
            val answers = states.map { "ERROR" to it } + listOf("FATAL" to "08P01", "FATAL" to "23505")
            for ((severity, state) in answers) {
                H2TestSupport.exec(pool, target, "DELETE FROM public.orders")
                failing["target.Connection.commit"] = server(severity, state)
                withClue("$severity $state") {
                    move() shouldBe "${Status.Code.UNKNOWN} [commit_outcome_unknown]"
                    stored() shouldBe 2
                }
            }
        }

        "an error about the transaction's own work proves that the commit was refused" {
            for (state in listOf("0A000", "22012", "23505", "26000", "40001", "40P01", "42501", "44000", "P0001")) {
                failing["target.Connection.commit"] = server("ERROR", state)
                withClue(state) { move() shouldBe "${Status.Code.FAILED_PRECONDITION} [write_refused]" }
            }
        }

        "a session that ends among the rows is unavailable, whatever ended it" {
            for (state in listOf("08006", "57P01", "25P03", "25P04")) {
                failing["target.PreparedStatement.executeBatch"] = SQLException("the session has ended", state)
                withClue(state) { move() shouldBe "${Status.Code.UNAVAILABLE} [endpoint_unavailable]" }
                stored() shouldBe 0
            }
        }

        "a connection lost right after the commit is unknown, not a move that never started" {
            failing["target.Connection.getWarnings"] = reset
            move() shouldBe "${Status.Code.UNKNOWN} [commit_outcome_unknown]"
            stored() shouldBe 2
        }

        "a connection that fails to go back to the pool does not take the answer away" {
            failing["target.Connection.close"] = reset
            move() shouldBe "rows 2"
            stored() shouldBe 2
        }

        "a metric that cannot be recorded does not take the answer away" {
            move(registry = mockk()) shouldBe "rows 2"
            stored() shouldBe 2
        }

        "a target that the database refuses to prepare is refused, not unavailable" {
            for (mode in listOf(DbWriteMode.CREATE, DbWriteMode.REPLACE)) {
                move(mode, schema = "nowhere") shouldBe "${Status.Code.FAILED_PRECONDITION} [write_refused]"
            }
        }

        "a target name that is no identifier is an invalid argument, and gives its connection back" {
            move(name = "or\nders") shouldBe "${Status.Code.INVALID_ARGUMENT} [invalid_identifier]"
            opened.all { it.isClosed } shouldBe true
        }

        "a connection lost while the write is prepared is unavailable, and nothing is stored" {
            failing["target.Statement.executeQuery"] = reset
            move() shouldBe "${Status.Code.UNAVAILABLE} [endpoint_unavailable]"
            stored() shouldBe 0
        }
    })
