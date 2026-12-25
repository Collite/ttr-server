// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import org.tatrman.charon.core.AllowList
import org.tatrman.charon.core.CharonError
import org.tatrman.charon.core.CharonMoveExecutor
import org.tatrman.charon.core.ConnectionHandle
import org.tatrman.charon.core.ConnectionRegistry
import org.tatrman.charon.core.DbDialect
import org.tatrman.charon.core.Either
import org.tatrman.charon.core.HikariConnectionProvider
import org.tatrman.charon.core.MoveRpc
import org.tatrman.charon.core.Plan
import org.tatrman.testkit.containers.Containers
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.DbWriteMode
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.MoveResult
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** What a move into a table answers, against what a real PostgreSQL holds afterwards. */
class DbCommitAnswerSpec :
    StringSpec({
        val pg = Containers.postgres()
        val provider = HikariConnectionProvider()
        lateinit var warehouse: ConnectionHandle

        fun sql(text: String) = provider.open(warehouse).use { c -> c.createStatement().use { it.execute(text) } }

        fun count(table: String): Long =
            provider.open(warehouse).use { c ->
                c.createStatement().use { s ->
                    s.executeQuery("SELECT count(*) FROM $table").use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }

        beforeSpec {
            pg.start()
            warehouse =
                ConnectionHandle(
                    id = "warehouse",
                    dialect = DbDialect.POSTGRES,
                    jdbcUrl = pg.jdbcUrl,
                    username = pg.username,
                    password = pg.password,
                    allow = AllowList(read = true, write = true, schemas = setOf("public")),
                    poolMax = 2,
                )
            sql("CREATE TABLE source (id bigint, region text); INSERT INTO source VALUES (1, 'north'), (2, 'south')")
        }
        beforeTest { sql("DROP TABLE IF EXISTS orders") }
        afterSpec {
            provider.close()
            pg.stop()
        }

        fun table(name: String): Location =
            Location
                .newBuilder()
                .setDbTable(
                    DbTable
                        .newBuilder()
                        .setConnectionId("warehouse")
                        .setSchema("public")
                        .setTable(name),
                ).build()

        fun move(
            mode: DbWriteMode,
            connection: ConnectionHandle = warehouse,
            connections: HikariConnectionProvider = provider,
        ): Either<CharonError, MoveResult> =
            CharonMoveExecutor(
                s3Client = mockk(),
                redisOps = mockk(relaxed = true),
                connectionRegistry = ConnectionRegistry.of(listOf(connection)),
                dbProvider = connections,
            ).copy(
                Plan(
                    MoveRpc.COPY,
                    table("source"),
                    table("orders"),
                    MoveOptions.newBuilder().setDbWriteMode(mode).build(),
                ),
            )

        fun appendLosingTheSession(
            commitArrives: Boolean,
            answer: String? = null,
        ): Either<CharonError, MoveResult> =
            CommitCutter(pg.host, pg.getMappedPort(5432), commitArrives, answer).use { cutter ->
                val url = "jdbc:postgresql://127.0.0.1:${cutter.port}/${pg.databaseName}?sslmode=disable"
                val connections = HikariConnectionProvider()
                try {
                    move(DbWriteMode.APPEND, warehouse.copy(jdbcUrl = url), connections)
                        .also { withClue("the commit was cut") { cutter.cut shouldBe true } }
                } finally {
                    connections.close()
                }
            }

        infix fun Either<CharonError, MoveResult>.shouldFailWith(code: String) {
            shouldBeInstanceOf<Either.Left<CharonError>>()
            withClue(value.humanMessage) { value.code shouldBe code }
        }

        "an append whose commit the database refuses says that it was refused" {
            sql("CREATE TABLE orders (id bigint, region text, UNIQUE (region) DEFERRABLE INITIALLY DEFERRED)")
            sql("INSERT INTO orders VALUES (0, 'north')")
            val result = move(DbWriteMode.APPEND)
            count("orders") shouldBe 1L
            result shouldFailWith "write_refused"
        }

        "an append whose row the database refuses says that it was refused" {
            sql("CREATE TABLE orders (id bigint, region text CHECK (region <> 'south'))")
            val result = move(DbWriteMode.APPEND)
            count("orders") shouldBe 0L
            result shouldFailWith "write_refused"
        }

        "an append whose session the server ends at the commit is unknown" {
            sql(
                "CREATE TABLE orders (id bigint, region text); " +
                    "CREATE OR REPLACE FUNCTION end_session() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN PERFORM pg_terminate_backend(pg_backend_pid()); PERFORM pg_sleep(5); RETURN NULL; END'; " +
                    "CREATE CONSTRAINT TRIGGER end_session AFTER INSERT ON orders " +
                    "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION end_session()",
            )
            val result = move(DbWriteMode.APPEND)
            count("orders") shouldBe 0L
            result shouldFailWith "commit_outcome_unknown"
        }

        "an append that was committed, with the answer lost, is never called not started" {
            sql("CREATE TABLE orders (id bigint, region text)")
            val result = appendLosingTheSession(commitArrives = true)
            count("orders") shouldBe 2L
            result shouldFailWith "commit_outcome_unknown"
        }

        "an append that was committed, with a pooler's plain error for the lost server, is never called refused" {
            sql("CREATE TABLE orders (id bigint, region text)")
            val result = appendLosingTheSession(commitArrives = true, answer = "08P01")
            count("orders") shouldBe 2L
            result shouldFailWith "commit_outcome_unknown"
        }

        "an append that was committed with a trigger's own warning of that code is never called refused" {
            sql(
                "CREATE TABLE orders (id bigint, region text); " +
                    "CREATE OR REPLACE FUNCTION warn() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN RAISE WARNING ''mine'' USING ERRCODE = ''25P01''; RETURN NULL; END'; " +
                    "CREATE CONSTRAINT TRIGGER warn AFTER INSERT ON orders " +
                    "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION warn()",
            )
            val result = move(DbWriteMode.APPEND)
            count("orders") shouldBe 2L
            result shouldFailWith "commit_outcome_unknown"
        }

        "an append whose session ends among the rows is unavailable, and nothing is stored" {
            sql(
                "CREATE TABLE orders (id bigint, region text); " +
                    "CREATE OR REPLACE FUNCTION end_now() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN PERFORM pg_terminate_backend(pg_backend_pid()); PERFORM pg_sleep(5); RETURN NEW; END'; " +
                    "CREATE TRIGGER end_now BEFORE INSERT ON orders FOR EACH ROW EXECUTE FUNCTION end_now()",
            )
            val result = move(DbWriteMode.APPEND)
            count("orders") shouldBe 0L
            result shouldFailWith "endpoint_unavailable"
        }

        "an append whose commit never arrived gets the same answer, because nobody can tell" {
            sql("CREATE TABLE orders (id bigint, region text)")
            val result = appendLosingTheSession(commitArrives = false)
            count("orders") shouldBe 0L
            result shouldFailWith "commit_outcome_unknown"
        }
    })

/**
 * Stands between the driver and the database, and ends the session at the first COMMIT, before it or after it. With
 * [answer], the client is first told an ERROR with that SQLSTATE, as a pooler may do when it has lost the server.
 */
private class CommitCutter(
    private val host: String,
    private val databasePort: Int,
    private val commitArrives: Boolean,
    private val answer: String?,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val seen = AtomicBoolean(false)
    val port: Int = server.localPort
    val cut: Boolean get() = seen.get()

    init {
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                val database = Socket(host, databasePort)
                val committing = AtomicBoolean(false)
                pump(client, database) { text ->
                    if ("COMMIT" !in text || !seen.compareAndSet(false, true)) return@pump true
                    committing.set(true)
                    commitArrives
                }
                // The database answers a COMMIT when it is carried out: that answer is dropped, and the session with it.
                pump(database, client) {
                    if (committing.get()) answer?.let { client.getOutputStream().write(error(it)) }
                    !committing.get()
                }
            }
        }
    }

    /** An ErrorResponse of the PostgreSQL protocol: its fields end with a zero each, and one more ends the message. */
    private fun error(state: String): ByteArray {
        val fields = listOf("SERROR", "C$state", "Mserver conn crashed", "").joinToString("") { it + Char(0) }
        return ByteBuffer
            .allocate(fields.length + 5)
            .put('E'.code.toByte())
            .putInt(fields.length + 4)
            .put(fields.toByteArray())
            .array()
    }

    private fun pump(
        from: Socket,
        to: Socket,
        passes: (String) -> Boolean,
    ) = thread(isDaemon = true) {
        val buffer = ByteArray(65536)
        runCatching {
            while (true) {
                val n = from.getInputStream().read(buffer)
                if (n < 0 || !passes(String(buffer, 0, n, Charsets.ISO_8859_1))) break
                to.getOutputStream().write(buffer, 0, n)
                to.getOutputStream().flush()
            }
        }
        runCatching { from.close() }
        runCatching { to.close() }
    }

    override fun close() = server.close()
}
