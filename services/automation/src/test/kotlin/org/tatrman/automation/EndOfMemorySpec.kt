// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.grpc.Status
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import org.slf4j.LoggerFactory
import java.io.IOException
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** The process ends once its own memory has run out: after its stop, once, and whatever the stop does. */
class EndOfMemorySpec :
    StringSpec({
        val heap = OutOfMemoryError("Java heap space")

        /** What the end does, in its order. */
        class Seen(
            within: Duration = Duration.ofMinutes(1),
            stop: Seen.() -> Unit = {},
        ) {
            val steps = CopyOnWriteArrayList<String>()
            val halted = CompletableDeferred<Long>()
            private val since = System.nanoTime()
            val end =
                EndOfMemory(
                    within,
                    {
                        steps += "stop"
                        stop()
                    },
                    { steps += "exit $it" },
                    {
                        steps += "halt $it"
                        halted.complete(Duration.ofNanos(System.nanoTime() - since).toMillis())
                    },
                ).apply { start() }

            suspend fun ends(vararg expected: String) =
                eventually(5.seconds) { steps.toList() shouldBe expected.toList() }
        }

        "told twice, it stops once and exits once, with a code that says why" {
            val seen = Seen()
            seen.end.hear(heap)
            seen.end.hear(OutOfMemoryError("GC overhead limit exceeded"))
            seen.ends("stop", "exit 3")
            seen.end.hear(heap)
            Thread.sleep(200)
            seen.ends("stop", "exit 3")
        }

        "it exits only when the stop has ended" {
            val open = CountDownLatch(1)
            val seen = Seen { open.await(10, TimeUnit.SECONDS) }
            seen.end.hear(heap)
            seen.ends("stop")
            Thread.sleep(200)
            seen.ends("stop")
            open.countDown()
            seen.ends("stop", "exit 3")
        }

        "whoever started the service stays until the exit, and only then" {
            val open = CountDownLatch(1)
            val seen = Seen { open.await(10, TimeUnit.SECONDS) }
            seen.end.awaitExit()
            seen.end.hear(heap)
            val main = thread { seen.end.awaitExit() }
            Thread.sleep(300)
            main.isAlive shouldBe true
            open.countDown()
            main.join(5_000)
            main.isAlive shouldBe false
            seen.ends("stop", "exit 3")
        }

        "only this process's own memory ends it, in each form in which it arrives" {
            val own =
                listOf(
                    heap,
                    OutOfMemoryError("unable to create native thread"),
                    IOException("closed", heap),
                    Status.CANCELLED.withCause(heap).asException(),
                    SQLException("Ran out of memory retrieving query results.", heap),
                    SQLException("Invalid Error: Java heap space"),
                    SQLException("Invalid Error: Cannot reserve 65536 bytes of direct buffer memory (allocated: 1)"),
                    IllegalStateException("no set", SQLException("Invalid Error: Java heap space")),
                )
            for (error in own) withClue("$error") { Seen().also { it.end.hear(error) }.ends("stop", "exit 3") }

            val ring = IllegalStateException("a")
            ring.initCause(IllegalStateException("b", ring))
            val other =
                listOf(
                    ring,
                    StackOverflowError(),
                    // The database's memory outside the heap.
                    SQLException("Out of Memory Error: could not allocate block of size 256.0 KiB"),
                    // Another service's.
                    Status.RESOURCE_EXHAUSTED.withDescription("Java heap space").asException(),
                    IllegalStateException("query_unavailable: the query service ran out of memory"),
                    SQLException("Conversion Error: Could not convert string 'Java heap space' to INT32"),
                )
            val seen = Seen()
            other.forEach(seen.end::hear)
            Thread.sleep(300)
            seen.ends()
        }

        "an error that there is no memory to look at is one of the memory" {
            val unread =
                object : IllegalStateException() {
                    override val cause: Throwable get() = throw heap
                }
            Seen().also { it.end.hear(unread) }.ends("stop", "exit 3")
        }

        "without memory for its report it ends all the same" {
            val broken =
                object : AppenderBase<ILoggingEvent>() {
                    override fun append(event: ILoggingEvent): Unit = throw heap
                }.apply { start() }
            val log = LoggerFactory.getLogger(EndOfMemory::class.java) as Logger
            log.addAppender(broken)
            try {
                Seen().also { it.end.hear(heap) }.ends("stop", "exit 3")
            } finally {
                log.detachAppender(broken)
            }
        }

        "a stop that fails does not keep it, and an exit that fails is tried again" {
            Seen { throw heap }.also { it.end.hear(heap) }.ends("stop", "exit 3")

            val exits = CopyOnWriteArrayList<Int>()
            val end =
                EndOfMemory(Duration.ofMinutes(1), {}, {
                    exits += it
                    if (exits.size == 1) throw heap
                }, {})
            end.start()
            end.hear(heap)
            eventually(5.seconds) { exits.toList() shouldBe listOf(3, 3) }
        }

        "a stop that hangs is cut when its time is over, and not before" {
            val seen = Seen(Duration.ofMillis(600)) { Thread.sleep(60_000) }
            seen.end.hear(heap)
            seen.halted.await() shouldBeGreaterThanOrEqual 600
            seen.ends("stop", "halt 3")
        }

        "a stop that is asked for twice runs once, and whoever comes second waits for its end" {
            val open = CountDownLatch(1)
            val order = CopyOnWriteArrayList<String>()
            val stop =
                Once {
                    order += "begins"
                    open.await(10, TimeUnit.SECONDS)
                    order += "ends"
                }
            val first = thread { stop.run() }
            eventually(5.seconds) { order.toList() shouldBe listOf("begins") }
            val second =
                thread {
                    stop.run()
                    order += "second"
                }
            Thread.sleep(200)
            order.toList() shouldBe listOf("begins")
            open.countDown()
            first.join()
            second.join()
            order.toList() shouldBe listOf("begins", "ends", "second")
        }
    })
