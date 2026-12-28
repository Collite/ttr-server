// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.endpoints.FixtureMetisWorker
import org.tatrman.charon.endpoints.FixturePolarsWorker
import org.tatrman.charon.endpoints.H2TestSupport
import org.tatrman.charon.endpoints.MetisWorkerGateway
import org.tatrman.charon.endpoints.PolarsWorkerGateway
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.charon.endpoints.startInProcess
import org.tatrman.metis.v1.MetisServiceGrpcKt
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.DbWriteMode
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.MoveResult
import org.tatrman.transfer.v1.RedisEntry
import org.tatrman.transfer.v1.SeaweedBlob
import org.tatrman.transfer.v1.WorkerKind
import org.tatrman.transfer.v1.WorkerSessionDf
import org.tatrman.worker.v1.WorkerServiceGrpcKt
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
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import java.io.ByteArrayInputStream
import java.sql.Connection
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

private const val MIB = 1024L * 1024L

/** Object storage in the test's own memory. Remembers every key that was ever written. */
private class Objects : S3Client {
    val values = ConcurrentHashMap<String, ByteArray>()
    val written = ConcurrentLinkedQueue<String>()

    private fun value(key: String) = values[key] ?: throw NoSuchKeyException.builder().message(key).build()

    override fun getObject(request: GetObjectRequest): ResponseInputStream<GetObjectResponse> {
        val value = value(request.key())
        val head = GetObjectResponse.builder().contentLength(value.size.toLong()).build()
        return ResponseInputStream(head, ByteArrayInputStream(value))
    }

    override fun headObject(request: HeadObjectRequest): HeadObjectResponse =
        HeadObjectResponse.builder().contentLength(value(request.key()).size.toLong()).build()

    override fun putObject(
        request: PutObjectRequest,
        body: RequestBody,
    ): PutObjectResponse {
        written.add(request.key())
        values[request.key()] = body.contentStreamProvider().newStream().use { it.readBytes() }
        return PutObjectResponse.builder().build()
    }

    override fun copyObject(request: CopyObjectRequest): CopyObjectResponse {
        written.add(request.destinationKey())
        values[request.destinationKey()] = value(request.sourceKey())
        return CopyObjectResponse.builder().build()
    }

    override fun deleteObject(request: DeleteObjectRequest): DeleteObjectResponse {
        values.remove(request.key())
        return DeleteObjectResponse.builder().build()
    }

    override fun serviceName() = "s3"

    override fun close() = Unit
}

/** Redis in the test's own memory. */
private class Entries : RedisOps by mockk<RedisOps>() {
    val values = ConcurrentHashMap<String, ByteArray>()

    override fun checkAnswers() = Unit

    override fun get(key: ByteArray): ByteArray? =
        String(key).let { if (it.endsWith(":schema-fp")) "fp".toByteArray() else values[it] }

    override fun strlen(key: ByteArray): Long = values[String(key)]?.size?.toLong() ?: 0

    override fun setBoth(
        key: ByteArray,
        value: ByteArray,
        otherKey: ByteArray,
        otherValue: ByteArray,
        ttlSeconds: Long?,
    ) {
        values[String(key)] = value
    }
}

/** Counts how often a connection was taken, and how many are out now. */
private class Connections(
    val database: HikariConnectionProvider = HikariConnectionProvider(),
) : DbConnectionProvider by database {
    val taken = AtomicInteger()
    val out = AtomicInteger()

    override fun open(handle: ConnectionHandle): Connection {
        val connection = database.open(handle)
        taken.incrementAndGet()
        out.incrementAndGet()
        return object : Connection by connection {
            override fun close() {
                out.decrementAndGet()
                connection.close()
            }
        }
    }
}

