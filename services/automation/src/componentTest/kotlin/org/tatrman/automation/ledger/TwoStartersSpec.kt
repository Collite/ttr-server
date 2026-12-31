// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.migrateLedger
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/** Two replicas that start at the same moment migrate the ledger once, and both come up. */
class TwoStartersSpec :
    StringSpec({
        "a replica that waited for the other's migrations does not run them again" {
            LedgerTestDb.asSuperuser { it.execute("CREATE DATABASE two_starters") }
            val plain = LedgerTestDb.dataSource("two_starters", "automation", "automation")
            migrateTo17(plain)

            servicePool("two_starters").use { first ->
                servicePool("two_starters").use { second ->
                    plain.connection.use { holder ->
                        // V18 alters automation.runs, so the starter that got the lock stops there while this reads it.
                        holder.autoCommit = false
                        holder.createStatement().use { it.execute("LOCK TABLE automation.runs IN ACCESS SHARE MODE") }
                        val starts = listOf(first, second).map { CompletableFuture.supplyAsync { migrateLedger(it) } }
                        try {
                            eventually(30.seconds) {
                                sessions("wait_event_type = 'Lock' AND query ILIKE '%ALTER TABLE%'") shouldBe 1
                                sessions("state LIKE 'idle%' AND query ILIKE '%pg_try_advisory%'") shouldBe 1
                            }
                        } finally {
                            holder.rollback()
                        }
                        // V18…V32 and V35 by one of them, nothing by the other.
                        starts.map { it.get(60, TimeUnit.SECONDS) } shouldContainExactlyInAnyOrder listOf(16, 0)
                    }
                    // A process that ends between two commits would leave a migration without its row.
                    plain.connection.use { c ->
                        c.createStatement().use { statement ->
                            statement
                                .executeQuery(
                                    "SELECT h.xmin = t.xmin FROM automation.flyway_schema_history h, pg_class t " +
                                        "WHERE h.version = '20' AND t.oid = 'automation.bundle_files'::regclass",
                                ).use {
                                    it.next()
                                    withClue("V20 and its row are one transaction") { it.getBoolean(1) shouldBe true }
                                }
                        }
                    }
                    isolations(first) shouldBe setOf("repeatable read")
                    isolations(second) shouldBe setOf("repeatable read")
                }
            }
        }

        "a migration that fails leaves the pool its own isolation" {
            LedgerTestDb.asSuperuser { it.execute("CREATE DATABASE two_starters_failed") }
            val plain = LedgerTestDb.dataSource("two_starters_failed", "automation", "automation")
            migrateTo17(plain)
            plain.connection.use { c ->
                c.createStatement().use { it.execute("ALTER TABLE automation.runs ADD COLUMN client text") }
            }
            servicePool("two_starters_failed").use { pool ->
                shouldThrow<FlywayException> { migrateLedger(pool) }.message shouldContain "V18"
                isolations(pool) shouldBe setOf("repeatable read")
            }
        }

        "two replicas on an empty database both come up" {
            LedgerTestDb.asSuperuser { it.execute("CREATE DATABASE two_starters_empty") }
            servicePool("two_starters_empty").use { first ->
                servicePool("two_starters_empty").use { second ->
                    val starts = listOf(first, second).map { CompletableFuture.supplyAsync { migrateLedger(it) } }
                    starts.sumOf { it.get(60, TimeUnit.SECONDS) } shouldBe 32
                }
            }
        }
    })

/** The service's own pool as it is configured, on another database: a [LedgerTestDb.db] would re-point Exposed. */
private fun servicePool(database: String): HikariDataSource {
    val config = HikariConfig()
    (LedgerTestDb.db.getDataSource() as HikariDataSource).copyStateTo(config)
    config.poolName = database
    config.jdbcUrl = config.jdbcUrl.substringBeforeLast('/') + "/$database"
    return HikariDataSource(config)
}

private fun migrateTo17(source: DataSource) {
    Flyway
        .configure()
        .dataSource(source)
        .schemas("automation")
        .target("17")
        .load()
        .migrate()
}

/** What the server says on every connection of [pool], all of them taken at once: the service counts on it. */
private fun isolations(pool: HikariDataSource): Set<String> {
    val all = List(pool.maximumPoolSize) { pool.connection }
    try {
        return all.mapTo(mutableSetOf()) { c ->
            c.createStatement().use { statement ->
                statement.executeQuery("SHOW transaction_isolation").use {
                    it.next()
                    it.getString(1)
                }
            }
        }
    } finally {
        all.forEach { it.close() }
    }
}

private fun sessions(condition: String): Int {
    var count = 0
    LedgerTestDb.asSuperuser { statement ->
        statement
            .executeQuery("SELECT count(*) FROM pg_stat_activity WHERE datname = 'two_starters' AND $condition")
            .use {
                it.next()
                count = it.getInt(1)
            }
    }
    return count
}
