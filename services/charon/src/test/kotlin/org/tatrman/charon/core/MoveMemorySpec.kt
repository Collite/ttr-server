// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import ch.qos.logback.core.read.ListAppender
import io.grpc.Context
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.slf4j.LoggerFactory
import org.tatrman.charon.endpoints.FixtureMetisWorker
import org.tatrman.charon.endpoints.FixturePolarsWorker
import org.tatrman.charon.endpoints.H2TestSupport
import org.tatrman.charon.endpoints.MetisWorkerGateway
import org.tatrman.charon.endpoints.PolarsWorkerGateway
import org.tatrman.charon.endpoints.RedisEndpoint
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.charon.endpoints.RedisSilentException
import org.tatrman.charon.endpoints.finishedValue
import org.tatrman.charon.endpoints.startInProcess
import org.tatrman.metis.v1.MetisServiceGrpcKt
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.MoveResult
import org.tatrman.transfer.v1.RedisEntry
import org.tatrman.transfer.v1.WorkerKind
import org.tatrman.transfer.v1.WorkerSessionDf
import org.tatrman.worker.v1.WorkerServiceGrpcKt
import com.google.protobuf.ByteString
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThan
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flow
import org.tatrman.metis.v1.ArrowChunk
import org.tatrman.metis.v1.ExportRequest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

private const val MIB = 1024L * 1024L

/** Redis in the test's own memory. [onRead] and [onWrite] hear the key first. */
private class MapRedis : RedisOps by mockk<RedisOps>() {
    val values = ConcurrentHashMap<String, ByteArray>()
    val reads = ConcurrentHashMap.newKeySet<String>()
    var onRead: (String) -> Unit = {}
    var onWrite: (String) -> Unit = {}

    override fun get(key: ByteArray): ByteArray? =
        String(key).let {
            reads += it
            onRead(it)
            if (it.endsWith(":schema-fp")) "fp".toByteArray() else values[it]
        }

    var silent = false

    override fun checkAnswers() {
        if (silent) throw RedisSilentException()
    }

    override fun strlen(key: ByteArray): Long = values[String(key)]?.size?.toLong() ?: 0

    override fun setBoth(
        k1: ByteArray,
        v1: ByteArray,
        k2: ByteArray,
        v2: ByteArray,
        ttlSeconds: Long?,
    ) {
        onWrite(String(k1))
        values[String(k1)] = v1
    }
}

