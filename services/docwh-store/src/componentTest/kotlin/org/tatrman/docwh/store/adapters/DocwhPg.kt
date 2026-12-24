// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.store.CorpusStores
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import org.tatrman.testkit.containers.withMemoryLimit

/**
 * Disposable PostgreSQL with pgvector and Apache AGE from an explicitly selected local image.
 *
 * Without `-Pdocwh.postgres.image` the database specs are reported as skipped ([DocwhImageGate]), never as passed.
 * With `-Pdocwh.store.requireImage=true` (or `DOCWH_STORE_REQUIRE_IMAGE=true`) a missing image fails them instead.
 */
object DocwhPg {
    const val APP_ROLE = "docwh_store_test"
    const val APP_DB = "docwh_store_test"

    /** The selected image, or null when none is set. */
    val selectedImage: String? = System.getProperty("docwh.postgres.image")?.takeIf { it.isNotBlank() }

    /** Whether a missing image fails the database specs instead of skipping them. */
    val requireImage: Boolean = System.getProperty("docwh.store.requireImage") == "true"

    // Without an image the specs still construct their (never started) containers; the gate skips every test.
    private const val UNSET_IMAGE = "docwh-postgres-image-not-set"

    private val image: String by lazy {
        selectedImage ?: run {
            check(!requireImage) {
                "docwh.store.requireImage: set -Pdocwh.postgres.image to a reviewed local test image with pgvector " +
                    "and Apache AGE"
            }
            UNSET_IMAGE
        }
    }

    /** A container running Postgres with AGE preloaded ([preload] = true, the cluster's setting) or not. */
    fun container(preload: Boolean = true): GenericContainer<*> {
        val preloadArg = if (preload) " -c shared_preload_libraries=age" else ""
        return GenericContainer(DockerImageName.parse(image))
            .withMemoryLimit()
            .withImagePullPolicy { false }
            .withExposedPorts(5432)
            .withCommand(
                "bash",
                "-c",
                // UTF8 with the C locale — V5 counts code points with char_length
                "initdb -D /tmp/pgdata -U postgres --auth=trust -E UTF8 --locale=C >/dev/null && " +
                    "echo 'host all all 0.0.0.0/0 trust' >> /tmp/pgdata/pg_hba.conf && " +
                    "exec postgres -D /tmp/pgdata -c listen_addresses='*' -c fsync=off$preloadArg",
            ).waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 1))
            .withStartupTimeout(Duration.ofMinutes(2))
    }

    fun url(
        c: GenericContainer<*>,
        db: String,
    ) = "jdbc:postgresql://${c.host}:${c.getMappedPort(5432)}/$db"

    fun connect(
        c: GenericContainer<*>,
        db: String = "postgres",
        user: String = "postgres",
    ): Connection = DriverManager.getConnection(url(c, db), user, user)

    /**
     * Create the separate non-superuser role and database, then install the extensions and optionally grant AGE access.
     */
    fun provision(
        c: GenericContainer<*>,
        grantAgCatalog: Boolean = true,
    ) {
        connect(c).use { su ->
            su.createStatement().use {
                it.execute("CREATE ROLE $APP_ROLE LOGIN PASSWORD '$APP_ROLE'")
                it.execute("CREATE DATABASE $APP_DB OWNER $APP_ROLE")
            }
        }
        connect(c, APP_DB).use { su ->
            su.createStatement().use {
                it.execute("CREATE EXTENSION IF NOT EXISTS vector")
                it.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm")
                it.execute("CREATE EXTENSION IF NOT EXISTS age")
                if (grantAgCatalog) it.execute("GRANT USAGE ON SCHEMA ag_catalog TO $APP_ROLE")
            }
        }
    }

    /**
     * The app role's pool, built by the service's own factory with the AGE arm's
     * per-connection preamble (never a hand-run SET).
     */
    fun pool(
        c: GenericContainer<*>,
        maximumPoolSize: Int = 4,
    ): HikariDataSource =
        CorpusStores.pool(
            jdbcUrl = url(c, APP_DB),
            user = APP_ROLE,
            password = APP_ROLE,
            maximumPoolSize = maximumPoolSize,
            connectionInitSql = AgeSession.connectionInitSql(loadAge = false),
        )

    /** The app role's [pool] with every Flyway migration applied, as the service does (V6_1 creates the AGE graph). */
    fun appDatabase(c: GenericContainer<*>): Pair<HikariDataSource, Database> {
        val ds = pool(c)
        Flyway
            .configure()
            .dataSource(ds)
            .load()
            .migrate()
        return ds to Database.connect(ds)
    }

    /** Run a classpath SQL script in one transaction (as Flyway would; `SET LOCAL` needs one). */
    fun runScript(
        conn: Connection,
        resource: String,
    ) {
        val sql =
            requireNotNull(
                DocwhPg::class.java.classLoader.getResource(resource),
            ) { "missing $resource" }.readText()
        val auto = conn.autoCommit
        conn.autoCommit = false
        try {
            conn.createStatement().use { it.execute(sql) }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = auto
        }
    }
}
