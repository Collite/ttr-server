// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon

import io.kotest.assertions.withClue
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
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
import org.tatrman.testkit.CiOnly
import org.tatrman.testkit.containers.Containers
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.DbWriteMode
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.MoveResult
import java.math.BigDecimal

/** Decimals between PostgreSQL and SQL Server, which always says how many digits a column has. */
@Tags("component")
@EnabledIf(CiOnly::class)
class SqlServerDecimalsComponentSpec :
    StringSpec({

        val postgres = Containers.postgres()
        val sqlServer = Containers.mssql()
        val provider = HikariConnectionProvider()
        lateinit var pg: ConnectionHandle
        lateinit var ms: ConnectionHandle

        fun sql(
            on: ConnectionHandle,
            vararg statements: String,
        ) = provider.open(on).use { c -> c.createStatement().use { s -> statements.forEach(s::execute) } }

        fun column(
            on: ConnectionHandle,
            query: String,
        ): List<String?> =
            provider.open(on).use { c ->
                c.createStatement().use { s ->
                    s.executeQuery(query).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
                }
            }

        fun amounts(
            on: ConnectionHandle,
            table: String,
        ): List<BigDecimal?> =
            column(on, "SELECT amount FROM $table ORDER BY id").map { it?.toBigDecimal()?.stripTrailingZeros() }

        fun digitsOf(
            on: ConnectionHandle,
            table: String,
        ): String? =
            column(
                on,
                "SELECT CONCAT(numeric_precision, ',', numeric_scale) FROM information_schema.columns " +
                    "WHERE table_name = '$table' AND column_name = 'amount'",
            ).single()

        fun numbers(vararg texts: String): List<BigDecimal?> = texts.map { it.toBigDecimal().stripTrailingZeros() }

        beforeSpec {
            postgres.start()
            sqlServer.start()
            pg =
                ConnectionHandle(
                    id = "pg",
                    dialect = DbDialect.POSTGRES,
                    jdbcUrl = postgres.jdbcUrl,
                    username = postgres.username,
                    password = postgres.password,
                    allow = AllowList(read = true, write = true, schemas = setOf("public")),
                    poolMax = 2,
                )
            ms =
                ConnectionHandle(
                    id = "ms",
                    dialect = DbDialect.MSSQL,
                    jdbcUrl =
                        "jdbc:sqlserver://${sqlServer.host}:${sqlServer.firstMappedPort};" +
                            "encrypt=false;trustServerCertificate=true",
                    username = sqlServer.username,
                    password = sqlServer.password,
                    allow = AllowList(read = true, write = true, schemas = setOf("dbo")),
                    poolMax = 2,
                )
        }

        afterSpec {
            provider.close()
            sqlServer.stop()
            postgres.stop()
        }

        fun place(
            on: ConnectionHandle,
            name: String,
        ): Location {
            val schema = if (on.dialect == DbDialect.MSSQL) "dbo" else "public"
            val table =
                DbTable
                    .newBuilder()
                    .setConnectionId(on.id)
                    .setSchema(schema)
                    .setTable(name)
            return Location.newBuilder().setDbTable(table).build()
        }

        fun copy(
            from: Location,
            to: Location,
            mode: DbWriteMode = DbWriteMode.CREATE,
        ): Either<CharonError, MoveResult> =
            CharonMoveExecutor(
                s3Client = mockk(),
                redisOps = mockk(relaxed = true),
                connectionRegistry = ConnectionRegistry.of(listOf(pg, ms)),
                dbProvider = provider,
            ).copy(Plan(MoveRpc.COPY, from, to, MoveOptions.newBuilder().setDbWriteMode(mode).build()))

        "amounts without declared digits arrive in SQL Server with their decimals" {
            sql(
                pg,
                "CREATE TABLE public.open_sales (id INT, amount NUMERIC)",
                "INSERT INTO public.open_sales VALUES (1, 1234.56), (2, -0.005), (3, NULL), (4, 12345678901234567890.5)",
                "CREATE TABLE public.ids (id INT, amount NUMERIC)",
                "INSERT INTO public.ids VALUES (1, 99999999999999999999999999999999999999)",
            )
            for ((table, digits) in mapOf("open_sales" to "38,18", "ids" to "38,0")) {
                withClue(table) {
                    val result = copy(place(pg, table), place(ms, table)).shouldBeInstanceOf<Either.Right<MoveResult>>()
                    result.value.messagesList.shouldBeEmpty()
                    amounts(ms, "dbo.$table") shouldContainExactly amounts(pg, "public.$table")
                    digitsOf(ms, table) shouldBe digits
                }
            }
        }

        "an amount that is too large for a column of SQL Server is refused, and nothing is written" {
            sql(
                pg,
                "CREATE TABLE public.large (id INT, amount NUMERIC(10,2))",
                "INSERT INTO public.large VALUES (1, 1.5), (2, 12345678.25)",
            )
            sql(ms, "CREATE TABLE dbo.narrow (id INT, amount DECIMAL(5,2))")
            copy(place(pg, "large"), place(ms, "narrow"), DbWriteMode.APPEND)
                .shouldBeInstanceOf<Either.Left<CharonError>>()
                .value.code shouldBe "write_refused"
            amounts(ms, "dbo.narrow").shouldBeEmpty()
        }

        "decimals of SQL Server keep their declared digits" {
            sql(
                ms,
                "CREATE TABLE dbo.plain (id INT, amount DECIMAL)",
                "INSERT INTO dbo.plain VALUES (1, 1234)",
                "CREATE TABLE dbo.coins (id INT, amount MONEY)",
                "INSERT INTO dbo.coins VALUES (1, 1234.5678)",
                "CREATE TABLE dbo.fine (id INT, amount DECIMAL(24,4))",
                "INSERT INTO dbo.fine VALUES (1, 1234.5678), (1, 0.0001)",
                "CREATE VIEW dbo.total AS SELECT id, SUM(amount) AS amount FROM dbo.fine GROUP BY id",
            )
            val expected =
                mapOf(
                    "plain" to ("18,0" to "1234"),
                    "coins" to ("19,4" to "1234.5678"),
                    "total" to ("38,4" to "1234.5679"),
                )
            for ((table, digitsAndAmount) in expected) {
                withClue(table) {
                    val result = copy(place(ms, table), place(pg, table)).shouldBeInstanceOf<Either.Right<MoveResult>>()
                    result.value.messagesList.shouldBeEmpty()
                    digitsOf(pg, table) shouldBe digitsAndAmount.first
                    amounts(pg, "public.$table") shouldContainExactly numbers(digitsAndAmount.second)
                }
            }
        }
    })
