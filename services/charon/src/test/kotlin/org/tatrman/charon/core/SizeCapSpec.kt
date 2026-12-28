// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.endpoints.H2TestSupport
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.DbWriteMode
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.RedisEntry
import org.tatrman.transfer.v1.SeaweedBlob
import org.tatrman.transfer.v1.WorkerKind
import org.tatrman.transfer.v1.WorkerSessionDf
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CopyObjectRequest
import software.amazon.awssdk.services.s3.model.CopyObjectResponse
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

private const val ROWS = 1000

/** A request can lower the server's cap and never raise it, and the cap holds for what is really sent. */
class SizeCapSpec :
    StringSpec({
        // What reached a target, by its name, with the size where the target gets one finished value.
        val stored = mutableListOf<String>()
        var sentBytes = 0L

        val s3 = mockk<S3Client>()
        val object1000 = longs(ROWS)
        every { s3.getObject(any<GetObjectRequest>()) } answers {
            ResponseInputStream(GetObjectResponse.builder().build(), ByteArrayInputStream(object1000))
        }
        every { s3.putObject(any<PutObjectRequest>(), any<RequestBody>()) } answers {
            sentBytes = secondArg<RequestBody>().optionalContentLength().get()
            stored += "seaweed"
            PutObjectResponse.builder().build()
        }
        every { s3.copyObject(any<CopyObjectRequest>()) } returns CopyObjectResponse.builder().build()
        every { s3.deleteObject(any<DeleteObjectRequest>()) } returns DeleteObjectResponse.builder().build()

        val redis = mockk<RedisOps>()
        every { redis.checkAnswers() } returns Unit
        every { redis.setBoth(any(), any(), any(), any(), any()) } answers {
            sentBytes = secondArg<ByteArray>().size.toLong()
            stored += "redis"
        }

        val worker = mockk<WorkerGateway>()
        every { worker.kind() } returns WorkerKind.METIS
        every { worker.stageIn(any(), any(), any(), any(), any(), any(), any()) } answers {
            stored += "worker_df"
            ROWS.toLong()
        }

        val database = HikariConnectionProvider()
        val db = H2TestSupport.handle("size-cap")

        fun rows(table: String): Int =
            H2TestSupport.open(database, db).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM public.$table").use {
                        it.next()
                        it.getInt(1)
                    }
                }
            }

        beforeSpec {
            H2TestSupport.exec(
                database,
                db,
                "CREATE TABLE public.source (id BIGINT)",
                "INSERT INTO public.source SELECT * FROM generate_series(1, $ROWS)",
                "CREATE TABLE public.target (id BIGINT)",
            )
        }
        beforeTest {
            stored.clear()
            sentBytes = 0
            H2TestSupport.exec(database, db, "DELETE FROM public.target")
        }
        afterSpec { database.close() }

        fun table(name: String): Location =
            Location
                .newBuilder()
                .setDbTable(
                    DbTable
                        .newBuilder()
                        .setConnectionId("size-cap")
                        .setSchema("public")
                        .setTable(name),
                ).build()

        fun blob(key: String): Location =
            Location.newBuilder().setSeaweed(SeaweedBlob.newBuilder().setBucket("b").setKey(key)).build()

        val targets =
            mapOf(
                "redis" to Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey("k")).build(),
                "seaweed" to blob("target"),
                "db_table" to table("target"),
                "worker_df" to
                    Location
                        .newBuilder()
                        .setWorkerDf(
                            WorkerSessionDf
                                .newBuilder()
                                .setWorkerKind(WorkerKind.METIS)
                                .setSessionId("s")
                                .setDfName("df"),
                        ).build(),
            )

        /** Both caps of the server are [cap], or only the one of [target] if [otherCap] is given. */
        fun move(
            target: String,
            cap: Long,
            source: Location = blob("source"),
            otherCap: Long = cap,
            options: MoveOptions.Builder.() -> Unit = {},
        ): CharonError? {
            val executor =
                CharonMoveExecutor(
                    s3Client = s3,
                    redisOps = redis,
                    redisMaxValueBytes = if (target == "redis") cap else otherCap,
                    connectionRegistry = ConnectionRegistry.of(listOf(db)),
                    dbProvider = database,
                    workerGatewayFactory =
                        object : WorkerGatewayFactory {
                            override fun forKind(kind: WorkerKind): WorkerGateway = worker
                        },
                    maxMoveBytes = if (target == "redis") otherCap else cap,
                    minChunkRows = 1,
                )
            val moveOptions = MoveOptions.newBuilder().apply(options)
            if (target == "db_table") moveOptions.dbWriteMode = DbWriteMode.APPEND
            val result = executor.copy(Plan(MoveRpc.COPY, source, targets.getValue(target), moveOptions.build()))
            if (rows("target") > 0) stored += "db_table"
            return (result as? Either.Left)?.value
        }

        // The source object has 1000 longs, a little more than 8000 bytes.
        for (target in targets.keys) {
            "$target: max_bytes above the server's cap does not raise it" {
                val error = move(target, cap = 4_000, otherCap = 1_000_000) { maxBytes = 1_000_000 }
                error.shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                error.cap shouldBe 4_000
                error.humanMessage shouldContain "the server's cap 4000, which max_bytes can only lower"
                stored.shouldBeEmpty()
            }

            "$target: max_bytes below the server's cap lowers it" {
                val error = move(target, cap = 1_000_000) { maxBytes = 4_000 }
                error.shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                error.humanMessage shouldContain "per-move cap 4000"
                error.humanMessage shouldNotContain "server"
                stored.shouldBeEmpty()
            }

            "$target: without max_bytes the server's cap for this target holds" {
                val error = move(target, cap = 4_000, otherCap = 1_000_000)
                error.shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                error.humanMessage shouldContain "the server's cap 4000"
                stored.shouldBeEmpty()
            }

            "$target: a too large max_bytes does not refuse a move that fits" {
                move(target, cap = 20_000, otherCap = 1) { maxBytes = Long.MAX_VALUE } shouldBe null
                stored shouldContainExactly listOf(target)
            }
        }

        // Rows of a database are counted without the header that each batch has in the finished value.
        for (target in listOf("redis", "seaweed")) {
            "$target: the finished value is held to the server's cap, with one row in each batch" {
                val error = move(target, cap = 50_000, source = table("source")) { chunkRows = 1 }
                error.shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                error.humanMessage shouldContain "the server's cap 50000"
                stored.shouldBeEmpty()
            }

            "$target: the finished value is held to a lower max_bytes" {
                val error =
                    move(target, cap = 10_000_000, source = table("source")) {
                        chunkRows = 1
                        maxBytes = 50_000
                    }
                error.shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                error.humanMessage shouldContain "per-move cap 50000"
                stored.shouldBeEmpty()
            }

            "$target: a finished value of exactly the cap is sent, one byte more is not" {
                move(target, cap = 10_000_000, source = table("source")) { chunkRows = 100 } shouldBe null
                val size = sentBytes
                stored.clear()
                move(target, cap = size, source = table("source")) { chunkRows = 100 } shouldBe null
                stored shouldContainExactly listOf(target)
                stored.clear()
                move(target, cap = size - 1, source = table("source")) { chunkRows = 100 }
                    .shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                stored.shouldBeEmpty()
            }
        }
    })

private fun longs(count: Int): ByteArray {
    val schema = Schema(listOf(Field("id", FieldType.nullable(ArrowType.Int(64, true)), null)))
    val out = ByteArrayOutputStream()
    RootAllocator().use { allocator ->
        VectorSchemaRoot.create(schema, allocator).use { root ->
            val ids = root.getVector("id") as BigIntVector
            ids.allocateNew(count)
            repeat(count) { ids.set(it, it.toLong()) }
            root.rowCount = count
            ArrowStreamWriter(root, null, out).use { it.writeBatch() }
        }
    }
    return out.toByteArray()
}