/** One Charon with a database, object storage, Redis and both workers beside it. A database has two connections. */
private class Beside(
    heapMib: Long = 64,
    outsideMib: Long = 160,
    waitMillis: Long = 20_000,
) : AutoCloseable {
    val objects = Objects()
    val redis = Entries()
    val connections = Connections()
    val memory = MoveMemory(heapMib * MIB, outsideMib * MIB, waitMillis)
    private val source = H2TestSupport.handle("source")
    private val target = H2TestSupport.handle("target")
    private val metis = startInProcess("again-metis-${System.nanoTime()}", FixtureMetisWorker())
    private val polars = startInProcess("again-polars-${System.nanoTime()}", FixturePolarsWorker())
    private val gateways =
        mapOf(
            WorkerKind.METIS to MetisWorkerGateway(MetisServiceGrpcKt.MetisServiceCoroutineStub(metis.second)),
            WorkerKind.POLARS to PolarsWorkerGateway(WorkerServiceGrpcKt.WorkerServiceCoroutineStub(polars.second)),
        )
    private val executor =
        CharonMoveExecutor(
            objects,
            redis,
            connectionRegistry = ConnectionRegistry.of(listOf(source, target)),
            dbProvider = connections,
            workerGatewayFactory =
                object : WorkerGatewayFactory {
                    override fun forKind(kind: WorkerKind): WorkerGateway? = gateways[kind]
                },
            memory = memory,
        )

    /** Made while it is read, so the database keeps nothing. A row has 1,000 letters: 24,000 rows are 24 MB. */
    fun table(
        name: String,
        rows: Int,
        more: String = "",
    ) = sql(
        "CREATE OR REPLACE VIEW public.$name AS SELECT g AS a, REPEAT('x', 1000) AS b$more FROM system_range(1, $rows) t(g)",
    )

    fun sql(statement: String) = H2TestSupport.exec(connections.database, source, statement)

    /** How many rows arrived at [place]. What is there is removed, or many large values would fill the test's heap. */
    fun take(place: Location): Long =
        when {
            place.hasRedis() -> contentOf(redis.values.remove(place.redis.key)!!).rows
            place.hasSeaweed() -> contentOf(objects.values.remove(place.seaweed.key)!!).rows
            else ->
                H2TestSupport.open(connections.database, target).use { connection ->
                    connection.createStatement().use { statement ->
                        val table = "public.${place.dbTable.table}"
                        val rows =
                            statement.executeQuery("SELECT count(*) FROM $table").use {
                                it.next()
                                it.getLong(1)
                            }
                        statement.execute("DROP TABLE $table")
                        rows
                    }
                }
        }

    fun move(
        from: Location,
        to: Location,
        options: MoveOptions = MoveOptions.getDefaultInstance(),
    ): Either<CharonError, MoveResult> = executor.copy(Plan(MoveRpc.COPY, from, to, options))

    /** Moves [from], a large table that finds no room at first, and does [between] while it waits for the second read. */
    fun moveReadTwice(
        from: Location,
        to: Location,
        options: MoveOptions = MoveOptions.getDefaultInstance(),
        between: () -> Unit = {},
    ): Either<CharonError, MoveResult> {
        val before = connections.taken.get()
        val other = memory.open()
        other.tryOutside(Long.MAX_VALUE) shouldBe true
        val move = CompletableFuture.supplyAsync { move(from, to, options) }
        try {
            // Read once, and given back.
            runBlocking {
                eventually(15.seconds) {
                    connections.taken.get() shouldBe before + 1
                    connections.out.get() shouldBe 0
                    memory.heldBytes() shouldBe 0
                }
            }
            move.isDone shouldBe false
            between()
        } finally {
            other.close()
        }
        return move.get(30, TimeUnit.SECONDS).also { connections.taken.get() shouldBe before + 2 }
    }

    fun nothingHeld() {
        memory.reservedBytes() shouldBe 0
        memory.heldBytes() shouldBe 0
        memory.lostBytes() shouldBe 0
        connections.out.get() shouldBe 0
        // All room is free.
        memory.open().use { it.tryOutside(Long.MAX_VALUE) shouldBe true }
    }

    override fun close() {
        connections.database.close()
        for ((server, channel) in listOf(metis, polars)) {
            channel.shutdownNow()
            server.shutdownNow()
        }
    }
}