class MoveMemorySpec :
    StringSpec({
        fun entry(key: String): Location = Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey(key)).build()

        fun frame(
            kind: WorkerKind,
            name: String,
        ): Location =
            Location
                .newBuilder()
                .setWorkerDf(
                    WorkerSessionDf
                        .newBuilder()
                        .setWorkerKind(kind)
                        .setSessionId("s")
                        .setDfName(name),
                ).build()

        fun CharonMoveExecutor.move(
            source: Location,
            target: Location,
            options: MoveOptions = MoveOptions.getDefaultInstance(),
        ): Either<CharonError, MoveResult> = copy(Plan(MoveRpc.COPY, source, target, options))

        fun Either<CharonError, MoveResult>.error(): CharonError? = (this as? Either.Left)?.value

        "a large value without room for the line to Redis is not sent, and the answer says so" {
            val redis = MapRedis().apply { values["a"] = stream(1, 250_000) }
            val memory = MoveMemory(16 * MIB, 24 * MIB, waitMillis = 100)
            val others = memory.allocator.newChildAllocator("others", 0, Long.MAX_VALUE)
            // Others take what the read has left: enough stays for the batch, too little for the write.
            redis.onRead = { if (it.endsWith(":schema-fp")) others.buffer(15 * MIB) }
            var sent = false
            redis.onWrite = { sent = true }
            CharonMoveExecutor(mockk(), redis, memory = memory)
                .move(entry("a"), entry("b"))
                .error()
                .shouldBeInstanceOf<CharonError.MemoryExhausted>()
            sent shouldBe false
            redis.values.keys shouldBe setOf("a")
            memory.reservedBytes() shouldBe 0
            memory.heldBytes() shouldBe 15 * MIB
        }

        "while Redis is silent, moves with Redis are refused before they wait for room" {
            val redis = MapRedis().apply { values["a"] = stream(1, 250_000) }
            val memory = MoveMemory(8 * MIB, 32 * MIB, waitMillis = 20_000)
            val executor = CharonMoveExecutor(mockk(), redis, memory = memory)
            memory.open().use { other ->
                other.reserve(8 * MIB)
                redis.silent = true
                val started = System.nanoTime()
                val error = executor.move(entry("a"), entry("b")).error()
                error.shouldBeInstanceOf<CharonError.EndpointUnavailable>()
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 5_000
                redis.values.keys shouldBe setOf("a")
            }
            redis.silent = false
            executor.move(entry("a"), entry("b")).error() shouldBe null
        }

        "a move can say what it waited for" {
            val memory = MoveMemory(8 * MIB, 70 * MIB)
            val other = memory.open()
            other.reserve(8 * MIB)
            val times =
                CompletableFuture.supplyAsync {
                    memory.open().use {
                        it.reserveOutside(2 * MIB)
                        it.reserve(2 * MIB)
                        it.times()
                    }
                }
            Thread.sleep(300)
            other.close()
            val waits =
                Regex("outside the heap (\\d+), on it (\\d+);")
                    .find(times.get(10, TimeUnit.SECONDS))!!
                    .groupValues
                    .drop(1)
                    .map { it.toInt() }
            waits[0] shouldBeLessThan 100
            (waits[1] >= 100) shouldBe true
        }

        "an OutOfMemoryError gives everything back, and says that nothing was written" {
            val redis = MapRedis().apply { values["a"] = stream(1, 100_000) }
            val memory = MoveMemory(4 * MIB, 16 * MIB)
            var target = 0
            val s3 = mockk<software.amazon.awssdk.services.s3.S3Client>()
            every {
                s3.putObject(
                    any<software.amazon.awssdk.services.s3.model.PutObjectRequest>(),
                    any<software.amazon.awssdk.core.sync.RequestBody>(),
                )
            } answers {
                target++
                throw OutOfMemoryError("Java heap space")
            }
            every {
                s3.deleteObject(any<software.amazon.awssdk.services.s3.model.DeleteObjectRequest>())
            } returns
                software.amazon.awssdk.services.s3.model.DeleteObjectResponse
                    .builder()
                    .build()
            val executor = CharonMoveExecutor(s3, redis, memory = memory)
            val blob =
                Location
                    .newBuilder()
                    .setSeaweed(
                        org.tatrman.transfer.v1.SeaweedBlob
                            .newBuilder()
                            .setBucket("b")
                            .setKey("k"),
                    ).build()
            val error = executor.move(entry("a"), blob).error()
            target shouldBe 1
            error.shouldBeInstanceOf<CharonError.MemoryExhausted>()
            error.humanMessage shouldContain "nothing was written"
            memory.heldBytes() shouldBe 0
            memory.reservedBytes() shouldBe 0
            memory.lostBytes() shouldBe 0
            executor.move(entry("a"), entry("b")).error() shouldBe null
        }

        "an OutOfMemoryError between two batches discards what was written" {
            RootAllocator().use { allocator ->
                val value = stream(3, 10)
                val source =
                    object : Source {
                        override fun open() = ArrowStreamReader(ByteArrayInputStream(value), allocator)

                        override fun kind() = LocationKind.REDIS

                        override fun ref() = "a"
                    }
                val target = mockk<Target>(relaxed = true)
                every { target.writeBatch(any(), any()) } returns Unit andThenThrows OutOfMemoryError("Java heap space")
                shouldThrow<OutOfMemoryError> {
                    ArrowPipe.pipe(MoveRpc.COPY, source, target, entry("a"), entry("b"), PipeOptions())
                }
                verify(exactly = 1) { target.discard(any()) }
                verify(exactly = 0) { target.commit(any()) }
            }
        }

        "a worker's frame is not read to its end once it is over the cap" {
            val chunk = ByteString.copyFrom(stream(1, 1_000))
            var sent = 0
            val worker =
                object : MetisServiceGrpcKt.MetisServiceCoroutineImplBase() {
                    override fun exportDataFrame(request: ExportRequest) =
                        flow {
                            repeat(500) {
                                sent++
                                emit(ArrowChunk.newBuilder().setIpcPayload(chunk).build())
                            }
                        }
                }
            val (server, channel) = startInProcess("endless", worker)
            try {
                val gateway = MetisWorkerGateway(MetisServiceGrpcKt.MetisServiceCoroutineStub(channel))
                val executor =
                    CharonMoveExecutor(
                        mockk(),
                        MapRedis(),
                        workerGatewayFactory =
                            object : WorkerGatewayFactory {
                                override fun forKind(kind: WorkerKind): WorkerGateway = gateway
                            },
                    )
                val options = MoveOptions.newBuilder().setMaxBytes(50_000).build()
                executor
                    .move(frame(WorkerKind.METIS, "df"), entry("b"), options)
                    .error()
                    .shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                sent shouldBeLessThan 100
            } finally {
                channel.shutdownNow()
                server.shutdownNow()
            }
        }

        "an OutOfMemoryError while Redis writes leaves the outcome unknown" {
            val redis = MapRedis().apply { values["a"] = stream(1, 1_000) }
            redis.onWrite = { throw OutOfMemoryError("Direct buffer memory") }
            val memory = MoveMemory(4 * MIB, 16 * MIB)
            val error = CharonMoveExecutor(mockk(), redis, memory = memory).move(entry("a"), entry("b")).error()
            error?.code shouldBe "commit_outcome_unknown"
            memory.heldBytes() shouldBe 0
        }

        "a move that has to wait holds nothing and has read nothing, and then it runs" {
            // One move needs about 1.6 MiB; there is room for one.
            val redis = MapRedis()
            redis.values["a"] = stream(1, 200_000)
            redis.values["c"] = stream(1, 200_000)
            val memory = MoveMemory(2 * MIB, 64 * MIB)
            val executor = CharonMoveExecutor(mockk(), redis, memory = memory)
            val writing = CountDownLatch(1)
            val goOn = CountDownLatch(1)
            redis.onWrite = {
                if (it == "b") {
                    writing.countDown()
                    goOn.await(20, TimeUnit.SECONDS)
                }
            }
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first = CompletableFuture.supplyAsync({ executor.move(entry("a"), entry("b")) }, pool)
                writing.await(20, TimeUnit.SECONDS) shouldBe true
                val held = memory.heldBytes()
                val reserved = memory.reservedBytes()
                val second = CompletableFuture.supplyAsync({ executor.move(entry("c"), entry("d")) }, pool)
                Thread.sleep(500)
                second.isDone shouldBe false
                memory.heldBytes() shouldBe held
                memory.reservedBytes() shouldBe reserved
                redis.reads.filter { it == "c" }.shouldBeEmpty()
                goOn.countDown()
                first.get(20, TimeUnit.SECONDS).error() shouldBe null
                second.get(20, TimeUnit.SECONDS).error() shouldBe null
                memory.reservedBytes() shouldBe 0
            } finally {
                goOn.countDown()
                pool.shutdownNow()
            }
        }

        "a worker's frame is not asked for before there is room, and a refused one was never read" {
            val gateway = mockk<WorkerGateway>()
            every { gateway.kind() } returns WorkerKind.METIS
            val memory = MoveMemory(16 * MIB, 16 * MIB, waitMillis = 300)
            val executor =
                CharonMoveExecutor(
                    mockk(),
                    MapRedis(),
                    workerGatewayFactory =
                        object : WorkerGatewayFactory {
                            override fun forKind(kind: WorkerKind): WorkerGateway = gateway
                        },
                    memory = memory,
                )
            memory.open().use { other ->
                other.reserve(12 * MIB)
                val error = executor.move(frame(WorkerKind.METIS, "df"), entry("b")).error()
                error.shouldBeInstanceOf<CharonError.MemoryExhausted>()
                verify(exactly = 0) { gateway.scanOut(any(), any(), any(), any(), any()) }
                memory.heldBytes() shouldBe 0
            }
        }

        "a move waits no longer than its caller" {
            val redis = MapRedis().apply { values["a"] = stream(1, 200_000) }
            val memory = MoveMemory(4 * MIB, 64 * MIB)
            val executor = CharonMoveExecutor(mockk(), redis, memory = memory)
            memory.open().use { other ->
                other.reserve(4 * MIB)
                val timer = Executors.newSingleThreadScheduledExecutor()
                try {
                    val caller = Context.current().withDeadlineAfter(300, TimeUnit.MILLISECONDS, timer)
                    val started = System.nanoTime()
                    val error = caller.call { executor.move(entry("a"), entry("b")).error() }
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 5_000
                    error.shouldBeInstanceOf<CharonError.MemoryExhausted>()
                    error.humanMessage shouldContain "Try again later"
                    redis.values["b"] shouldBe null
                    caller.cancel(null)
                } finally {
                    timer.shutdownNow()
                }
            }
        }

        "a move that needs more than the whole budget still runs when it is alone" {
            val redis = MapRedis().apply { values["a"] = stream(1, 200_000) }
            val memory = MoveMemory(MIB, 64 * MIB)
            CharonMoveExecutor(mockk(), redis, memory = memory).move(entry("a"), entry("b")).error() shouldBe null
        }

        "a move that holds memory does not wait for more, or two could wait for each other" {
            val memory = MoveMemory(4 * MIB, 4 * MIB, waitMillis = 20_000)
            memory.open().use { one ->
                memory.open().use { other ->
                    one.reserve(2 * MIB)
                    other.reserve(2 * MIB)
                    val started = System.nanoTime()
                    shouldThrow<NoRoomException> { one.reserve(3 * MIB) }
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 5_000
                }
                one.reserve(3 * MIB)
            }
        }

        "a caller who has gone while it waited gets no turn" {
            val memory = MoveMemory(4 * MIB, 4 * MIB, waitMillis = 20_000)
            val other = memory.open()
            other.reserve(4 * MIB)
            val caller = Context.current().withCancellation()
            val pool = Executors.newSingleThreadExecutor()
            try {
                val end =
                    pool.submit<Result<Unit>> {
                        caller.call { memory.open().use { share -> runCatching { share.reserve(3 * MIB) } } }
                    }
                Thread.sleep(300)
                caller.cancel(null)
                other.close()
                end.get(10, TimeUnit.SECONDS).exceptionOrNull().shouldBeInstanceOf<NoRoomException>()
                memory.reservedBytes() shouldBe 0
            } finally {
                pool.shutdownNow()
            }
        }

        "a small move passes a large one that waits" {
            val memory = MoveMemory(4 * MIB, 4 * MIB, waitMillis = 20_000)
            val other = memory.open()
            other.reserve(3 * MIB)
            val pool = Executors.newSingleThreadExecutor()
            try {
                val large = pool.submit { memory.open().use { it.reserve(4 * MIB) } }
                Thread.sleep(300)
                val started = System.nanoTime()
                memory.open().use { it.reserve(MIB / 2) }
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 5_000
                large.isDone shouldBe false
                other.close()
                large.get(10, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }
        }

        "a value read from Redis is let go with its last byte, while its move goes on" {
            var known: WeakReference<ByteArray>? = null
            val redis = mockk<RedisOps>()
            every { redis.checkAnswers() } returns Unit
            // Asked twice: for the value, and then for its fingerprint.
            every { redis.get(any()) } answers {
                if (known == null) stream(1, 100_000).also { known = WeakReference(it) } else ByteArray(1)
            }
            RootAllocator().use { allocator ->
                val source = RedisEndpoint(redis, parentAllocator = allocator)
                source.setLocation(RedisEntry.newBuilder().setKey("a").build())
                source.open()!!.use { reader ->
                    while (reader.loadNextBatch()) Unit
                    clearMocks(redis)
                    eventually(5.seconds) {
                        System.gc()
                        known?.get() shouldBe null
                    }
                }
            }
        }

        "an error while a move gives its memory back does not change its answer" {
            val redis = MapRedis().apply { values["a"] = stream(1, 1_000) }
            val memory = MoveMemory(4 * MIB, 16 * MIB)
            // Something of this move is lost, and memory runs out when that is written to the log.
            redis.onWrite = {
                memory.allocator.childAllocators
                    .first()
                    .buffer(1_000)
            }
            val logger = LoggerFactory.getLogger(MoveMemory::class.java) as Logger
            val full =
                object : AppenderBase<ILoggingEvent>() {
                    override fun append(event: ILoggingEvent) = throw OutOfMemoryError("Java heap space")
                }.apply { start() }
            logger.addAppender(full)
            try {
                CharonMoveExecutor(mockk(), redis, memory = memory).move(entry("a"), entry("b")).error() shouldBe null
                redis.values.keys shouldBe setOf("a", "b")
                memory.reservedBytes() shouldBe 0
                memory.lostBytes() shouldBeGreaterThan 0
            } finally {
                logger.detachAppender(full)
            }
        }

        for (step in listOf("getAutoCommit", "createStatement", "setFetchSize", "executeQuery", "getMetaData")) {
            "memory that runs out in $step of a table read costs no connection" {
                val database = HikariConnectionProvider()
                // Its pool has two connections.
                val db = H2TestSupport.handle("reader")
                try {
                    H2TestSupport.exec(database, db, "CREATE TABLE public.source (id BIGINT)")
                    var error: Throwable? = OutOfMemoryError("Java heap space")
                    val failing =
                        object : DbConnectionProvider by database {
                            override fun open(handle: ConnectionHandle): Connection =
                                failingAt(step, database.open(handle)) { error }
                        }
                    val executor =
                        CharonMoveExecutor(
                            mockk(),
                            MapRedis(),
                            connectionRegistry = ConnectionRegistry.of(listOf(db)),
                            dbProvider = failing,
                        )
                    val table =
                        DbTable
                            .newBuilder()
                            .setConnectionId("reader")
                            .setSchema("public")
                            .setTable("source")
                    val source = Location.newBuilder().setDbTable(table).build()
                    repeat(2) {
                        executor.move(source, entry("t")).error().shouldBeInstanceOf<CharonError.MemoryExhausted>()
                    }
                    // Drivers wrap it.
                    error = SQLException("the rows could not be read", OutOfMemoryError("Java heap space"))
                    executor.move(source, entry("t")).error().shouldBeInstanceOf<CharonError.MemoryExhausted>()
                    error = null
                    // Both connections are free: this would wait for 30 seconds else.
                    val started = System.nanoTime()
                    database.open(db).use { executor.move(source, entry("t")).error() shouldBe null }
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 10_000
                } finally {
                    database.close()
                }
            }
        }

        "many table moves that wait to their end leave nothing behind" {
            val database = HikariConnectionProvider()
            // Its pool has two connections.
            val db = H2TestSupport.handle("waiters")
            val pool = Executors.newFixedThreadPool(12)
            try {
                H2TestSupport.exec(
                    database,
                    db,
                    "CREATE TABLE public.source (id BIGINT)",
                    "INSERT INTO public.source SELECT * FROM generate_series(1, 2500)",
                )
                val redis = MapRedis().apply { values["a"] = stream(1, 200_000) }
                val memory = MoveMemory(4 * MIB, 16 * MIB, waitMillis = 500)
                val executor =
                    CharonMoveExecutor(
                        mockk(),
                        redis,
                        connectionRegistry = ConnectionRegistry.of(listOf(db)),
                        dbProvider = database,
                        memory = memory,
                    )
                val table =
                    DbTable
                        .newBuilder()
                        .setConnectionId("waiters")
                        .setSchema("public")
                        .setTable("source")
                val source = Location.newBuilder().setDbTable(table).build()
                val large = memory.open()
                large.reserve(4 * MIB)
                val moves =
                    List(12) {
                        CompletableFuture.supplyAsync({ executor.move(source, entry("t$it")).error() }, pool)
                    }
                Thread.sleep(300)
                // The rows of those that wait are in Arrow's memory, under its limit.
                memory.heldBytes() shouldBeGreaterThan 0
                for (move in moves) {
                    move.get(60, TimeUnit.SECONDS).shouldBeInstanceOf<CharonError.MemoryExhausted>()
                }
                memory.heldBytes() shouldBe 0
                memory.lostBytes() shouldBe 0
                memory.reservedBytes() shouldBe 4 * MIB
                large.close()
                memory.reservedBytes() shouldBe 0
                redis.values.keys shouldBe setOf("a")

                executor.move(entry("a"), entry("b")).error() shouldBe null
                executor.move(source, entry("t")).error() shouldBe null
                // Both connections are free again.
                database.open(db).use { database.open(db).use { it.isValid(1) shouldBe true } }
            } finally {
                pool.shutdownNow()
                database.close()
            }
        }

        "batches that do not fit outside the heap are refused, and given back" {
            val redis = MapRedis().apply { values["a"] = stream(4, 200_000) }
            val memory = MoveMemory(64 * MIB, 4 * MIB)
            val error = CharonMoveExecutor(mockk(), redis, memory = memory).move(entry("a"), entry("b")).error()
            error.shouldBeInstanceOf<CharonError.MemoryExhausted>()
            error.humanMessage shouldContain "Moving less data at once can help"
            memory.heldBytes() shouldBe 0
        }

        "only what an ended move still holds counts as lost" {
            val memory = MoveMemory(4 * MIB, 4 * MIB)
            val working = memory.open()
            working.reserve(4 * MIB)
            working.allocator.buffer(4 * MIB)
            memory.isLost(MIB) shouldBe false
            memory.lostBytes() shouldBe 0
            // The move ends without giving its buffer back.
            working.close()
            memory.lostBytes() shouldBe 4 * MIB
            memory.isLost(MIB) shouldBe true
            memory.reservedBytes() shouldBe 0
        }

        "the finished value is the stream that Arrow writes" {
            RootAllocator().use { allocator ->
                val batches = List(3) { batch(schema(), allocator, 1_000 + it) }
                val out = ByteArrayOutputStream()
                for (count in 0..3) {
                    out.reset()
                    VectorSchemaRoot.create(schema(), allocator).use { root ->
                        ArrowStreamWriter(root, null, out).use { writer ->
                            writer.start()
                            val loader =
                                org.apache.arrow.vector
                                    .VectorLoader(root)
                            for (one in batches.take(count)) {
                                org.apache.arrow.vector
                                    .VectorUnloader(one)
                                    .recordBatch
                                    .use(loader::load)
                                writer.writeBatch()
                            }
                        }
                    }
                    var heard = 0L
                    val value = finishedValue(schema(), batches.take(count)) { heard = it }
                    value.contentEquals(out.toByteArray()) shouldBe true
                    heard shouldBe value.size
                }
                batches.forEach { it.close() }
            }
        }

        "a chunk_rows below the floor is raised to it, and the log says so" {
            val database = HikariConnectionProvider()
            val db = H2TestSupport.handle("floor")
            val logger = LoggerFactory.getLogger(CharonMoveExecutor::class.java) as Logger
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(lines)
            try {
                H2TestSupport.exec(
                    database,
                    db,
                    "CREATE TABLE public.source (id BIGINT)",
                    "INSERT INTO public.source SELECT * FROM generate_series(1, 2500)",
                )
                val redis = MapRedis()
                val executor =
                    CharonMoveExecutor(
                        mockk(),
                        redis,
                        connectionRegistry = ConnectionRegistry.of(listOf(db)),
                        dbProvider = database,
                    )
                val table =
                    DbTable
                        .newBuilder()
                        .setConnectionId("floor")
                        .setSchema("public")
                        .setTable("source")
                val source = Location.newBuilder().setDbTable(table).build()

                fun batchesWith(chunkRows: Int): List<Int> {
                    val options = MoveOptions.newBuilder().setChunkRows(chunkRows).build()
                    executor.move(source, entry("b"), options).error() shouldBe null
                    return rowsOfBatches(redis.values.getValue("b"))
                }
                batchesWith(1) shouldBe listOf(1000, 1000, 500)
                lines.list.map { it.formattedMessage } shouldContain
                    "chunk_rows 1 was asked for, 1000 is used: the smallest batch of this charon"
                lines.list.clear()
                // The first batch is small, to learn how wide the rows are.
                batchesWith(2000) shouldBe listOf(1000, 1500)
                lines.list.filter { it.formattedMessage.startsWith("chunk_rows") }.shouldBeEmpty()
            } finally {
                logger.detachAppender(lines)
                database.close()
            }
        }

        // A schema of 20 kB before each of 50 small batches: a value of about 60 kB sends more than 1 MB.
        for (kind in listOf(WorkerKind.METIS, WorkerKind.POLARS)) {
            "$kind: every byte that is sent to a worker counts" {
                val name = "send-$kind"
                val (server, channel) =
                    startInProcess(
                        name,
                        if (kind == WorkerKind.METIS) FixtureMetisWorker() else FixturePolarsWorker(),
                    )
                try {
                    val gateway =
                        if (kind == WorkerKind.METIS) {
                            MetisWorkerGateway(MetisServiceGrpcKt.MetisServiceCoroutineStub(channel))
                        } else {
                            PolarsWorkerGateway(WorkerServiceGrpcKt.WorkerServiceCoroutineStub(channel))
                        }
                    val redis = MapRedis().apply { values["a"] = stream(50, 10, schema("c".repeat(20_000))) }

                    fun executor(cap: Long) =
                        CharonMoveExecutor(
                            mockk(),
                            redis,
                            workerGatewayFactory =
                                object : WorkerGatewayFactory {
                                    override fun forKind(kind: WorkerKind): WorkerGateway = gateway
                                },
                            maxMoveBytes = cap,
                        )
                    val error = executor(500_000).move(entry("a"), frame(kind, "df")).error()
                    error.shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                    error.bytes shouldBeGreaterThan 500_000
                    // The worker has no such frame.
                    executor(500_000).move(frame(kind, "df"), entry("b")).error()?.code shouldBe "source_not_found"

                    executor(5_000_000).move(entry("a"), frame(kind, "df")).error() shouldBe null
                    executor(5_000_000).move(frame(kind, "df"), entry("b")).error() shouldBe null
                    rowsOfBatches(redis.values.getValue("b")).sum() shouldBe 500

                    // Read back, only the batches count, as in every move.
                    val small = MoveOptions.newBuilder().setMaxBytes(5_000).build()
                    executor(5_000_000)
                        .move(frame(kind, "df"), entry("e"), small)
                        .error()
                        .shouldBeInstanceOf<CharonError.ByteCapExceeded>()
                } finally {
                    channel.shutdownNow()
                    server.shutdownNow()
                }
            }
        }
    })

