// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisException
import io.lettuce.core.RedisURI
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.RedisCodec
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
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
        val from = line.getInputStream().buffered()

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
            val answer =
                when (String(words[0])) {
                    "HELLO" -> "-ERR unknown command\r\n"
                    "PING" -> "+PONG\r\n"
                    "GET" -> "value of ${String(words[1])}".let { "\$${it.length}\r\n$it\r\n" }
                    else -> "+OK\r\n"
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

class RedisAwaySpec :
    StringSpec({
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
