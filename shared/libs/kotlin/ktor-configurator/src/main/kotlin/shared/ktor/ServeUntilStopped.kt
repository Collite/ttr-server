// SPDX-License-Identifier: Apache-2.0
package shared.ktor

import io.ktor.server.application.ServerReady
import io.ktor.server.engine.EmbeddedServer
import org.slf4j.LoggerFactory
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/** The exit code of a process whose server was lost. 1 is a start that failed. */
const val LOST_SERVER_EXIT_CODE = 4

/**
 * Starts this server and waits until the process is stopped, as `start(wait = true)` does. A server that is lost while
 * the process goes on ends the process, with one error line and the code [LOST_SERVER_EXIT_CODE]. Without this the
 * process would end with 0, as if somebody had told it to, or go on although it answers no more.
 *
 * A server is lost when its wait ends although nobody stops the process, and when one of its [ports] was open and then
 * refuses three knocks in a row. No answer in time is no refusal: a server that is only slow, or that takes connections
 * and serves none, is left to the liveness probe. The knocks begin when this server has its port, so a start may take
 * its time. While the process is being stopped, nothing here ends it.
 *
 * @param ports where to knock, on this machine's own address. A process with a second server names that one's port
 *   and this server's own.
 * @param within the process is gone after this time at the latest, whatever its shutdown hooks do.
 * @param beforeTheEnd for a process that can end itself in a way of its own too: it does not return once that began.
 */
fun EmbeddedServer<*, *>.serveUntilStopped(
    ports: List<Int> = engineConfig.connectors.map { it.port },
    within: Duration = Duration.ofSeconds(10),
    beforeTheEnd: () -> Unit = {},
) = ServerWatch(ports, within, beforeTheEnd).serve(this)

/**
 * Its two threads are there from the start, and what they do in the end needs no new memory: the lack of it is what
 * mostly loses a server.
 */
internal class ServerWatch(
    ports: List<Int>,
    within: Duration,
    private val beforeTheEnd: () -> Unit,
    every: Duration = Duration.ofSeconds(5),
) {
    private val ports = ports.toIntArray()
    private val refusals = Array(ports.size) { Refusals() }
    private val within = within.toNanos()
    private val every = every.toMillis()

    @Volatile private var ready = false

    @Volatile private var stopped = false
    private val lost = AtomicBoolean()

    /** Only Java runs it, when it begins to stop. */
    private val stopping = Thread({ stopped = true }, "server-stopping")
    private val knocking = Thread(::knock, "server-knock").apply { isDaemon = true }
    private val limit = Thread(::haltWhenLate, "server-end-limit").apply { isDaemon = true }

    fun serve(server: EmbeddedServer<*, *>) {
        Runtime.getRuntime().addShutdownHook(stopping)
        // Before that somebody else may have the port, and its going would look like a loss.
        server.monitor.subscribe(ServerReady) { ready = true }
        limit.start()
        knocking.start()
        server.start(wait = true)
        end("its wait ended")
    }

    private fun knock() {
        while (!ready) pause(PAUSE_MILLIS)
        while (true) {
            for (i in ports.indices) {
                if (stopped) return
                if (refusals[i].lost(knockAt(ports[i]))) return end("nobody listens on its port any more", ports[i])
            }
            pause(every)
        }
    }

    private fun knockAt(port: Int): Knock =
        try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), ANSWER_MILLIS) }
            Knock.OPEN
        } catch (_: ConnectException) {
            Knock.REFUSED
        } catch (_: Throwable) {
            // Also when there is no memory to ask with.
            Knock.NO_ANSWER
        }

    private fun end(
        how: String,
        port: Int? = null,
    ) {
        beforeTheEnd()
        if (isStopping()) return
        if (lost.compareAndSet(false, true)) {
            LockSupport.unpark(limit)
            report(how, port)
        }
        while (true) {
            try {
                Runtime.getRuntime().exit(LOST_SERVER_EXIT_CODE)
            } catch (_: Throwable) {
                pause(PAUSE_MILLIS)
            }
        }
    }

    private fun report(
        how: String,
        port: Int?,
    ) {
        try {
            log.error(
                "The server is lost: {}{}. Nobody stops this process, so it ends itself with the exit code {}",
                how,
                if (port == null) "" else " ($port)",
                LOST_SERVER_EXIT_CODE,
            )
        } catch (_: Throwable) {
            // The end does not depend on its report.
        }
    }

    /** Java gives a hook back until the first moment of a stop, and refuses from then on. */
    private fun isStopping(): Boolean {
        while (true) {
            try {
                Runtime.getRuntime().removeShutdownHook(stopping)
                return false
            } catch (_: IllegalStateException) {
                return true
            } catch (_: Throwable) {
                pause(PAUSE_MILLIS)
            }
        }
    }

    private fun haltWhenLate() {
        while (!lost.get()) LockSupport.park(this)
        val since = System.nanoTime()
        while (System.nanoTime() - since < within) pause(PAUSE_MILLIS)
        Runtime.getRuntime().halt(LOST_SERVER_EXIT_CODE)
    }

    private fun pause(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: Throwable) {
            // None of these threads may end before the process.
        }
    }

    private companion object {
        const val ANSWER_MILLIS = 1_000
        const val PAUSE_MILLIS = 100L
        val log = LoggerFactory.getLogger(ServerWatch::class.java)
    }
}

internal enum class Knock { OPEN, REFUSED, NO_ANSWER }

/** What the knocks at one port have said. */
internal class Refusals {
    private var open = false
    private var inARow = 0

    /** True at the third refusal in a row of a port that was open. */
    fun lost(knock: Knock): Boolean {
        if (knock == Knock.OPEN) open = true
        inARow = if (open && knock == Knock.REFUSED) inARow + 1 else 0
        return inARow == LOST_AFTER
    }

    private companion object {
        const val LOST_AFTER = 3
    }
}
