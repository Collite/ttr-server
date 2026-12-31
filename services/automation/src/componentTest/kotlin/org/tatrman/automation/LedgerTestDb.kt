// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.testkit.containers.withMemoryLimit
import shared.libs.db.common.DatabaseConnection
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import javax.sql.DataSource

/**
 * One Postgres for the component specs, migrated once by the service's own [migrateLedger] (so the specs test
 * the bootstrap's Flyway configuration, not a copy). `postgres:18` = the major the clusters' CNPG images run;
 * Each spec calls [reset] for a clean ledger.
 */
object LedgerTestDb {
    private val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            .withDatabaseName("automation")
            .withUsername("automation")
            .withPassword("automation")
            .withMemoryLimit()
            .also { pg ->
                pg.start()
                Runtime.getRuntime().addShutdownHook(Thread { pg.stop() })
            }
    }

    /** The database as the service's configuration names it (`automation.db`). */
    val config: Config by lazy {
        ConfigFactory.parseString(
            """
            type = "POSTGRES"
            host = "${container.host}"
            port = "${container.firstMappedPort}"
            database = "automation"
            user = "automation"
            password = "automation"
            """.trimIndent(),
        )
    }

    val db: DatabaseConnection by lazy { DatabaseConnection(config).also { it.init() } }

    /**
     * A plain JDBC [DataSource] on the same server, for a spec that needs another role or database. Not a
     * [DatabaseConnection]: every one of those re-points Exposed's default database, and the other specs'
     * transactions would follow it.
     */
    fun dataSource(
        database: String,
        user: String,
        password: String,
    ): DataSource =
        PGSimpleDataSource().apply {
            setURL("jdbc:postgresql://${container.host}:${container.firstMappedPort}/$database")
            this.user = user
            this.password = password
        }

    /** Runs [block] as the container's superuser on the `postgres` database, autocommit (CREATE DATABASE needs it). */
    fun asSuperuser(block: (java.sql.Statement) -> Unit) =
        dataSource("postgres", "automation", "automation").connection.use { c ->
            c.autoCommit = true
            c.createStatement().use(block)
        }

    /** Ends every session of the ledger's database but the one with the process id [except]. */
    fun cutConnections(except: Int = 0) =
        asSuperuser {
            it.execute(
                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity " +
                    "WHERE datname = 'automation' AND pid <> $except",
            )
        }

    /** The database refuses every session while [block] runs, and ends those it has. */
    fun outage(block: () -> Unit) {
        asSuperuser { it.execute("ALTER DATABASE automation ALLOW_CONNECTIONS false") }
        try {
            cutConnections()
            block()
        } finally {
            asSuperuser { it.execute("ALTER DATABASE automation ALLOW_CONNECTIONS true") }
        }
    }

    /** How many migrations the first migrate applied — the schema spec's "clean database" evidence. */
    val firstMigration: Int by lazy { migrateLedger(db) }

    fun ready(): DatabaseConnection {
        firstMigration
        return db
    }

    /** Every row of every table of [ledger], as PostgreSQL writes it. A table that comes later is in it by itself. */
    fun everything(ledger: DataSource = ready().getDataSource()): Map<String, List<JsonObject>> =
        ledger.readCommitted { c ->
            c
                .query(
                    "SELECT table_name FROM information_schema.tables " +
                        "WHERE table_schema = 'automation' AND table_type = 'BASE TABLE' ORDER BY 1",
                ) { it.getString(1) }
                .associateWith { table ->
                    c.query("SELECT to_jsonb(t)::text FROM automation.\"$table\" t") {
                        Json.parseToJsonElement(it.getString(1)).jsonObject
                    }
                }
        }

    /**
     * A replica with the number of days of [ledger] ran all the time until [now]: without it a jump of a case's clock
     * is a time in which the service was off, and the number's seven days begin later by it.
     */
    fun ranUntil(
        now: Instant,
        ledger: DataSource = ready().getDataSource(),
    ) {
        ledger.readCommitted { c ->
            c.exec("UPDATE automation.protocol_retention SET seen = ?", now.atOffset(ZoneOffset.UTC))
        }
    }

    /** Empties the ledger. The retention opt-in lets the TRUNCATE past run_protocol's guard. */
    fun reset() {
        ready()
        transaction {
            exec("SET LOCAL automation.retention = 'on'")
            exec(
                "TRUNCATE automation.bundles, automation.runs, automation.run_outputs, automation.run_evaluations, " +
                    "automation.program_windows, automation.approvals, automation.batches, automation.batch_rows, " +
                    "automation.run_protocol, automation.admission_refusals, automation.switches, " +
                    "automation.checks, automation.protocol_retention CASCADE",
            )
        }
    }
}

/** A clock the specs move by hand — the claim's abandonment is a function of `now`. */
class MutableClock(
    var now: Instant,
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = now
}
