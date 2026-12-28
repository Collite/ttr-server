// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.netty.buffer.UnpooledHeapByteBuf
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisException
import io.lettuce.core.RedisURI
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.RedisCodec
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.buffer.UnpooledByteBufAllocator
import io.netty.util.internal.PlatformDependent
import java.io.FilterInputStream
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** Knows just enough of Redis to be connected to: OK to everything, no HELLO. */
private class SmallRedis(
    port: Int = 0,
    /** So many GETs get their answers in one piece, once. */
    @Volatile private var together: Int = 1,
) : AutoCloseable {
    private val server = ServerSocket(port, 10, InetAddress.getLoopbackAddress())
    private val lines = CopyOnWriteArrayList<Socket>()
    private val heldBack = mutableListOf<String>()
    val port: Int = server.localPort
    val linesSoFar: Int get() = lines.size

    /** Reads and answers later: the answers go out with the first one after it has ended. */
    @Volatile var mute = false

    /** Takes nothing from its lines. */
    @Volatile var deaf = false

    /** Whole commands that have come. */
    @Volatile var commands = 0
        private set
    private val late = CopyOnWriteArrayList<String>()
    val waitingForAnswers: Int get() = late.size

    /** As Redis does when it goes on by itself. */
    fun goOn() {
        mute = false
        lines.last().getOutputStream().write(late.joinToString("").toByteArray())
        late.clear()
    }

    init {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val line = server.accept()
                    lines += line
                    thread(isDaemon = true) { runCatching { serve(line) } }
                }
            }
        }
    }

    private fun serve(line: Socket) {
        val from =
            object : FilterInputStream(line.getInputStream()) {
                override fun read(
                    into: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    while (deaf) Thread.sleep(20)
                    return super.read(into, offset, length)
                }
            }.buffered()

        fun number(): Int {
            val text =
                generateSequence { from.read().takeIf { it >= 0 && it != 10 } }.map { it.toChar() }.joinToString(
                    "",
                )
            check(text.isNotEmpty())
            return text.trim().drop(1).toInt()
        }
        while (true) {
            val words = List(number()) { from.readNBytes(number()).also { from.readNBytes(2) } }
            commands++
            val answer =
                when (String(words[0])) {
                    "HELLO" -> "-ERR unknown command\r\n"
                    "PING" -> "+PONG\r\n"
                    "GET" -> "value of ${String(words[1])}".let { "\$${it.length}\r\n$it\r\n" }
                    else -> "+OK\r\n"
                }
            if (mute) {
                late += answer
                continue
            }
            if (late.isNotEmpty()) {
                line.getOutputStream().write(late.joinToString("").toByteArray())
                late.clear()
            }
            if (String(words[0]) == "GET" && heldBack.size < together - 1) {
                heldBack += answer
                continue
            }
            line.getOutputStream().write((heldBack.joinToString("") + answer).toByteArray())
            if (heldBack.isNotEmpty()) {
                heldBack.clear()
                together = 1
            }
        }
    }

    override fun close() {
        server.close()
        lines.forEach { it.close() }
    }
}

/** Writes [count] values at the same time. Gives back what the client still knows of them, and how each write ended. */
private fun writeAtOnce(
    ops: LettuceRedisOps,
    count: Int,
    size: Int,
): List<Pair<WeakReference<ByteArray>, Future<Result<Unit>>>> {
    val pool = Executors.newFixedThreadPool(count) { task -> Thread(task).apply { isDaemon = true } }
    return List(count) {
        val known = CompletableFuture<WeakReference<ByteArray>>()
        val end =
            pool.submit<Result<Unit>> {
                val value = ByteArray(size)
                known.complete(WeakReference(value))
                runCatching { ops.setBoth("k".toByteArray(), value, "f".toByteArray(), ByteArray(1), null) }
            }
        known.get(10, TimeUnit.SECONDS) to end
    }.also { pool.shutdown() }
}

private suspend fun letGo(values: List<WeakReference<ByteArray>>) =
    eventually(5.seconds) {
        System.gc()
        values.count { it.get() != null } shouldBe 0
    }

private suspend fun withClient(
    redis: SmallRedis,
    timeout: String,
    test: suspend (LettuceRedisOps) -> Unit,
) {
    val client = RedisEndpoint.clientFromUrl("redis://127.0.0.1:${redis.port}?timeout=$timeout")
    try {
        test(LettuceRedisOps(client.connect(ByteArrayCodec())))
    } finally {
        client.shutdown(Duration.ZERO, Duration.ofSeconds(2))
        client.resources.shutdown()
    }
}

