// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.lettuce.core.RedisClient
import io.lettuce.core.codec.ByteArrayCodec
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.core.CommitUnknownException
import org.tatrman.charon.core.WriteRefusedException
import org.tatrman.transfer.v1.RedisEntry
import org.tatrman.transfer.v1.SeaweedBlob
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/**
 * Both client libraries send a write again when its answer does not come. A refusal of the repeat says nothing about the
 * first try, which may be stored. The clients here are the real ones, the servers are small stand-ins.
 */
class RepeatedWriteSpec :
    StringSpec({
        val store = StoreStandIn()
        val redis = RedisStandIn()
        val s3 =
            S3Client
                .builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://127.0.0.1:${store.port}"))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("a", "b")))
                .build()
        val client = RedisClient.create("redis://127.0.0.1:${redis.port}")
        val ops = LettuceRedisOps(client.connect(ByteArrayCodec.INSTANCE))

        fun copyObject() {
            val endpoint = SeaweedEndpoint(s3)
            endpoint.setLocation(
                SeaweedBlob
                    .newBuilder()
                    .setBucket("bucket")
                    .setKey("k")
                    .build(),
            )
            endpoint.commit(endpoint.begin(Schema(emptyList())))
        }

        fun setValue() {
            val endpoint = RedisEndpoint(ops)
            endpoint.setLocation(RedisEntry.newBuilder().setKey("k").build())
            endpoint.commit(endpoint.begin(Schema(emptyList())))
        }

        beforeTest {
            store.reset()
            redis.reset()
        }
        afterSpec {
            client.shutdown()
            s3.close()
            store.close()
            redis.close()
        }

        for ((first, name) in listOf(StoreStandIn.CUT to "its answer is lost", 500 to "the store answers 500")) {
            for (second in listOf(403, 404, 409)) {
                "object storage: the copy is stored, $name, the repeat gets $second: unknown" {
                    store.copies += listOf(first, second)
                    shouldThrow<CommitUnknownException> { copyObject() }
                    store.stored shouldBe true
                }
            }
        }

        "object storage: the first copy is refused: refused" {
            store.copies += 403
            shouldThrow<WriteRefusedException> { copyObject() }
            store.stored shouldBe false
        }

        "object storage: the answer is lost and the repeat succeeds: the move succeeds" {
            store.copies += listOf(StoreStandIn.CUT, 200)
            copyObject()
            store.stored shouldBe true
        }

        for (refusal in listOf(
            "OOM command not allowed",
            "READONLY read only replica",
            "LOADING loading the dataset",
        )) {
            "redis: the write is stored, its answer is lost, the repeat gets ${refusal.substringBefore(' ')}: unknown" {
                redis.writes += listOf(RedisStandIn.CUT, refusal)
                shouldThrow<CommitUnknownException> { setValue() }
                redis.stored shouldBe true
            }
        }

        "redis: the first write is refused: refused, also when the line was lost before it" {
            redis.writes += listOf(RedisStandIn.CUT, RedisStandIn.OK, "OOM command not allowed")
            setValue()
            redis.stored = false
            shouldThrow<WriteRefusedException> { setValue() }
            redis.stored shouldBe false
        }
    })

/** Answers each copy to the real key with the next status. [CUT] and a 5xx carry the copy out first, a 4xx does not. */
private class StoreStandIn : AutoCloseable {
    val copies = ConcurrentLinkedQueue<Int>()

    @Volatile var stored = false

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    val port: Int get() = server.address.port

    init {
        server.createContext("/") { exchange -> exchange.use(::answer) }
        server.start()
    }

    fun reset() {
        copies.clear()
        stored = false
    }

    private fun answer(exchange: HttpExchange) {
        exchange.requestBody.readAllBytes()
        if (!exchange.requestHeaders.containsKey("x-amz-copy-source")) return exchange.sendResponseHeaders(200, -1)
        val status = copies.poll() ?: 200
        if (status !in 400..499) stored = true
        // Closing the exchange without an answer cuts the line.
        if (status == CUT) return
        val body = if (status == 200) "<CopyObjectResult><ETag>e</ETag></CopyObjectResult>" else "<Error/>"
        exchange.sendResponseHeaders(status, body.length.toLong())
        exchange.responseBody.write(body.toByteArray())
    }

    override fun close() = server.stop(0)

    companion object {
        const val CUT = 0
    }
}

/** Answers each EVAL with the next entry. [CUT] and [OK] carry it out, any other text is an error of Redis. */
private class RedisStandIn : AutoCloseable {
    val writes = ConcurrentLinkedQueue<String>()

    @Volatile var stored = false

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val line = server.accept()
                    thread(isDaemon = true) { line.use { runCatching { serve(it) } } }
                }
            }
        }
    }

    fun reset() {
        writes.clear()
        stored = false
    }

    private fun serve(line: Socket) {
        val input = DataInputStream(line.getInputStream().buffered())

        fun number(): Int {
            val text = StringBuilder()
            while (true) {
                val c = input.readByte().toInt().toChar()
                if (c == '\n') {
                    return text
                        .drop(1)
                        .trim()
                        .toString()
                        .toInt()
                }
                text.append(c)
            }
        }

        while (true) {
            val words = List(number()) { ByteArray(number()).also(input::readFully).also { input.skipBytes(2) } }
            val answer =
                when (String(words.first()).uppercase()) {
                    "HELLO" -> "-ERR unknown command"
                    "PING" -> "+PONG"
                    "EVAL" -> write() ?: return
                    else -> "+OK"
                }
            line.getOutputStream().write("$answer\r\n".toByteArray())
        }
    }

    /** Null cuts the line. */
    private fun write(): String? {
        val next = writes.poll() ?: OK
        if (next == CUT || next == OK) stored = true
        return if (next == CUT) {
            null
        } else if (next == OK) {
            "+OK"
        } else {
            "-$next"
        }
    }

    override fun close() = server.close()

    companion object {
        const val CUT = "cut"
        const val OK = "ok"
    }
}
