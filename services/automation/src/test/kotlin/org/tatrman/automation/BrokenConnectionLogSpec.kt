// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.slf4j.LoggerFactory
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.workflow.AdmissionRefusals
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/** What the log says of a connection that breaks: one line, the service's, with the error's class and its SQLSTATE. */
class BrokenConnectionLogSpec :
    StringSpec({

        "a statement on a plain connection" {
            pooled().use { pool ->
                val token = JWT.create().withClaim("azp", "app").sign(Algorithm.none())
                val caller = Caller("sub", "ann", emptySet(), TokenKind.PERSON, token)
                val lines =
                    logOf { AdmissionRefusals(pool).record(caller, AdmissionRefusals.Asked("r-1", "w"), "refused") }

                reportedOnce(lines)
            }
        }

        "a refusal's key is in no line, also when the database quotes it" {
            val secret = "SO-4711"
            val driver = mockk<DataSource>()
            every { driver.connection } throws SQLException("invalid input: {\"order\": \"$secret\"}", "22P02")
            val token = JWT.create().withClaim("azp", "app").sign(Algorithm.none())
            val caller = Caller("sub", "ann", emptySet(), TokenKind.PERSON, token)
            val key = JsonObject(mapOf("order" to JsonPrimitive(secret)))
            val asked = AdmissionRefusals.Asked("r-1", "w", key)
            val lines = logOf { AdmissionRefusals(driver).record(caller, asked, "refused") }

            val line = lines.single()
            line.formattedMessage shouldContain "sqlstate=22P02"
            for (text in listOf(line.formattedMessage, line.throwableProxy?.let(ThrowableProxyUtil::asString))) {
                text.orEmpty() shouldNotContain secret
            }
        }

        "the readiness probe's question: the first no is reported, and then each change of the answer" {
            val broken = AtomicBoolean(true)
            onLedger(broken) { ledger ->
                val answers = mutableListOf<Boolean>()

                reportedOnce(logOf { repeat(3) { answers += ledger.ping() } })
                broken.set(false)
                val again = logOf { repeat(3) { answers += ledger.ping() } }
                again.count { "answers again" in it.formattedMessage } shouldBe 1
                again.none { "sqlstate=" in it.formattedMessage } shouldBe true
                broken.set(true)
                reportedOnce(logOf { repeat(3) { answers += ledger.ping() } })

                answers shouldBe listOf(false, false, false, true, true, true, false, false, false)
            }
        }

        "probes that ask at once report the first no once" {
            val threads = 8
            val pool = Executors.newFixedThreadPool(threads)
            try {
                repeat(20) {
                    onLedger(AtomicBoolean(true)) { ledger ->
                        val together = CyclicBarrier(threads)
                        val lines =
                            logOf {
                                val asked =
                                    List(threads) {
                                        pool.submit<Boolean> {
                                            together.await()
                                            ledger.ping()
                                        }
                                    }
                                asked.map { it.get(20, TimeUnit.SECONDS) } shouldBe List(threads) { false }
                            }
                        reportedOnce(lines)
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }) {
    private companion object {
        fun reportedOnce(lines: List<ILoggingEvent>) {
            lines.filter { it.loggerName.startsWith("com.zaxxer.hikari.pool.ProxyConnection") }.shouldBeEmpty()
            val line = lines.single { "sqlstate=" in it.formattedMessage }
            line.loggerName shouldStartWith "org.tatrman.automation"
            line.formattedMessage shouldContain "SQLException sqlstate=08006"
        }

        /** A ledger of a service that has just started. */
        fun onLedger(
            broken: AtomicBoolean,
            block: (Ledger) -> Unit,
        ) = pooled(broken).use { pool ->
            val before = TransactionManager.defaultDatabase
            TransactionManager.defaultDatabase = Database.connect(pool)
            try {
                block(Ledger(Duration.ofMinutes(1)))
            } finally {
                TransactionManager.defaultDatabase = before
            }
        }

        /** A real pool whose driver gives connections that break at their first statement while [broken] says so. */
        fun pooled(broken: AtomicBoolean = AtomicBoolean(true)): HikariDataSource {
            val statement = mockk<PreparedStatement>(relaxed = true)
            every { statement.executeQuery().next() } returns true

            fun prepared(): PreparedStatement =
                if (broken.get()) throw SQLException("connection lost", "08006") else statement

            val connection = mockk<Connection>(relaxed = true)
            every { connection.isValid(any()) } returns true
            every { connection.metaData.url } returns "jdbc:postgresql://nowhere/ledger"
            every { connection.prepareStatement(any()) } answers { prepared() }
            every { connection.prepareStatement(any(), any<Int>()) } answers { prepared() }
            val driver = mockk<DataSource>(relaxed = true)
            every { driver.connection } returns connection
            return HikariDataSource(
                HikariConfig().apply {
                    dataSource = driver
                    maximumPoolSize = 1
                },
            )
        }

        /** Every line of the process meanwhile, whatever its logger, at the levels of the packaged configuration. */
        fun logOf(work: () -> Unit): List<ILoggingEvent> {
            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            root.addAppender(lines)
            try {
                work()
                return lines.list.filterNot { it.loggerName.startsWith("io.mockk") }
            } finally {
                root.detachAppender(lines)
            }
        }
    }
}
