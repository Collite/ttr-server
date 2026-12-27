// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.grpc.Context
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.tatrman.charon.endpoints.H2TestSupport
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.MoveResult
import org.tatrman.transfer.v1.RedisEntry
import java.io.ByteArrayInputStream
import java.sql.Connection
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

private const val MIB = 1024L * 1024L

/** Redis in the test's own memory. */
private class Values : RedisOps by mockk<RedisOps>() {
    override fun checkAnswers() = Unit

    val values = ConcurrentHashMap<String, ByteArray>()
    var onWrite: (String) -> Unit = {}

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
        onWrite(String(key))
        values[String(key)] = value
    }
}

/** Counts how often a connection was taken, and how many are out now. */
private class Counting(
    val database: HikariConnectionProvider = HikariConnectionProvider(),
) : DbConnectionProvider by database {
    val taken = AtomicInteger()
    val out = AtomicInteger()

    /** Hears before each connection how many were taken so far. */
    var onOpen: (Int) -> Unit = {}

    override fun open(handle: ConnectionHandle): Connection {
        onOpen(taken.get())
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

private class Setup(
    heapMib: Long = 64,
    outsideMib: Long = 160,
    waitMillis: Long = 20_000,
) : AutoCloseable {
    val redis = Values()
    val provider = Counting()
    val memory = MoveMemory(heapMib * MIB, outsideMib * MIB, waitMillis)
    private val db = H2TestSupport.handle("tables")
    val executor =
        CharonMoveExecutor(
            mockk(),
            redis,
            connectionRegistry = ConnectionRegistry.of(listOf(db)),
            dbProvider = provider,
            memory = memory,
        )

    fun sql(vararg statements: String) = H2TestSupport.exec(provider.database, db, *statements)

    /** Made while it is read, so the database keeps nothing. A row has 1,000 letters: 24,000 rows are 24 MB. */
    fun table(
        name: String,
        rows: Int,
    ) = sql(
        "CREATE OR REPLACE VIEW public.$name AS SELECT g AS a, REPEAT('x', 1000) AS b FROM system_range(1, $rows) t(g)",
    )

    fun move(
        table: String,
        key: String = "t",
    ): Either<CharonError, MoveResult> =
        moveFrom(
            Location
                .newBuilder()
                .setDbTable(
                    DbTable
                        .newBuilder()
                        .setConnectionId("tables")
                        .setSchema("public")
                        .setTable(table),
                ).build(),
            key,
        )

    fun moveStored(
        from: String,
        key: String,
    ) = moveFrom(Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey(from)).build(), key)

    private fun moveFrom(
        source: Location,
        key: String,
    ): Either<CharonError, MoveResult> {
        val target = Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey(key)).build()
        return executor.copy(Plan(MoveRpc.COPY, source, target, MoveOptions.getDefaultInstance()))
    }

    fun nothingHeld() {
        memory.reservedBytes() shouldBe 0
        memory.heldBytes() shouldBe 0
        memory.lostBytes() shouldBe 0
        provider.out.get() shouldBe 0
        // The turn is free, and so is all room.
        memory.open().use { it.tryTurn(Long.MAX_VALUE) shouldBe true }
    }

    override fun close() = provider.database.close()
}

private fun rowsOf(value: ByteArray): Long =
    RootAllocator().use { allocator ->
        ArrowStreamReader(ByteArrayInputStream(value), allocator).use { reader ->
            var rows = 0L
            while (reader.loadNextBatch()) rows += reader.vectorSchemaRoot.rowCount
            rows
        }
    }

private fun Either<CharonError, MoveResult>.error(): CharonError? = (this as? Either.Left)?.value

