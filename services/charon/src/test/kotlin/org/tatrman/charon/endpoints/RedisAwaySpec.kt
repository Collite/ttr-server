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
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** Knows just enough of Redis to be connected to: OK to everything, no HELLO. */
private class SmallRedis(
    port: Int = 0,
) : AutoCloseable {
    private val server = ServerSocket(port, 10, InetAddress.getLoopbackAddress())
    private val lines = CopyOnWriteArrayList<Socket>()
    val port: Int = server.localPort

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
                    else -> "+OK\r\n"
                }
            line.getOutputStream().write(answer.toByteArray())
        }
    }

    override fun close() {
        server.close()
        lines.forEach { it.close() }
    }
}

class RedisAwaySpec :
    StringSpec({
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