private fun entry(key: String): Location = Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey(key)).build()

private fun blob(key: String): Location =
    Location.newBuilder().setSeaweed(SeaweedBlob.newBuilder().setBucket("b").setKey(key)).build()

private fun frame(kind: WorkerKind): Location =
    Location
        .newBuilder()
        .setWorkerDf(
            WorkerSessionDf
                .newBuilder()
                .setWorkerKind(kind)
                .setSessionId("s")
                .setDfName("df"),
        ).build()

private fun table(
    name: String,
    connection: String = "source",
): Location =
    Location
        .newBuilder()
        .setDbTable(
            DbTable
                .newBuilder()
                .setConnectionId(connection)
                .setSchema("public")
                .setTable(name),
        ).build()

private class Content(
    val rows: Long,
    val schema: Schema,
)

private fun contentOf(value: ByteArray): Content =
    RootAllocator().use { allocator ->
        ArrowStreamReader(ByteArrayInputStream(value), allocator).use { reader ->
            var rows = 0L
            while (reader.loadNextBatch()) rows += reader.vectorSchemaRoot.rowCount
            Content(rows, reader.vectorSchemaRoot.schema)
        }
    }

private fun Either<CharonError, MoveResult>.error(): CharonError? = (this as? Either.Left)?.value

private fun Either<CharonError, MoveResult>.result(): MoveResult = shouldBeInstanceOf<Either.Right<MoveResult>>().value

