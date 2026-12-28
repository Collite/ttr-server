// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.RedisEntry
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val MIB = 1024L * 1024L

/** Redis in the test's own memory. What is written is only counted. */
private class StoredValues : RedisOps by mockk<RedisOps>(relaxed = true) {
    val values = ConcurrentHashMap<String, ByteArray>()
    val written = ConcurrentHashMap<String, Int>()
    var onRead: () -> Unit = {}

    override fun get(key: ByteArray): ByteArray? =
        String(key).let {
            if (it.endsWith(":schema-fp")) {
                onRead()
                "fp".toByteArray()
            } else {
                values[it]
            }
        }

    override fun strlen(key: ByteArray): Long = values[String(key)]?.size?.toLong() ?: 0

    override fun setBoth(
        key: ByteArray,
        value: ByteArray,
        otherKey: ByteArray,
        otherValue: ByteArray,
        ttlSeconds: Long?,
    ) {
        written[String(key)] = value.size
    }
}

/** A value of one column of numbers, of about [bytes]. */
private fun valueOf(bytes: Long): ByteArray =
    RootAllocator().use { allocator ->
        val schema = Schema(listOf(Field.nullable("a", ArrowType.Int(64, true))))
        VectorSchemaRoot.create(schema, allocator).use { root ->
            val out = ByteArrayOutputStream()
            ArrowStreamWriter(root, null, out).use { writer ->
                writer.start()
                var left = (bytes / 8).toInt()
                while (left > 0) {
                    val rows = minOf(left, 65_536)
                    val numbers = root.getVector(0) as BigIntVector
                    numbers.allocateNew(rows)
                    for (i in 0 until rows) numbers.set(i, i.toLong())
                    root.rowCount = rows
                    writer.writeBatch()
                    left -= rows
                }
                writer.end()
            }
            out.toByteArray()
        }
    }

private fun entry(key: String): Location = Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey(key)).build()

private fun CharonMoveExecutor.move(
    from: String,
    to: String,
): CharonError? =
    (copy(Plan(MoveRpc.COPY, entry(from), entry(to), MoveOptions.getDefaultInstance())) as? Either.Left)?.value

class SmallValuesSpec :
    StringSpec({
        for ((name, bytes) in listOf("1 kB" to 1024L, "1 MiB" to MIB, "9 MiB" to 9 * MIB)) {
            "a stored value of $name does not wait behind a large move that waits for room outside the heap" {
                val redis = StoredValues().apply { values["a"] = valueOf(bytes) }
                val memory = MoveMemory(99 * MIB, 227 * MIB)
                val executor = CharonMoveExecutor(mockk(), redis, memory = memory)
                val running = memory.open()
                running.reserveOutside(Long.MAX_VALUE)
                val large = CompletableFuture.runAsync { memory.open().use { it.reserveOutside(100 * MIB) } }
                Thread.sleep(200)
                try {
                    CompletableFuture
                        .supplyAsync { listOfNotNull(executor.move("a", "b")) }
                        .get(5, TimeUnit.SECONDS)
                        .shouldBeEmpty()
                    large.isDone shouldBe false
                } finally {
                    running.close()
                }
                large.get(10, TimeUnit.SECONDS)
                memory.reservedBytes() shouldBe 0
                memory.heldBytes() shouldBe 0
            }
        }

        "a key that does not exist is not found, however full the memory is" {
            val memory = MoveMemory(8 * MIB, 32 * MIB)
            memory.open().use { others ->
                others.reserveOutside(Long.MAX_VALUE)
                others.reserve(Long.MAX_VALUE)
                val executor = CharonMoveExecutor(mockk(), StoredValues(), memory = memory)
                CompletableFuture
                    .supplyAsync { listOfNotNull(executor.move("nothing", "b")) }
                    .get(5, TimeUnit.SECONDS)
                    .single()
                    .shouldBeInstanceOf<CharonError.SourceNotFound>()
            }
        }

        for ((n, bytes) in listOf(200 to 10 * 1024L, 64 to MIB, 64 to 2 * MIB, 16 to 5 * MIB, 16 to 9 * MIB)) {
            "$n values of ${bytes / 1024} KiB at once all work beside large moves, after a large answer of Redis" {
                val redis = StoredValues().apply { values["a"] = valueOf(bytes) }
                val memory = MoveMemory(99 * MIB, 227 * MIB)
                val executor = CharonMoveExecutor(mockk(), redis, memory = memory)
                val pool = Executors.newFixedThreadPool(n)
                // The line to Redis keeps the buffer of its largest answer.
                memory.line.forRead(64 * MIB) { }
                memory.open().use { large ->
                    large.reserveOutside(Long.MAX_VALUE)
                    large.allocator.buffer(129 * MIB).use {
                        // All have read their value before the first one goes on.
                        val all = CountDownLatch(minOf(n, 20))
                        redis.onRead = {
                            all.countDown()
                            all.await(300, TimeUnit.MILLISECONDS)
                        }
                        try {
                            List(n) { i -> pool.submit<CharonError?> { executor.move("a", "t$i") } }
                                .mapNotNull { it.get(30, TimeUnit.SECONDS) }
                                .shouldBeEmpty()
                        } finally {
                            pool.shutdownNow()
                        }
                    }
                }
                redis.written.size shouldBe n
                memory.heldBytes() shouldBe 0
            }
        }
    })
