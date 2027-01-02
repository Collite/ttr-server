// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon

import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.grpc.Status
import io.mockk.every
import io.mockk.mockk
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.DecimalVector
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.pojo.ArrowType
import org.tatrman.charon.core.AllowList
import org.tatrman.charon.core.CharonError
import org.tatrman.charon.core.CharonMoveExecutor
import org.tatrman.charon.core.ConnectionHandle
import org.tatrman.charon.core.ConnectionRegistry
import org.tatrman.charon.core.DbConnectionProvider
import org.tatrman.charon.core.DbDialect
import org.tatrman.charon.core.Either
import org.tatrman.charon.core.HikariConnectionProvider
import org.tatrman.charon.core.MoveRpc
import org.tatrman.charon.core.Plan
import org.tatrman.charon.core.toStatus
import org.tatrman.common.v1.Severity
import org.tatrman.testkit.containers.Containers
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.DbWriteMode
import org.tatrman.transfer.v1.DescribeResult
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.MoveResult
import org.tatrman.transfer.v1.SeaweedBlob
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CopyObjectRequest
import software.amazon.awssdk.services.s3.model.CopyObjectResponse
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectResponse
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.sql.Connection
import java.sql.Statement

/**
 * PostgreSQL does not say how many decimals a column has that is `numeric` alone, or that a view computes. Charon looks
 * at its amounts first: none is changed without a word, and what was copied right before keeps its type.
 */