/** A large table that is read a second time, by its targets; and all kinds of moves beside each other. */
class ReadAgainSpec :
    StringSpec({
        for (kind in listOf(WorkerKind.METIS, WorkerKind.POLARS)) {
            "$kind: a large table that is read twice arrives once, with the rows of the second read" {
                Beside().use { s ->
                    s.table("large", 24_000)
                    val moved = s.moveReadTwice(table("large"), frame(kind)) { s.table("large", 20_000) }
                    moved.result().rowCount shouldBe 20_000
                    s.move(frame(kind), entry("back")).error() shouldBe null
                    contentOf(s.redis.values.getValue("back")).rows shouldBe 20_000
                    s.nothingHeld()
                }
            }

            "$kind: a table for which memory runs out in both reads leaves nothing at the worker" {
                Beside(outsideMib = 24).use { s ->
                    s.table("large", 24_000)
                    s.move(table("large"), frame(kind)).error().shouldBeInstanceOf<CharonError.MemoryExhausted>()
                    s.connections.taken.get() shouldBe 2
                    s.move(frame(kind), entry("back")).error().shouldBeInstanceOf<CharonError.SourceNotFound>()
                    s.nothingHeld()
                }
            }
        }

        "a table that is read twice is written to object storage once, and leaves no temporary object" {
            Beside().use { s ->
                s.table("large", 24_000)
                s
                    .moveReadTwice(table("large"), blob("t")) {
                        // Nothing of the first read went out.
                        s.objects.written.shouldBeEmpty()
                    }.result()
                    .rowCount shouldBe 24_000
                s.objects.written.count { it.startsWith("t.tmp.") } shouldBe 1
                s.objects.written.size shouldBe 2
                s.objects.values.keys shouldBe setOf("t")
                contentOf(s.objects.values.getValue("t")).rows shouldBe 24_000
                s.nothingHeld()
            }
        }

        "a table for which memory runs out in both reads leaves no object, not even a temporary one" {
            Beside(outsideMib = 24).use { s ->
                s.table("large", 24_000)
                s.move(table("large"), blob("t")).error().shouldBeInstanceOf<CharonError.MemoryExhausted>()
                s.connections.taken.get() shouldBe 2
                s.objects.written.shouldBeEmpty()
                s.nothingHeld()
            }
        }

        "a column that comes between the two reads is in the value and in its fingerprint" {
            Beside().use { s ->
                s.table("large", 24_000)
                val moved =
                    s
                        .moveReadTwice(
                            table("large"),
                            entry("t"),
                        ) { s.table("large", 24_000, ", 1 AS c") }
                        .result()
                val content = contentOf(s.redis.values.getValue("t"))
                content.schema.fields.map { it.name } shouldBe listOf("a", "b", "c")
                content.rows shouldBe 24_000
                moved.schemaFingerprint shouldBe Integrity.fingerprint(content.schema)
                s.nothingHeld()
            }
        }

        "a caller who names the fingerprint gets no other columns, although the first read had the right ones" {
            Beside().use { s ->
                s.table("small", 10)
                s.table("large", 24_000)
                val expected = s.move(table("small"), entry("small")).result().schemaFingerprint
                val options = MoveOptions.newBuilder().setExpectedSchemaFingerprint(expected).build()
                s.move(table("large"), entry("same"), options).error() shouldBe null
                s
                    .moveReadTwice(table("large"), entry("t"), options) { s.table("large", 24_000, ", 1 AS c") }
                    .error()
                    .shouldNotBeNull()
                    .code shouldBe "fingerprint_mismatch"
                s.redis.values.keys shouldBe setOf("small", "same")
                s.nothingHeld()
            }
        }

        "a table that is dropped between the two reads is an error, and nothing is written" {
            Beside().use { s ->
                s.table("large", 24_000)
                val error = s.moveReadTwice(table("large"), entry("t")) { s.sql("DROP VIEW public.large") }.error()
                error.shouldBeInstanceOf<CharonError.EndpointUnavailable>()
                s.redis.values.keys
                    .shouldBeEmpty()
                s.nothingHeld()
            }
        }

        "tables, objects, Redis and writes into tables all at once, over two connections a database, all work" {
            Beside(waitMillis = 60_000).use { s ->
                s.table("large", 24_000)
                s.table("medium", 6_000)
                s.table("small", 500)
                s.move(table("large"), blob("stored")).error() shouldBe null
                s.move(table("medium"), entry("stored")).error() shouldBe null
                val create = MoveOptions.newBuilder().setDbWriteMode(DbWriteMode.CREATE).build()

                // From, to, and the rows that have to arrive.
                fun moves(name: String): List<Triple<Location, Location, Long>> =
                    listOf(
                        Triple(table("large"), entry(name), 24_000),
                        Triple(table("large"), blob(name), 24_000),
                        Triple(blob("stored"), blob("${name}_copy"), 24_000),
                        Triple(entry("stored"), entry("${name}_copy"), 6_000),
                        Triple(table("small"), entry("${name}_small"), 500),
                        Triple(table("medium"), table(name, "target"), 6_000),
                        Triple(entry("stored"), table("${name}_stored", "target"), 6_000),
                        Triple(blob("stored"), table("${name}_object", "target"), 24_000),
                    )
                val pool = Executors.newFixedThreadPool(8)
                try {
                    val wrong =
                        (0 until 10).flatMap { moves("t$it") }.map { (from, to, rows) ->
                            pool.submit<String?> {
                                val moved =
                                    s.move(
                                        from,
                                        to,
                                        if (to.hasDbTable()) create else MoveOptions.getDefaultInstance(),
                                    )
                                val arrived = if (moved.error() == null) s.take(to) else -1
                                if (arrived ==
                                    rows
                                ) {
                                    null
                                } else {
                                    "${from.kind()} to ${to.kind()}: $arrived rows, ${moved.error()}"
                                }
                            }
                        }
                    wrong.mapNotNull { it.get(120, TimeUnit.SECONDS) }.shouldBeEmpty()
                } finally {
                    pool.shutdownNow()
                }
                // Nothing beside the values themselves, which were taken away above.
                s.objects.values.keys shouldBe setOf("stored")
                s.redis.values.keys shouldBe setOf("stored")
                s.nothingHeld()
            }
        }
    })
