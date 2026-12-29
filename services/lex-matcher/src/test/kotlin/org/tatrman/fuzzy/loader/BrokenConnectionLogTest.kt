// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.loader

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.slf4j.LoggerFactory
import org.tatrman.fuzzy.config.PostgresConfig
import org.tatrman.fuzzy.fetchSqlRows
import org.tatrman.meta.v1.MemberVocabulary
import org.tatrman.plan.v1.QualifiedName
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** What the log says of a connection that breaks: one line, the service's, with the error's class and its SQLSTATE. */
class BrokenConnectionLogTest :
    StringSpec({

        "a read plan on a connection that breaks" {
            pooled().use { pool ->
                val before = TransactionManager.defaultDatabase
                TransactionManager.defaultDatabase = Database.connect(pool)
                try {
                    val item =
                        MemberVocabulary
                            .newBuilder()
                            .setCategory("er.entity.store.state")
                            .setAttribute(QualifiedName.newBuilder().setNamespace("entity").setName("store.state"))
                            .setReadSql("SELECT id, state FROM store")
                            .build()
                    val client = mockk<MetadataServiceClient>()
                    coEvery { client.listMemberVocabularies(any()) } returns
                        MemberVocabularyListing.Listed(listOf(item))
                    val dialect = PostgresConfig("h", 1, "db", "u", "p")
                    val source = MetadataLoaderSource(client, dialect, "", ::fetchSqlRows)

                    val line = logOf { source.loadNextCache() }.single(::reportsTheFailure)

                    line.loggerName shouldBe MetadataLoaderSource::class.java.name
                    line.formattedMessage shouldContain "SQLException sqlstate=08006"
                } finally {
                    TransactionManager.defaultDatabase = before
                }
            }
        }
    }) {
    private companion object {
        const val LOST = "connection lost"

        fun reportsTheFailure(line: ILoggingEvent): Boolean =
            LOST in line.formattedMessage || LOST in ThrowableProxyUtil.asString(line.throwableProxy).orEmpty()

        /** A real pool whose driver gives a connection that breaks at its first statement. */
        fun pooled(): HikariDataSource {
            val broken = SQLException(LOST, "08006")
            val connection = mockk<Connection>(relaxed = true)
            every { connection.isValid(any()) } returns true
            every { connection.metaData.url } returns "jdbc:postgresql://nowhere/warehouse"
            every { connection.prepareStatement(any()) } throws broken
            every { connection.prepareStatement(any(), any<Int>()) } throws broken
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
        suspend fun logOf(work: suspend () -> Unit): List<ILoggingEvent> {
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