class LargeTableSpec :
    StringSpec({
        "a large table that finds the turn taken gives everything back, waits, and is read anew" {
            Setup().use { s ->
                s.table("large", 24_000)
                val other = s.memory.open()
                other.tryTurn(MIB) shouldBe true
                val move = CompletableFuture.supplyAsync { s.move("large") }
                eventually(15.seconds) {
                    s.provider.taken.get() shouldBe 1
                    s.provider.out.get() shouldBe 0
                }
                eventually(5.seconds) { s.memory.heldBytes() shouldBe 0 }
                s.memory.reservedBytes() shouldBe 0
                move.isDone shouldBe false
                s.redis.values.keys
                    .shouldBeEmpty()
                // The table changes between the two reads.
                s.table("large", 20_000)
                other.close()
                val result = move.get(30, TimeUnit.SECONDS).shouldBeInstanceOf<Either.Right<MoveResult>>().value
                result.rowCount shouldBe 20_000
                rowsOf(s.redis.values.getValue("t")) shouldBe 20_000
                s.provider.taken.get() shouldBe 2
                s.nothingHeld()
            }
        }

        "while a large table is read for the second time, another value still finds room on the heap" {
            Setup().use { s ->
                s.table("medium", 5_000)
                s.move("medium", "stored").error() shouldBe null
                s.table("large", 24_000)
                val secondRead = CountDownLatch(1)
                val goOn = CountDownLatch(1)
                val before = s.provider.taken.get()
                s.provider.onOpen = {
                    if (it == before + 1) {
                        secondRead.countDown()
                        goOn.await(30, TimeUnit.SECONDS)
                    }
                }
                val other = s.memory.open()
                other.tryTurn(MIB) shouldBe true
                val large = CompletableFuture.supplyAsync { s.move("large") }
                eventually(15.seconds) {
                    s.provider.taken.get() shouldBe before + 1
                    s.provider.out.get() shouldBe 0
                }
                other.close()
                secondRead.await(15, TimeUnit.SECONDS) shouldBe true
                // The table has the turn and is about to be read. 5 MB from Redis to Redis go past it.
                val stored = CompletableFuture.supplyAsync { s.moveStored("stored", "copy") }
                try {
                    stored.get(5, TimeUnit.SECONDS).error() shouldBe null
                } finally {
                    goOn.countDown()
                }
                large.get(30, TimeUnit.SECONDS).error() shouldBe null
                s.nothingHeld()
            }
        }

        "a large table reads once when the turn is free, and a small one never needs it" {
            Setup().use { s ->
                s.table("large", 24_000)
                s.table("small", 500)
                s.move("large").error() shouldBe null
                s.provider.taken.get() shouldBe 1
                s.memory.open().use { other ->
                    other.tryTurn(MIB) shouldBe true
                    s.move("small").error() shouldBe null
                }
                s.provider.taken.get() shouldBe 2
                s.nothingHeld()
            }
        }

        "when the turn does not come in time, the answer is that memory is exhausted, and nothing is written" {
            Setup(waitMillis = 500).use { s ->
                s.table("large", 24_000)
                val other = s.memory.open()
                other.tryTurn(MIB) shouldBe true
                val started = System.nanoTime()
                s.move("large").error().shouldBeInstanceOf<CharonError.MemoryExhausted>()
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 10_000
                s.provider.taken.get() shouldBe 1
                s.redis.values.keys
                    .shouldBeEmpty()
                other.close()
                s.nothingHeld()
            }
        }

        "memory that runs out in both reads ends the move, and there is no third read" {
            // 24 MB of rows and only 24 MiB for all of Arrow, of which 23 are needed for the last batch before the end.
            Setup(outsideMib = 24).use { s ->
                s.table("large", 24_000)
                s.move("large").error().shouldBeInstanceOf<CharonError.MemoryExhausted>()
                s.provider.taken.get() shouldBe 2
                s.redis.values.keys
                    .shouldBeEmpty()
                s.nothingHeld()
            }
        }

        "a failure after the turn was taken gives the turn back" {
            Setup().use { s ->
                s.table("large", 24_000)
                s.redis.onWrite = { throw IllegalStateException("Redis fails") }
                s.move("large").error().shouldBeInstanceOf<CharonError.CommitOutcomeUnknown>()
                // It may have been written, so it is not read again.
                s.provider.taken.get() shouldBe 1
                s.nothingHeld()
            }
        }

        "the connection is given back before the value waits for room on the heap" {
            Setup().use { s ->
                s.table("large", 18_000)
                val other = s.memory.open()
                other.reserve(64 * MIB)
                val move = CompletableFuture.supplyAsync { s.move("large") }
                eventually(15.seconds) {
                    s.provider.taken.get() shouldBe 1
                    s.provider.out.get() shouldBe 0
                }
                move.isDone shouldBe false
                other.close()
                move.get(30, TimeUnit.SECONDS).error() shouldBe null
                s.nothingHeld()
            }
        }

        "many large and small tables at once over two connections all work" {
            Setup(waitMillis = 60_000).use { s ->
                s.table("large", 24_000)
                s.table("small", 500)
                val pool = Executors.newFixedThreadPool(6)
                try {
                    val moves =
                        List(18) { i ->
                            pool.submit<CharonError?> {
                                s
                                    .move(
                                        if (i % 3 ==
                                            0
                                        ) {
                                            "small"
                                        } else {
                                            "large"
                                        },
                                        "t$i",
                                    ).error()
                            }
                        }
                    moves.map { it.get(120, TimeUnit.SECONDS) }.filterNotNull().shouldBeEmpty()
                    s.redis.values.size shouldBe 18
                } finally {
                    pool.shutdownNow()
                }
                s.nothingHeld()
            }
        }

        "a caller that has gone, or has no time left, gets no turn" {
            val memory = MoveMemory(8 * MIB, 32 * MIB)
            val other = memory.open()
            other.tryTurn(MIB) shouldBe true
            val timer = Executors.newSingleThreadScheduledExecutor()
            try {
                Context.current().withDeadlineAfter(200, TimeUnit.MILLISECONDS, timer).use { context ->
                    context.call { memory.open().use { shouldThrow<NoRoomException> { it.takeTurn(MIB) } } }
                }
                val gone = Context.current().withCancellation()
                val waiting =
                    CompletableFuture.supplyAsync {
                        gone.call { memory.open().use { runCatching { it.takeTurn(MIB) }.exceptionOrNull() } }
                    }
                Thread.sleep(200)
                gone.cancel(null)
                other.close()
                waiting.get(10, TimeUnit.SECONDS).shouldBeInstanceOf<NoRoomException>()
                memory.open().use { it.tryTurn(MIB) shouldBe true }
            } finally {
                timer.shutdownNow()
            }
        }

        "large values of known size take their room outside the heap in turn, small ones pass" {
            val memory = MoveMemory(8 * MIB, 70 * MIB, waitMillis = 200)
            memory.open().use { first ->
                first.reserveOutside(30 * MIB)
                memory.open().use { shouldThrow<NoRoomException> { it.reserveOutside(30 * MIB) } }
                memory.open().use { it.reserveOutside(MIB) }
            }
            memory.open().use { it.reserveOutside(30 * MIB) }
        }
    })
