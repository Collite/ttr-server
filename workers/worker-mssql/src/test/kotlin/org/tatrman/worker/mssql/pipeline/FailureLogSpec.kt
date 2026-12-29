// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.mssql.pipeline

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.mssql.client.TranslatorClient
import org.tatrman.worker.mssql.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ResultBatch
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import javax.sql.DataSource

/** What the log says of a run that failed: which run and which error at WARN, the texts at DEBUG. */
class FailureLogSpec :
    StringSpec({

        "a failed statement is one warning with the connection, the bindings, the size, the error's code and the run" {
            val (events, batches) = run(Level.INFO, statementFails(DATABASE_ERROR))

            events.single().level shouldBe Level.WARN
            events.single().formattedMessage shouldBe
                "Worker pipeline failed for connection_id=ms (bindings=1, sql of ${SQL.length} chars) " +
                "correlation_id=run-7 : java.sql.SQLException sqlstate=23000 error=2627"
            events.filter(::quotesAValue).shouldBeEmpty()
            answers(batches, "worker_execution_failed", DATABASE_ERROR.message, SQL)
        }

        "a failed statement has its text, the database's message and the exception at DEBUG" {
            val (events, batches) = run(Level.DEBUG, statementFails(DATABASE_ERROR))

            quotesAValue(events.single { it.level.isGreaterOrEqual(Level.INFO) }) shouldBe false
            val detail = events.single { it.level == Level.DEBUG }
            detail.formattedMessage shouldContain "correlation_id=run-7"
            detail.formattedMessage shouldContain SQL
            detail.formattedMessage shouldContain DATABASE_ERROR.message!!
            ThrowableProxyUtil.asString(detail.throwableProxy) shouldContain DATABASE_ERROR.cause!!.message!!
            answers(batches, "worker_execution_failed", DATABASE_ERROR.message, SQL)
        }

        "an empty correlation id is said to be empty" {
            val (events, _) = run(Level.INFO, statementFails(DATABASE_ERROR), correlationId = "")

            events.single().formattedMessage shouldContain "correlation_id=(empty) : "
        }

        "the code of a wrapped database error is found along the causes" {
            val wrapped = IllegalStateException("wrapped $MARK", SQLException("no code $MARK", DATABASE_ERROR))
            val (events, _) = run(Level.INFO, statementFails(wrapped))

            events.single().formattedMessage shouldContain ": java.lang.IllegalStateException sqlstate=23000 error=2627"
            events.filter(::quotesAValue).shouldBeEmpty()
        }

        "an error without a database's code says so, also when its causes go round" {
            val first = IllegalStateException("first $MARK")
            first.initCause(IllegalArgumentException("second $MARK", first))
            val (events, _) = run(Level.INFO, statementFails(first))

            events.single().formattedMessage shouldContain
                ": java.lang.IllegalStateException sqlstate=(none) error=(none)"
        }

        "a failure before the SQL was produced has the same warning without a statement, and its texts at DEBUG" {
            val failure = IllegalStateException("translate said $MARK", IllegalArgumentException("because of $MARK"))

            val (events, batches) = run(Level.INFO, mockk(relaxed = true), unparse = { throw failure })
            events.single().formattedMessage shouldBe
                "Worker pipeline failed before SQL was produced for connection_id=ms correlation_id=run-7 : " +
                "java.lang.IllegalStateException sqlstate=(none) error=(none)"
            events.filter(::quotesAValue).shouldBeEmpty()
            answers(batches, "worker_execution_failed", failure.message, sql = "")

            val (more, _) = run(Level.DEBUG, mockk(relaxed = true), unparse = { throw failure })
            more.single { it.level == Level.DEBUG }.formattedMessage shouldContain failure.message!!
        }

        "an error that breaks a pooled connection is the worker's one warning, with its code" {
            val broken = SQLException("connection lost at ($MARK)", "08006")
            pooled(statementFails(broken)).use { pool ->
                val (events, batches) = run(Level.INFO, pool.connection)

                events.single().formattedMessage shouldBe
                    "Worker pipeline failed for connection_id=ms (bindings=1, sql of ${SQL.length} chars) " +
                    "correlation_id=run-7 : java.sql.SQLException sqlstate=08006 error=(none)"
                events.filter(::quotesAValue).shouldBeEmpty()
                answers(batches, "worker_execution_failed", broken.message, SQL)
            }
        }
    }) {
    private companion object {
        /** Stands for a value: a literal of the statement, a parameter, and what the database quotes. */
        const val MARK = "Zanzibar"
        const val SQL = "INSERT INTO city (name, region) VALUES ('$MARK', ?)"
        val DATABASE_ERROR =
            SQLException("The duplicate key value is ($MARK).", "23000", 2627, IllegalStateException("row was ($MARK)"))

        fun quotesAValue(event: ILoggingEvent): Boolean =
            MARK in event.formattedMessage || MARK in ThrowableProxyUtil.asString(event.throwableProxy).orEmpty()

        fun statementFails(with: Throwable): Connection {
            val statement = mockk<PreparedStatement>(relaxed = true)
            every { statement.executeQuery() } throws with
            return mockk<Connection>(relaxed = true).also { every { it.prepareStatement(any()) } returns statement }
        }

        /** A real pool whose driver gives [connection]. */
        fun pooled(connection: Connection): HikariDataSource {
            every { connection.isValid(any()) } returns true
            val driver = mockk<DataSource>(relaxed = true)
            every { driver.connection } returns connection
            return HikariDataSource(
                HikariConfig().apply {
                    dataSource = driver
                    maximumPoolSize = 1
                },
            )
        }

        /** The caller's one batch: the code, the error's whole message and the receipt with its statement. */
        fun answers(
            batches: List<ResultBatch>,
            code: String,
            message: String?,
            sql: String,
        ) {
            val batch = batches.single()
            batch.messagesList.single().code shouldBe code
            batch.messagesList.single().humanMessage shouldBe message
            batch.receipt.statement shouldBe sql
        }

        /** One run on [connection], and every line that the process logged meanwhile, whatever its logger. */
        suspend fun run(
            level: Level,
            connection: Connection,
            correlationId: String = "run-7",
            unparse: (UnparseRequest) -> UnparseResponse = ::unparsed,
        ): Pair<List<ILoggingEvent>, List<ResultBatch>> {
            val pool = mockk<ConnectionPoolManager>()
            every { pool.supportedConnections } returns setOf("ms")
            every { pool.acquire("ms") } returns connection
            val translator =
                object : TranslatorClient {
                    override suspend fun unparse(request: UnparseRequest) = unparse(request)

                    override suspend fun probe() = Unit
                }
            val request =
                ExecuteRequest
                    .newBuilder()
                    .setConnectionId("ms")
                    .setContext(PipelineContext.newBuilder().setCorrelationId(correlationId))
                    .build()
            val limits = ExecutePipeline.ExecutionLimits(100, 1_000, 30, 300, 8 * 1024 * 1024)

            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            val worker = LoggerFactory.getLogger("org.tatrman.worker.mssql") as Logger
            val before = worker.level
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            root.addAppender(lines)
            worker.level = level
            try {
                val batches = ExecutePipeline(pool, translator, limits).execute(request).toList()
                return lines.list.toList() to batches
            } finally {
                worker.level = before
                root.detachAppender(lines)
            }
        }

        fun unparsed(request: UnparseRequest): UnparseResponse =
            UnparseResponse
                .newBuilder()
                .setOutput(SQL)
                .setContext(
                    request.context.toBuilder().addParameters(
                        ParameterBinding
                            .newBuilder()
                            .setName("region")
                            .setType("text")
                            .setValue(Value.newBuilder().setStringValue(MARK)),
                    ),
                ).build()
    }
}