/** [real], and every object that it gives: whatever is called [step] throws [error], as long as there is one. */
private fun <T : Any> failingAt(
    step: String,
    real: T,
    error: () -> Throwable?,
): T {
    val sql = listOf(Connection::class.java, Statement::class.java, ResultSet::class.java)
    val type = sql.firstOrNull { it.isInstance(real) } ?: return real
    @Suppress("UNCHECKED_CAST")
    return Proxy.newProxyInstance(
        type.classLoader ?: MoveMemorySpec::class.java.classLoader,
        arrayOf(type),
    ) { _, method, args ->
        if (method.name == step) error()?.let { throw it }
        try {
            method.invoke(real, *(args ?: emptyArray()))?.let { failingAt(step, it, error) }
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    } as T
}

private fun schema(column: String = "id"): Schema =
    Schema(listOf(Field(column, FieldType.nullable(ArrowType.Int(64, true)), null)))

private fun batch(
    schema: Schema,
    allocator: RootAllocator,
    rows: Int,
): VectorSchemaRoot {
    val root = VectorSchemaRoot.create(schema, allocator)
    val ids = root.getVector(0) as BigIntVector
    ids.allocateNew(rows)
    repeat(rows) { ids.set(it, it.toLong()) }
    root.rowCount = rows
    return root
}

private fun stream(
    batches: Int,
    rows: Int,
    schema: Schema = schema(),
): ByteArray =
    RootAllocator().use { allocator ->
        val all = List(batches) { batch(schema, allocator, rows) }
        try {
            finishedValue(schema, all)
        } finally {
            all.forEach { it.close() }
        }
    }

private fun rowsOfBatches(value: ByteArray): List<Int> =
    RootAllocator().use { allocator ->
        ArrowStreamReader(ByteArrayInputStream(value), allocator).use { reader ->
            generateSequence { if (reader.loadNextBatch()) reader.vectorSchemaRoot.rowCount else null }.toList()
        }
    }
