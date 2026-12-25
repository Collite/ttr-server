// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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

/** CREATE on a real PostgreSQL, which refuses every statement of a transaction after one has failed. */
class DbCreateSpec :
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
                    MoveOptions.newBuilder().setDbWriteMode(DbWriteMode.CREATE).build(),
                ),
            )

        infix fun Either<CharonError, MoveResult>.shouldFailWith(code: String) {
            shouldBeInstanceOf<Either.Left<CharonError>>()
            withClue(value.humanMessage) { value.code shouldBe code }
        }

        "CREATE makes a table that does not exist" {
            val result = move()
            withClue(result) { result.shouldBeInstanceOf<Either.Right<MoveResult>>() }
            count("orders") shouldBe 2L
        }

        "CREATE on an existing table is a failed precondition" {
            sql("CREATE TABLE orders (id bigint, region text)")
            move() shouldFailWith "db_write_precondition"
            count("orders") shouldBe 0L
        }

        "CREATE on a table that may not be read is not taken for a missing one" {
            sql("CREATE TABLE orders (id bigint, region text); INSERT INTO orders VALUES (0, 'west')")
            sql("DROP ROLE IF EXISTS mover; CREATE ROLE mover LOGIN PASSWORD 'mover'")
            sql("GRANT SELECT ON source TO mover; GRANT CREATE ON SCHEMA public TO mover")
            val connections = HikariConnectionProvider()
            try {
                val result = move(warehouse.copy(username = "mover", password = "mover"), connections)
                result shouldFailWith "endpoint_unavailable"
                withClue(result) { result.toString() shouldContain "permission denied" }
            } finally {
                connections.close()
            }
            count("orders") shouldBe 1L
        }
    })
