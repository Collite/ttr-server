// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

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

/** An append into a table whose deferred trigger decides when the transaction commits, on a real PostgreSQL. */
class DbAppendCommitSpec :
    StringSpec({
        val pg = Containers.postgres()
        val provider = HikariConnectionProvider()
        lateinit var warehouse: ConnectionHandle

        fun sql(text: String) = provider.open(warehouse).use { c -> c.createStatement().use { it.execute(text) } }

        fun count(): Long =
            provider.open(warehouse).use { c ->
                c.createStatement().use { s ->
                    s.executeQuery("SELECT count(*) FROM orders").use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }

        fun atCommit(body: String) =
            sql(
                "DROP TABLE IF EXISTS orders; CREATE TABLE orders (id bigint, region text); " +
                    "CREATE OR REPLACE FUNCTION at_commit() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN ${body.replace("'", "''")} RETURN NULL; END'; " +
                    "CREATE CONSTRAINT TRIGGER at_commit AFTER INSERT ON orders " +
                    "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION at_commit()",
            )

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

        fun append(): Either<CharonError, MoveResult> =
            CharonMoveExecutor(
                s3Client = mockk(),
                redisOps = mockk(relaxed = true),
                connectionRegistry = ConnectionRegistry.of(listOf(warehouse)),
                dbProvider = provider,
            ).copy(
                Plan(
                    MoveRpc.COPY,
                    table("source"),
                    table("orders"),
                    MoveOptions.newBuilder().setDbWriteMode(DbWriteMode.APPEND).build(),
                ),
            )

        fun refused(): CharonError.EndpointUnavailable {
            val result = append()
            count() shouldBe 0L
            result.shouldBeInstanceOf<Either.Left<CharonError>>()
            return result.value.shouldBeInstanceOf<CharonError.EndpointUnavailable>()
        }

        "an append that commits answers with its row count" {
            atCommit("RAISE WARNING 'looked at';")
            val result = append()
            result.shouldBeInstanceOf<Either.Right<MoveResult>>()
            result.value.rowCount shouldBe 2L
            count() shouldBe 2L
        }

        // The driver sends such a COMMIT a second time; it finds no transaction, and the database calls that a success.
        "an append whose commit is refused with 26000 is an error, never a row count" {
            atCommit("RAISE EXCEPTION 'refused at commit' USING ERRCODE = '26000';")
            refused().toString() shouldContain "refused the commit"
        }

        "an append whose commit is refused with 23505 is an error that says why" {
            atCommit("RAISE EXCEPTION 'refused at commit' USING ERRCODE = '23505';")
            refused().toString() shouldContain "refused at commit"
        }
    })