@Tags("component")
class OpenDecimalsComponentSpec :
    StringSpec({

        val pg = Containers.postgres()
        val provider = HikariConnectionProvider()
        lateinit var shop: ConnectionHandle

        fun sql(vararg statements: String) =
            provider.open(shop).use { c -> c.createStatement().use { s -> statements.forEach(s::execute) } }

        fun column(query: String): List<String?> =
            provider.open(shop).use { c ->
                c.createStatement().use { s ->
                    s.executeQuery(query).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
                }
            }

        fun amounts(table: String): List<BigDecimal?> =
            column("SELECT amount FROM public.$table ORDER BY id").map { it?.toBigDecimal()?.stripTrailingZeros() }

        fun typeIn(table: String): String =
            column(
                "SELECT format_type(atttypid, atttypmod) FROM pg_attribute " +
                    "WHERE attrelid = 'public.$table'::regclass AND attname = 'amount'",
            ).single()!!

        fun numbers(vararg texts: String): List<BigDecimal?> = texts.map { it.toBigDecimal().stripTrailingZeros() }

        beforeSpec {
            pg.start()
            shop =
                ConnectionHandle(
                    id = "shop",
                    dialect = DbDialect.POSTGRES,
                    jdbcUrl = pg.jdbcUrl,
                    username = pg.username,
                    password = pg.password,
                    allow = AllowList(read = true, write = true, schemas = setOf("public")),
                    poolMax = 2,
                )
            sql(
                "CREATE TABLE public.sales (id INT, amount NUMERIC(24,4))",
                "INSERT INTO public.sales VALUES (1, 1234.56), (2, 0.40), (3, 2.5)",
                "CREATE TABLE public.open_sales (id INT, amount NUMERIC)",
                "INSERT INTO public.open_sales VALUES (1, 1234.56), (2, 0.40), (3, 2.5), (4, NULL)",
            )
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
                        .setConnectionId("shop")
                        .setSchema("public")
                        .setTable(name),
                ).build()

        fun executor(
            s3: S3Client = mockk(),
            connections: DbConnectionProvider = provider,
        ) = CharonMoveExecutor(
            s3Client = s3,
            redisOps = mockk(relaxed = true),
            connectionRegistry = ConnectionRegistry.of(listOf(shop)),
            dbProvider = connections,
        )

        fun copy(
            from: String,
            to: String,
            mode: DbWriteMode = DbWriteMode.CREATE,
            connections: DbConnectionProvider = provider,
        ): Either<CharonError, MoveResult> =
            executor(connections = connections).copy(
                Plan(MoveRpc.COPY, table(from), table(to), MoveOptions.newBuilder().setDbWriteMode(mode).build()),
            )

        fun copied(
            from: String,
            to: String,
            mode: DbWriteMode = DbWriteMode.CREATE,
        ): MoveResult =
            withClue("$from to $to") { copy(from, to, mode).shouldBeInstanceOf<Either.Right<MoveResult>>().value }

        fun refused(
            from: String,
            to: String,
            mode: DbWriteMode = DbWriteMode.CREATE,
        ): CharonError =
            withClue("$from to $to") { copy(from, to, mode).shouldBeInstanceOf<Either.Left<CharonError>>().value }

        fun fingerprintOf(from: String): String =
            executor()
                .describe(Plan(MoveRpc.DESCRIBE, table(from), null, MoveOptions.getDefaultInstance()))
                .shouldBeInstanceOf<Either.Right<DescribeResult>>()
                .value.schemaFingerprint

        fun warningOf(result: MoveResult): String {
            val warning = result.messagesList.single()
            warning.severity shouldBe Severity.WARNING
            warning.code shouldBe "numeric_scale_rounded"
            warning.humanMessage shouldContain "'amount'"
            return warning.humanMessage
        }

        "a column that is `numeric` alone keeps its decimals" {
            val result = copied("open_sales", "open_copy")
            amounts("open_copy") shouldContainExactly numbers("1234.56", "0.4", "2.5") + null
            typeIn("open_copy") shouldBe "numeric(38,18)"
            result.messagesList.shouldBeEmpty()
            result.schemaFingerprint shouldBe fingerprintOf("open_sales")
        }

        "computed columns of a view, and a domain, keep their decimals" {
            sql("CREATE DOMAIN public.money_amount AS NUMERIC")
            val computed =
                mapOf(
                    "SUM(amount)" to listOf("1234.56", "0.4", "2.5"),
                    "AVG(amount)" to listOf("1234.56", "0.4", "2.5"),
                    "SUM(amount * 1.21)" to listOf("1493.8176", "0.484", "3.025"),
                    "COALESCE(SUM(amount), 0)" to listOf("1234.56", "0.4", "2.5"),
                    "ROUND(SUM(amount), 1)" to listOf("1234.6", "0.4", "2.5"),
                    "SUM(amount)::public.money_amount" to listOf("1234.56", "0.4", "2.5"),
                )
            computed.entries.forEachIndexed { i, (expression, expected) ->
                sql("CREATE VIEW public.view_$i AS SELECT id, $expression AS amount FROM public.sales GROUP BY id")
                withClue(expression) {
                    copied("view_$i", "view_copy_$i").messagesList.shouldBeEmpty()
                    amounts("view_copy_$i") shouldContainExactly numbers(*expected.toTypedArray())
                }
            }
        }

        "a declared column stays as it is" {
            sql(
                "CREATE TABLE public.declared_38 (id INT, amount NUMERIC(38))",
                "INSERT INTO public.declared_38 VALUES (1, 99999999999999999999999999999999999999)",
                "CREATE TABLE public.declared_50 (id INT, amount NUMERIC(50,10))",
                "INSERT INTO public.declared_50 VALUES (1, 1234567890123456789012345678.0123456789)",
            )
            for ((from, type) in mapOf("sales" to "24,4", "declared_38" to "38,0", "declared_50" to "38,10")) {
                copied(from, "${from}_same").messagesList.shouldBeEmpty()
                amounts("${from}_same") shouldContainExactly amounts(from)
                typeIn("${from}_same") shouldBe "numeric($type)"
            }
        }

        "whole amounts of up to 38 digits are copied as before, into an older copy too" {
            sql(
                "CREATE TABLE public.ids (id INT, amount NUMERIC)",
                "INSERT INTO public.ids VALUES (1, 99999999999999999999999999999999999999), (2, 5.00), (3, NULL)",
                "CREATE TABLE public.old_ids (id INT, amount NUMERIC(38,0))",
            )
            copied("ids", "ids_copy").messagesList.shouldBeEmpty()
            typeIn("ids_copy") shouldBe "numeric(38,0)"
            copied("ids", "old_ids", DbWriteMode.APPEND).messagesList.shouldBeEmpty()
            amounts("old_ids") shouldContainExactly numbers("99999999999999999999999999999999999999", "5") + null
        }

        "an empty table, and one with empty amounts only, are copied as before" {
            sql(
                "CREATE TABLE public.nothing (id INT, amount NUMERIC)",
                "CREATE TABLE public.no_amounts (id INT, amount NUMERIC)",
                "INSERT INTO public.no_amounts VALUES (1, NULL)",
            )
            for (from in listOf("nothing", "no_amounts")) {
                copied(from, "${from}_copy").messagesList.shouldBeEmpty()
                typeIn("${from}_copy") shouldBe "numeric(38,0)"
            }
        }

        "decimals in a later batch stay too" {
            sql(
                "CREATE TABLE public.late (id INT, amount NUMERIC)",
                "INSERT INTO public.late " +
                    "SELECT i, CASE WHEN i > 2500 THEN 1234.56 ELSE 0 END FROM generate_series(1, 3000) i",
            )
            copied("late", "late_copy").rowCount shouldBe 3000
            column("SELECT SUM(amount)::numeric(20,2) FROM public.late_copy").single() shouldBe "617280.00"
        }

        "rows that come between the look and the read are not in the copy" {
            sql(
                "CREATE TABLE public.busy (id INT, amount NUMERIC)",
                "INSERT INTO public.busy VALUES (1, 7)",
            )
            val busy =
                afterTheLook(provider) { sql("INSERT INTO public.busy VALUES (2, 1234.56)") }
            copy("busy", "busy_copy", connections = busy).shouldBeInstanceOf<Either.Right<MoveResult>>()
            amounts("busy") shouldContainExactly numbers("7", "1234.56")
            amounts("busy_copy") shouldContainExactly numbers("7")
        }

        "a view that answers differently the second time is not rounded without a word" {
            sql(
                "CREATE SEQUENCE public.turns",
                "CREATE VIEW public.moody AS " +
                    "SELECT 1 AS id, CASE WHEN nextval('public.turns') = 1 THEN 1 ELSE 1.5 END AS amount",
            )
            warningOf(copied("moody", "moody_copy")) shouldContain ": 0 decimal places"
            typeIn("moody_copy") shouldBe "numeric(38,0)"
        }

        "several such columns are looked at one by one, whatever their names are" {
            val names = listOf("Částka s DPH", "the \"real\" amount", "SELECT")
            val quoted = names.map { "\"" + it.replace("\"", "\"\"") + "\"" }
            sql(
                "CREATE TABLE public.\"Odd names\" (id INT, ${quoted.joinToString { "$it NUMERIC" }})",
                "INSERT INTO public.\"Odd names\" VALUES (1, 1234.56, 12, 1234567890123456789012345.5)",
            )
            copied("Odd names", "odd_copy").messagesList.shouldBeEmpty()
            quoted.map { column("SELECT trim_scale($it) FROM public.odd_copy").single() } shouldContainExactly
                listOf("1234.56", "12", "1234567890123456789012345.5")
            column(
                "SELECT format_type(atttypid, atttypmod) FROM pg_attribute " +
                    "WHERE attrelid = 'public.odd_copy'::regclass AND attnum > 1 ORDER BY attnum",
            ) shouldContainExactly listOf("numeric(38,18)", "numeric(38,0)", "numeric(38,13)")
        }

        "a look that fails gives its connection back as it was" {
            sql("CREATE VIEW public.divided AS SELECT id, 1 / (amount - amount) AS amount FROM public.sales")
            // More often than the pool has connections.
            repeat(3) { refused("divided", "divided_copy").code shouldBe "endpoint_unavailable" }
            repeat(2) { column("SHOW transaction_isolation").single() shouldBe "read committed" }
            provider.open(shop).use { it.autoCommit shouldBe true }
            copied("open_sales", "after_the_failures").rowCount shouldBe 4
        }

        "a stored value has the decimals, and goes back into a table with them" {
            var stored = ByteArray(0)
            val s3 = mockk<S3Client>()
            every { s3.putObject(any<PutObjectRequest>(), any<RequestBody>()) } answers {
                val sink = ByteArrayOutputStream()
                secondArg<RequestBody>().contentStreamProvider().newStream().use { it.copyTo(sink) }
                stored = sink.toByteArray()
                PutObjectResponse.builder().build()
            }
            every { s3.copyObject(any<CopyObjectRequest>()) } returns CopyObjectResponse.builder().build()
            every { s3.deleteObject(any<DeleteObjectRequest>()) } returns DeleteObjectResponse.builder().build()
            every { s3.headObject(any<HeadObjectRequest>()) } answers
                { HeadObjectResponse.builder().contentLength(stored.size.toLong()).build() }
            every { s3.getObject(any<GetObjectRequest>()) } answers {
                val answer = GetObjectResponse.builder().contentLength(stored.size.toLong()).build()
                ResponseInputStream(answer, ByteArrayInputStream(stored))
            }
            val blob = SeaweedBlob.newBuilder().setBucket("evidence").setKey("open.arrow")
            val place = Location.newBuilder().setSeaweed(blob).build()
            val out = Plan(MoveRpc.MATERIALIZE, table("open_sales"), place, MoveOptions.getDefaultInstance())

            val moved = executor(s3).materialize(out).shouldBeInstanceOf<Either.Right<MoveResult>>().value
            moved.schemaFingerprint shouldBe fingerprintOf("open_sales")
            RootAllocator().use { memory ->
                ArrowStreamReader(ByteArrayInputStream(stored), memory).use { reader ->
                    reader.loadNextBatch() shouldBe true
                    val amount = reader.vectorSchemaRoot.getVector("amount") as DecimalVector
                    amount.field.type shouldBe ArrowType.Decimal(38, 18, 128)
                    amount.getObject(0) shouldBe BigDecimal("1234.560000000000000000")
                }
            }

            val create = MoveOptions.newBuilder().setDbWriteMode(DbWriteMode.CREATE).build()
            val back = executor(s3).copy(Plan(MoveRpc.COPY, place, table("open_back"), create))
            back.shouldBeInstanceOf<Either.Right<MoveResult>>().value.schemaFingerprint shouldBe moved.schemaFingerprint
            amounts("open_back") shouldContainExactly amounts("open_sales")
            fingerprintOf("open_back") shouldBe moved.schemaFingerprint
        }

        "more than 18 decimals are rounded, and the answer says in which column" {
            sql(
                "CREATE VIEW public.thirds AS " +
                    "SELECT 1 AS id, 2.0 / 3 AS amount UNION ALL SELECT 2, 0.0000000000000000004",
            )
            warningOf(copied("thirds", "thirds_copy")) shouldContain "18 decimal places"
            amounts("thirds_copy") shouldContainExactly numbers("0.666666666666666667", "0")
        }

        "the decimals give way to long amounts, and the answer says how many were kept" {
            sql(
                "CREATE TABLE public.long_amounts (id INT, amount NUMERIC)",
                "INSERT INTO public.long_amounts VALUES (1, -1234567890123456789012345.5), (2, 0.12345678901234)",
            )
            warningOf(copied("long_amounts", "long_copy")) shouldContain "13 decimal places"
            amounts("long_copy") shouldContainExactly numbers("-1234567890123456789012345.5", "0.1234567890123")
        }

        "an amount that cannot be copied ends the move with a code of its own, and the old table stays" {
            sql(
                "CREATE TABLE public.too_long (id INT, amount NUMERIC)",
                "INSERT INTO public.too_long SELECT i, 1.5 FROM generate_series(1, 2500) i",
                "INSERT INTO public.too_long VALUES (2501, 100000000000000000000000000000000000000)",
                "CREATE TABLE public.kept (id INT, amount NUMERIC(5,1))",
                "INSERT INTO public.kept VALUES (1, 7.5)",
            )
            val error = refused("too_long", "kept", DbWriteMode.REPLACE)
            error.code shouldBe "decimal_too_large"
            error.toStatus().code shouldBe Status.Code.FAILED_PRECONDITION
            error.humanMessage shouldContain "'amount'"
            error.humanMessage shouldContain "39 digits"
            amounts("kept") shouldContainExactly numbers("7.5")
        }

        "NaN ends the move, as before" {
            sql(
                "CREATE TABLE public.not_a_number (id INT, amount NUMERIC)",
                "INSERT INTO public.not_a_number VALUES (1, 1.5), (2, 'NaN')",
            )
            refused("not_a_number", "nan_copy").code shouldBe "endpoint_unavailable"
        }

        "every decimal can be appended to a column without declared digits" {
            sql(
                "CREATE TABLE public.whole (id INT, amount NUMERIC(38,0))",
                "INSERT INTO public.whole VALUES (5, 99999999999999999999999999999999999999)",
                "CREATE TABLE public.collected (id INT, amount NUMERIC)",
            )
            for (from in listOf("sales", "whole", "open_sales")) {
                copied(from, "collected", DbWriteMode.APPEND).messagesList.shouldBeEmpty()
            }
            amounts("collected").filterNotNull().sorted() shouldContainExactly
                numbers("0.4", "0.4", "2.5", "2.5", "1234.56", "1234.56", "99999999999999999999999999999999999999")
        }

        "whole amounts of one day go into the copy with the decimals of the day before" {
            copied("open_sales", "by_day")
            sql("CREATE TABLE public.whole_day (id INT, amount NUMERIC)", "INSERT INTO public.whole_day VALUES (9, 12)")
            copied("whole_day", "by_day", DbWriteMode.APPEND).messagesList.shouldBeEmpty()
            amounts("by_day") shouldContainExactly numbers("1234.56", "0.4", "2.5") + null + numbers("12")
        }

        "an append to a column with fewer decimals is refused" {
            sql(
                "CREATE TABLE public.two_decimals (id INT, amount NUMERIC(38,2))",
                "CREATE TABLE public.old_copy (id INT, amount NUMERIC(38,0))",
                "CREATE TABLE public.hundreds_only (id INT, amount NUMERIC(5,-2))",
            )
            for (to in listOf("two_decimals", "old_copy", "hundreds_only")) {
                val error = refused("open_sales", to, DbWriteMode.APPEND)
                error.code shouldBe "db_write_precondition"
                error.humanMessage shouldContain "'amount'"
                amounts(to).shouldBeEmpty()
            }
        }

        "a column of whole hundreds takes no small amount, though Arrow has one type for both columns" {
            sql(
                "CREATE TABLE public.thousandths (id INT, amount NUMERIC(3,5))",
                "INSERT INTO public.thousandths VALUES (1, 0.00123)",
                "CREATE TABLE public.whole_hundreds (id INT, amount NUMERIC(5,-2))",
                "CREATE TABLE public.same_thousandths (id INT, amount NUMERIC(3,5))",
            )
            val error = refused("thousandths", "whole_hundreds", DbWriteMode.APPEND)
            error.code shouldBe "db_write_precondition"
            error.humanMessage shouldContain "existing 'amount' (numeric(5,-2))"
            amounts("whole_hundreds").shouldBeEmpty()
            copied("thousandths", "same_thousandths", DbWriteMode.APPEND).messagesList.shouldBeEmpty()
            amounts("same_thousandths") shouldContainExactly numbers("0.00123")
        }

        "an amount that is too large for the column it is appended to is refused by the database" {
            sql("CREATE TABLE public.narrow (id INT, amount NUMERIC(5,4))")
            refused("sales", "narrow", DbWriteMode.APPEND).code shouldBe "write_refused"
            amounts("narrow").shouldBeEmpty()
        }

        "a declaration that Arrow does not know keeps its amounts" {
            sql(
                "CREATE TABLE public.small (id INT, amount NUMERIC(3,5))",
                "INSERT INTO public.small VALUES (1, 0.00123)",
                "CREATE TABLE public.hundreds (id INT, amount NUMERIC(5,-2))",
                "INSERT INTO public.hundreds VALUES (1, 1234600)",
                "CREATE TABLE public.wide (id INT, amount NUMERIC(60,45))",
                "INSERT INTO public.wide VALUES (1, 1.5)",
            )
            for ((from, type) in mapOf("small" to "5,5", "hundreds" to "7,0", "wide" to "38,37")) {
                copied(from, "${from}_copy").messagesList.shouldBeEmpty()
                amounts("${from}_copy") shouldContainExactly amounts(from)
                typeIn("${from}_copy") shouldBe "numeric($type)"
            }
            sql("INSERT INTO public.wide VALUES (2, 0.${"0".repeat(39)}1)")
            warningOf(copied("wide", "wide_again")) shouldContain "37 decimal places"
        }

        "describe does not call a table absent when its amounts cannot be read" {
            sql("CREATE VIEW public.broken AS SELECT id, 1 / (amount - amount) AS amount FROM public.sales")
            val look = Plan(MoveRpc.DESCRIBE, table("broken"), null, MoveOptions.getDefaultInstance())
            executor()
                .describe(look)
                .shouldBeInstanceOf<Either.Left<CharonError>>()
                .value.code shouldBe
                "endpoint_unavailable"
        }
    })

/** Connections on which [step] runs once, right after the question about the amounts has its answer. */
private fun afterTheLook(
    connections: DbConnectionProvider,
    step: () -> Unit,
): DbConnectionProvider {
    fun <T : Any> watched(
        type: Class<T>,
        real: T,
    ): T =
        type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                val answer =
                    try {
                        method.invoke(real, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                if (method.name == "executeQuery" && args?.firstOrNull().toString().startsWith("SELECT max(")) step()
                if (answer is Statement &&
                    method.name == "createStatement"
                ) {
                    watched(Statement::class.java, answer)
                } else {
                    answer
                }
            },
        )
    return object : DbConnectionProvider by connections {
        override fun open(handle: ConnectionHandle) = watched(Connection::class.java, connections.open(handle))
    }
}
