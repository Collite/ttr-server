// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.lettuce.core.codec.ByteArrayCodec
import io.netty.util.internal.PlatformDependent
import org.apache.arrow.memory.AllocationListener
import org.apache.arrow.memory.OutOfMemoryException
import org.apache.arrow.memory.RootAllocator
import org.tatrman.charon.endpoints.LettuceRedisOps
import org.tatrman.charon.endpoints.RedisEndpoint
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

private const val MIB = 1024L * 1024

/** Answers a GET with as many bytes as its key says, and OK to everything else. */
private class LargeRedis : AutoCloseable {
    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val port: Int = server.localPort

    init {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val line = server.accept()
                    thread(isDaemon = true) {
                        runCatching {
                            val from = line.getInputStream().buffered()
                            val to = line.getOutputStream()

                            fun number() =
                                generateSequence { from.read().takeIf { it >= 0 && it != 10 } }
                                    .map { it.toChar() }
                                    .joinToString("")
                                    .trim()
                                    .drop(1)
                                    .toInt()
                            while (true) {
                                val words = List(number()) { from.readNBytes(number()).also { from.readNBytes(2) } }
                                when (String(words[0])) {
                                    "HELLO" -> to.write("-ERR unknown command\r\n".toByteArray())
                                    "GET" -> {
                                        val size = String(words[1]).toInt()
                                        to.write("${'$'}$size\r\n".toByteArray())
                                        repeat(size / 65_536) { to.write(ByteArray(65_536)) }
                                        to.write(ByteArray(size % 65_536))
                                        to.write("\r\n".toByteArray())
                                    }
                                    else -> to.write("+OK\r\n".toByteArray())
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun close() = server.close()
}

/** The most that Java's libraries for the network hold outside the heap while [run] works. */
private fun peakWhile(run: () -> Unit): Long {
    val peak = AtomicLong(PlatformDependent.usedDirectMemory())
    val done = CompletableFuture<Unit>()
    val look =
        thread(isDaemon = true) {
            while (!done.isDone) peak.accumulateAndGet(PlatformDependent.usedDirectMemory(), ::maxOf)
        }
    run()
    done.complete(Unit)
    look.join()
    return peak.get()
}

class LineRoomSpec :
    StringSpec({
        fun memory(
            mib: Int,
            waitMillis: Long = 100,
        ) = MoveMemory(MIB, mib * MIB, waitMillis)

        fun MoveMemory.counted() = allocator.allocatedMemory

        "what the client really takes for large values stays within what is counted" {
            LargeRedis().use { redis ->
                val client = RedisEndpoint.clientFromUrl("redis://127.0.0.1:${redis.port}?timeout=30s")
                try {
                    val ops = LettuceRedisOps(client.connect(ByteArrayCodec()))
                    ops.get("10".toByteArray())
                    val memory = memory(400)
                    val before = PlatformDependent.usedDirectMemory()
                    for (mib in listOf(20, 64, 63)) {
                        val bytes = mib * MIB - 1000
                        var most = 0L
                        val peak =
                            peakWhile {
                                memory.line.forRead(bytes) {
                                    most = memory.counted()
                                    ops.get("$bytes".toByteArray())!!.size.toLong() shouldBe bytes
                                }
                            }
                        println("read $mib MiB: counted ${most / MIB}, taken ${(peak - before) / MIB}")
                        (peak - before) shouldBeLessThanOrEqual most + LineRoom.SMALL
                        val left = PlatformDependent.usedDirectMemory() - before
                        println("  after it: counted ${memory.line.keptBytes / MIB}, kept ${left / MIB}")
                        left shouldBeLessThanOrEqual memory.line.keptBytes + LineRoom.SMALL
                    }
                    val value = ByteArray(64 * MIB.toInt() - 1000)
                    var most = 0L
                    val peak =
                        peakWhile {
                            memory.line.forWrite(value.size.toLong()) {
                                most = memory.counted()
                                ops.setBoth("k".toByteArray(), value, "f".toByteArray(), ByteArray(8), null)
                            }
                        }
                    println("write 64 MiB: counted ${most / MIB}, taken ${(peak - before) / MIB}")
                    (peak - before) shouldBeLessThanOrEqual most + LineRoom.SMALL
                    memory.counted() shouldBe memory.line.keptBytes
                } finally {
                    client.shutdown(Duration.ZERO, Duration.ofSeconds(2))
                    client.resources.shutdown()
                }
            }
        }

        "many small answers before a large one take nothing more than is counted" {
            LargeRedis().use { redis ->
                val client = RedisEndpoint.clientFromUrl("redis://127.0.0.1:${redis.port}?timeout=30s")
                try {
                    val ops = LettuceRedisOps(client.connect(ByteArrayCodec()))
                    ops.get("10".toByteArray())
                    val memory = memory(400)
                    val before = PlatformDependent.usedDirectMemory()

                    fun read(bytes: Long) =
                        memory.line.forRead(bytes) {
                            ops.get("$bytes".toByteArray())!!.size.toLong() shouldBe
                                bytes
                        }
                    val large = 64 * MIB - 1000
                    read(large)
                    val first = PlatformDependent.usedDirectMemory() - before
                    // What was read must not stay in the client's buffer, or the large answer comes on top of it.
                    repeat(45) { read(MIB) }
                    val peak = peakWhile { read(large) } - before
                    val left = PlatformDependent.usedDirectMemory() - before
                    println(
                        "buffer after 64 MiB: ${first / MIB}; after 45 of 1 MiB and one of 64 more: ${left / MIB}, at most ${peak / MIB}; counted ${memory.line.keptBytes / MIB}",
                    )
                    peak shouldBeLessThanOrEqual memory.line.keptBytes + LineRoom.SMALL
                    left shouldBeLessThanOrEqual memory.line.keptBytes + LineRoom.SMALL
                } finally {
                    client.shutdown(Duration.ZERO, Duration.ofSeconds(2))
                    client.resources.shutdown()
                }
            }
        }

        "the largest answer stays counted, and a smaller one takes nothing more" {
            val memory = memory(100)
            memory.line.forRead(20 * MIB) { memory.counted() } shouldBe 2 * LineRoom.needFor(20 * MIB)
            memory.counted() shouldBe LineRoom.needFor(20 * MIB)
            memory.line.forRead(10 * MIB) { memory.counted() } shouldBe LineRoom.needFor(20 * MIB)
            // The probes and the answers to callers look at the moves alone.
            memory.heldBytes() shouldBe 0
            memory.line.lineLost()
            memory.counted() shouldBe 0
        }

        "a command without room is never sent" {
            val memory = memory(40)
            memory.allocator.buffer(20 * MIB).use {
                var sent = false
                shouldThrow<NoRoomException> { memory.line.forWrite(20 * MIB) { sent = true } }
                shouldThrow<NoRoomException> { memory.line.forRead(20 * MIB) { sent = true } }
                sent shouldBe false
                memory.counted() shouldBe 20 * MIB
            }
            // More than there is at all: waiting cannot help.
            shouldThrow<OutOfMemoryException> { memory.line.forWrite(60 * MIB) { } }
            memory.counted() shouldBe 0
        }

        "a write waits for the room that another one gives back" {
            val memory = memory(40, 5_000)
            val other = memory.allocator.buffer(30 * MIB)
            val write = CompletableFuture.supplyAsync { memory.line.forWrite(20 * MIB) { "sent" } }
            Thread.sleep(200)
            write.isDone shouldBe false
            other.close()
            write.get() shouldBe "sent"
        }

        "a read that fails keeps its count, unless the line went with it" {
            val memory = memory(100)
            shouldThrow<IllegalStateException> { memory.line.forRead(20 * MIB) { error("no answer") } }
            memory.line.keptBytes shouldBe LineRoom.needFor(20 * MIB)
            shouldThrow<IllegalStateException> {
                memory.line.forRead(30 * MIB) {
                    memory.line.lineLost()
                    error("line lost")
                }
            }
            memory.line.keptBytes shouldBe 0
            memory.counted() shouldBe 0
        }

        "Arrow's buffers are counted as its pool stores them" {
            RootAllocator(AllocationListener.NOOP, 400 * MIB, PoolSizes).use { allocator ->
                // The numbers of a batch of 65,536 rows with their marks: a little over half a MiB.
                val before = PlatformDependent.usedDirectMemory()
                val buffers = List(240) { allocator.buffer(532_480) }
                val taken = PlatformDependent.usedDirectMemory() - before
                println("240 buffers: counted ${allocator.allocatedMemory / MIB}, taken ${taken / MIB}")
                taken shouldBeGreaterThan 240 * 532_480L
                taken shouldBeLessThanOrEqual allocator.allocatedMemory * 108 / 100 + 8 * MIB
                buffers.forEach { it.close() }
            }
            for ((asked, counted) in mapOf(
                1L to 1024L,
                5000L to 5120L,
                532_480L to 655_360L,
                MIB to MIB,
                5 * MIB + 1 to 5 * MIB + 1024,
            )) {
                PoolSizes.getRoundedSize(asked) shouldBe counted
            }
        }
    })
