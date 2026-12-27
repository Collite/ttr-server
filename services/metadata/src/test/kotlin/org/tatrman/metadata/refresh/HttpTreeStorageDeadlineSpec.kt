// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.refresh

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Which thread closes a response that misses its deadline. With a length and two closers, the JDK could hold one of them
 * until a slow body had been read to its end, so the deadline was missed by as much. This does not depend on the machine.
 */
class HttpTreeStorageDeadlineSpec :
    StringSpec({

        /** Records who closes; [headers] and [body] run in place of the server. */
        class Recorded(
            private val headers: Recorded.() -> Int = { 200 },
            private val framing: Pair<String, String>? = "Content-Length" to "100000",
            private val connecting: Recorded.() -> Unit = {},
            private val body: Recorded.() -> Int,
        ) : HttpURLConnection(URI("http://source.example/tree").toURL()) {
            /** Who closed the connection or its stream; who closed the connection. */
            val closers = CopyOnWriteArrayList<Thread>()
            val cutters = CopyOnWriteArrayList<Thread>()
            val cut = CountDownLatch(1)

            override fun connect() = connecting()

            override fun usingProxy() = false

            override fun getResponseCode(): Int = headers()

            override fun getHeaderField(name: String?): String? =
                framing?.takeIf { it.first.equals(name, true) }?.second

            override fun disconnect() {
                cutters += Thread.currentThread()
                closers += Thread.currentThread()
                cut.countDown()
            }

            override fun getInputStream(): InputStream =
                object : InputStream() {
                    override fun read(): Int = body()

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        b[off] = body().toByte()
                        return 1
                    }

                    override fun close() {
                        closers += Thread.currentThread()
                    }
                }
        }

        fun storage(
            connection: HttpURLConnection,
            deadlineMs: Int = 200,
        ) = HttpTreeStorage("s", "http://source.example/tree", readTimeoutMs = deadlineMs) { connection }

        "a slow body with a length or in chunks: only the reader closes, also after a read past the deadline" {
            for (framing in listOf("Content-Length" to "100000", "Transfer-Encoding" to "chunked")) {
                withClue(framing) {
                    val connection =
                        Recorded(framing = framing) {
                            Thread.sleep(400)
                            0
                        }
                    shouldThrowAny { storage(connection).fetchVersion() }.message shouldBe "http_source_timeout"
                    connection.closers.toSet() shouldContainExactly setOf(Thread.currentThread())
                }
            }
        }

        "a slow body without a length: the watchdog cuts the read at the deadline, and the reader does not cut again" {
            val connection =
                Recorded(framing = null) {
                    check(cut.await(10, TimeUnit.SECONDS)) { "nobody cut the read" }
                    throw SocketException("Socket closed")
                }
            shouldThrowAny { storage(connection).fetchVersion() }.message shouldBe "http_source_timeout"
            connection.cutters.map { it.name } shouldContainExactly listOf("metadata-http-deadline")
        }

        "a connection that is made only after the watchdog fired: the reader closes it" {
            val connection =
                Recorded(connecting = { check(cut.await(10, TimeUnit.SECONDS)) { "the watchdog did not fire" } }) {
                    error("no body")
                }
            shouldThrowAny { storage(connection).fetchVersion() }.message shouldBe "http_source_timeout"
            connection.closers.last() shouldBe Thread.currentThread()
        }

        "headers that do not come: only the watchdog closes, and that ends the wait" {
            val connection =
                Recorded(
                    headers = {
                        check(cut.await(10, TimeUnit.SECONDS)) { "nobody cut the connection" }
                        throw SocketException("Socket closed")
                    },
                ) { error("no body") }
            shouldThrowAny { storage(connection).fetchVersion() }.message shouldBe "http_source_timeout"
            connection.closers.map { it.name } shouldContainExactly listOf("metadata-http-deadline")
        }

        "the headers come while the watchdog closes: the reader leaves it to the watchdog and does not read the body" {
            val connection =
                Recorded(
                    headers = {
                        check(cut.await(10, TimeUnit.SECONDS)) { "nobody cut the connection" }
                        200
                    },
                ) { error("the body was read") }
            shouldThrowAny { storage(connection).fetchVersion() }.message shouldBe "http_source_timeout"
            connection.closers.map { it.name } shouldContainExactly listOf("metadata-http-deadline")
        }

        "the headers come at the deadline: whoever wins, exactly one thread closes" {
            repeat(300) { round ->
                val connection =
                    Recorded(
                        headers = {
                            // From 0.5 ms before the deadline to 0.5 ms after it.
                            LockSupport.parkNanos(19_500_000L + round % 11 * 100_000L)
                            200
                        },
                    ) {
                        Thread.sleep(1)
                        0
                    }
                shouldThrowAny { storage(connection, 20).fetchVersion() }.message shouldBe "http_source_timeout"
                // A watchdog that won may still be on its way to the close.
                check(connection.cut.await(10, TimeUnit.SECONDS)) { "nobody closed" }
                connection.closers.toSet().size shouldBe 1
            }
        }
    })