class RedisAwaySpec :
    StringSpec({
        "values that were sent are let go at the time limit, while the line stays open without an answer" {
            SmallRedis().use { redis ->
                withClient(redis, "1s") { ops ->
                    redis.mute = true
                    val writes = writeAtOnce(ops, 3, 1_000_000)
                    for ((_, end) in writes) {
                        end
                            .get(
                                10,
                                TimeUnit.SECONDS,
                            ).exceptionOrNull()
                            .shouldBeInstanceOf<RedisCommandTimeoutException>()
                    }
                    redis.waitingForAnswers shouldBe 3
                    letGo(writes.map { it.first })
                    // The line was only slow. It is kept, and the late answers go to nobody else.
                    redis.mute = false
                    ops.get("one".toByteArray())?.let(::String) shouldBe "value of one"
                    ops.get("two".toByteArray())?.let(::String) shouldBe "value of two"
                    redis.linesSoFar shouldBe 1
                }
            }
        }

        "values that were sent are let go at the time limit, when the line is lost and Redis stays away" {
            val redis = SmallRedis()
            withClient(redis, "2s") { ops ->
                redis.mute = true
                val writes = writeAtOnce(ops, 3, 1_000_000)
                eventually(1.seconds) { redis.waitingForAnswers shouldBe 3 }
                redis.close()
                for ((_, end) in writes) {
                    end.get(10, TimeUnit.SECONDS).exceptionOrNull().shouldBeInstanceOf<RedisException>()
                }
                letGo(writes.map { it.first })
            }
        }

        "a line that takes nothing for a whole time limit is made anew, and nothing of the value waits in it" {
            SmallRedis().use { redis ->
                withClient(redis, "1s") { ops ->
                    val before = PlatformDependent.usedDirectMemory()
                    redis.deaf = true
                    val writes = writeAtOnce(ops, 1, 32_000_000)
                    writes
                        .single()
                        .second
                        .get(10, TimeUnit.SECONDS)
                        .exceptionOrNull()
                        .shouldBeInstanceOf<RedisCommandTimeoutException>()
                    eventually(5.seconds) { redis.linesSoFar shouldBeGreaterThan 1 }
                    eventually(5.seconds) { PlatformDependent.usedDirectMemory() - before shouldBeLessThan 8_000_000 }
                    letGo(writes.map { it.first })
                    redis.deaf = false
                    eventually(20.seconds) { ops.get("one".toByteArray())?.let(::String) shouldBe "value of one" }
                }
            }
        }

        "a write that breaks on one line is not called unsent while another line writes it" {
            val write = LentWrite("script".toByteArray(), listOf("k".toByteArray()), listOf("value".toByteArray()))
            var askedInBetween: Boolean? = null
            val buffer =
                object : UnpooledHeapByteBuf(UnpooledByteBufAllocator.DEFAULT, 16, 1_000) {
                    override fun ensureWritable(bytes: Int): ByteBuf {
                        if (askedInBetween == null) {
                            // The other line has room for nothing.
                            runCatching { write.encode(Unpooled.buffer(1, 1)) }.isFailure shouldBe true
                            askedInBetween = write.neverSent
                        }
                        return super.ensureWritable(bytes)
                    }
                }
            write.encode(buffer)
            askedInBetween shouldBe false
            write.neverSent shouldBe false
        }

        "after a silence Redis is asked first, and nothing is sent until it answers again" {
            SmallRedis().use { redis ->
                withClient(redis, "2s") { ops ->
                    ops.get("one".toByteArray())
                    redis.mute = true
                    shouldThrow<RedisCommandTimeoutException> { ops.get("one".toByteArray()) }
                    val waiting = redis.waitingForAnswers
                    val started = System.nanoTime()
                    shouldThrow<RedisSilentException> { ops.checkAnswers() }
                    shouldThrow<RedisSilentException> {
                        ops.setBoth("k".toByteArray(), ByteArray(1_000_000), "f".toByteArray(), ByteArray(1), null)
                    }
                    // A second each, and not the time limit. One question went out, no value.
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 3_500
                    redis.waitingForAnswers shouldBe waiting + 1
                    redis.goOn()
                    eventually(10.seconds) { ops.get("two".toByteArray())?.let(::String) shouldBe "value of two" }
                    ops.checkAnswers()
                }
            }
        }

        "a write whose command never became whole is known as not sent, any other is not" {
            fun write() = LentWrite("script".toByteArray(), listOf("k".toByteArray()), listOf("value".toByteArray()))
            write().apply { takeBack() }.neverSent shouldBe true
            // The buffer cannot grow to the size of the command.
            val broken = write()
            shouldThrow<IndexOutOfBoundsException> { broken.encode(Unpooled.buffer(8, 16)) }
            broken.takeBack()
            broken.neverSent shouldBe true
            // Sent, and then broken when it was sent again.
            val repeated = write()
            repeated.encode(Unpooled.buffer())
            shouldThrow<IndexOutOfBoundsException> { repeated.encode(Unpooled.buffer(8, 16)) }
            repeated.takeBack()
            repeated.neverSent shouldBe false
        }

        "memory that runs out while a large value is written to the line sends nothing, and the line goes on" {
            SmallRedis().use { redis ->
                withClient(redis, "5s") { ops ->
                    ops.get("one".toByteArray())
                    // All but a little of what Java allows is taken, as by the pool of the batches.
                    val free = PlatformDependent.maxDirectMemory() - PlatformDependent.usedDirectMemory()
                    val taken = mutableListOf<ByteBuf>()
                    try {
                        var left = free - 8_000_000
                        while (left > 0) {
                            val size = minOf(left, 256_000_000L).toInt()
                            taken += UnpooledByteBufAllocator.DEFAULT.directBuffer(size)
                            left -= size
                        }
                        val before = redis.commands
                        shouldThrow<NotSentException> {
                            ops.setBoth("k".toByteArray(), ByteArray(32_000_000), "f".toByteArray(), ByteArray(1), null)
                        }
                        redis.commands shouldBe before
                    } finally {
                        taken.forEach { it.release() }
                    }
                    ops.setBoth("k".toByteArray(), ByteArray(32_000_000), "f".toByteArray(), ByteArray(1), null)
                    ops.get("one".toByteArray())?.let(::String) shouldBe "value of one"
                }
            }
        }

        "a write that was given up is a whole command still, and has nothing of the value" {
            fun sent(write: LentWrite): List<String> {
                val buffer = Unpooled.buffer()
                write.encode(buffer)
                val words = buffer.toString(Charsets.UTF_8).split("\r\n").dropLast(1)
                words.chunked(2).forEach { (size, word) -> size shouldBe "${'$'}${word.length}" }
                words.chunked(2).size shouldBe write.count()
                return words.chunked(2).map { it[1] }
            }
            val write =
                LentWrite(
                    "script".toByteArray(),
                    listOf("k", "f").map(String::toByteArray),
                    listOf("value", "fp", "60").map(String::toByteArray),
                )
            sent(write) shouldBe listOf("script", "2", "k", "f", "value", "fp", "60")
            write.takeBack()
            sent(write) shouldBe listOf("return redis.status_reply('given up')", "2", "k", "f", "", "", "")
        }

        "memory that runs out in the middle of an answer fails that command alone, and no other gets its value" {
            // The answers to the first two GETs come together, so the second is there when the first one breaks.
            SmallRedis(together = 2).use { redis ->
                val client = RedisEndpoint.clientFromUrl("redis://127.0.0.1:${redis.port}?timeout=5s")
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val fails = AtomicBoolean(true)
                    val codec =
                        object : RedisCodec<ByteArray, ByteArray> by ByteArrayCodec() {
                            override fun decodeValue(bytes: ByteBuffer): ByteArray {
                                if (fails.getAndSet(false)) throw OutOfMemoryError("Java heap space")
                                return ByteArrayCodec.INSTANCE.decodeValue(bytes)
                            }
                        }
                    val ops = LettuceRedisOps(client.connect(codec))
                    val answers =
                        listOf("one", "two")
                            .map { key ->
                                key to
                                    pool.submit<Result<String?>> {
                                        runCatching {
                                            ops
                                                .get(
                                                    key.toByteArray(),
                                                )?.let(::String)
                                        }
                                    }
                            }.associate { (key, answer) -> key to answer.get(20, TimeUnit.SECONDS) }
                    answers.values.count { it.isFailure } shouldBe 1
                    answers.filterValues { it.isSuccess }.forEach { (key, answer) ->
                        answer.getOrThrow() shouldBe
                            "value of $key"
                    }
                    // Nobody has to restart anything.
                    for (key in listOf("one", "two", "three")) {
                        ops.get(key.toByteArray())?.let(::String) shouldBe "value of $key"
                    }
                    redis.linesSoFar shouldBe 2
                } finally {
                    pool.shutdownNow()
                    client.shutdown(Duration.ZERO, Duration.ofSeconds(2))
                    client.resources.shutdown()
                }
            }
        }

        "while Redis is away no value is kept, and later writes work again" {
            val first = SmallRedis()
            val address =
                RedisURI
                    .builder()
                    .withHost("127.0.0.1")
                    .withPort(first.port)
                    .withTimeout(Duration.ofMillis(300))
                    .build()
            val client = RedisClient.create(address)
            try {
                val connection = client.connect(ByteArrayCodec())
                val ops = LettuceRedisOps(connection)
                ops.setBoth(ByteArray(1), ByteArray(1), ByteArray(1), ByteArray(1), null)
                first.close()
                eventually(5.seconds) { connection.isOpen shouldBe false }
                val values =
                    List(3) {
                        val value = ByteArray(1_000_000)
                        shouldThrow<RedisException> {
                            ops.setBoth(
                                ByteArray(1),
                                value,
                                ByteArray(1),
                                ByteArray(1),
                                null,
                            )
                        }
                        WeakReference(value)
                    }
                eventually(5.seconds) {
                    System.gc()
                    values.count { it.get() != null } shouldBe 0
                }
                SmallRedis(first.port).use {
                    eventually(20.seconds) { ops.setBoth(ByteArray(1), ByteArray(1), ByteArray(1), ByteArray(1), null) }
                }
            } finally {
                client.shutdown(Duration.ZERO, Duration.ofSeconds(2))
            }
        }
    })
