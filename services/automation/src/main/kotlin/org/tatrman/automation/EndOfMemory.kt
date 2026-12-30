// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.locks.LockSupport

/**
 * What becomes of the process once its memory has run out. The step that it met has failed and the service's own loops go
 * on, but a thread of a library can have died of the same error: a channel's, the HTTP client's, the connection pool's, the
 * coroutines' timer. Nobody hears of that, and later calls hang. So the process ends itself, in the way in which it does when
 * it is told to stop: [stop] lets the steps in flight end. A new one begins whole.
 *
 * Its two threads are there from the start and wait, for there may be no memory for a new one.
 */
internal class EndOfMemory(
    /** From the first word to the end of the process, whatever [stop] does: it can wait for a thread that is dead. */
    within: Duration,
    private val stop: () -> Unit,
    private val exit: (Int) -> Unit = Runtime.getRuntime()::exit,
    private val halt: (Int) -> Unit = Runtime.getRuntime()::halt,
) {
    @Volatile private var told = false
    private val nanos = within.toNanos()
    private val ending = Thread(::endWhenTold, "memory-end").apply { isDaemon = true }
    private val limit = Thread(::haltWhenLate, "memory-end-limit").apply { isDaemon = true }

    fun start() {
        ending.start()
        limit.start()
    }

    /** For an [error] that is told already or is no lack of this process's own memory, nothing happens. */
    fun hear(error: Throwable) {
        if (told) return
        val own =
            try {
                error.byLackOfOwnMemory()
            } catch (_: Throwable) {
                // There was no memory to look at it.
                true
            }
        if (!own) return
        told = true
        LockSupport.unpark(ending)
        LockSupport.unpark(limit)
    }

    /**
     * For the thread that started the service, when the server has stopped: its return would end the process with the code 0,
     * before the exit with the one that says why.
     */
    fun awaitExit() {
        while (told && ending.isAlive) breathe()
    }

    private fun awaitTold() {
        while (!told) LockSupport.park(this)
    }

    private fun endWhenTold() {
        awaitTold()
        try {
            log.error(
                "automation: the memory of this process ran out; the steps in flight end, and then the process does, " +
                    "with the exit code {}",
                EXIT_CODE,
            )
        } catch (_: Throwable) {
            // The end does not depend on its report.
        }
        try {
            stop()
        } catch (_: Throwable) {
            // It reports its own failures.
        }
        while (true) {
            try {
                return exit(EXIT_CODE)
            } catch (_: Throwable) {
                breathe()
            }
        }
    }

    private fun haltWhenLate() {
        awaitTold()
        val since = System.nanoTime()
        while (System.nanoTime() - since < nanos) breathe()
        halt(EXIT_CODE)
    }

    private fun breathe() {
        try {
            Thread.sleep(PAUSE_MILLIS)
        } catch (_: Throwable) {
            // None of the threads that come here may end before the process.
        }
    }

    companion object {
        /** The one with which the virtual machine's own `ExitOnOutOfMemoryError` ends. */
        const val EXIT_CODE = 3
        private const val PAUSE_MILLIS = 100L
        private val log = LoggerFactory.getLogger(EndOfMemory::class.java)

        /** Null until the service starts as a process of its own; then nobody is ended. */
        @Volatile internal var ofProcess: EndOfMemory? = null

        /** From now on the process ends by [end] when its memory has run out. */
        fun install(end: EndOfMemory) {
            // What it asks of an error is made ready while there is memory.
            IllegalStateException().byLackOfMemory()
            end.start()
            ofProcess = end
        }

        /**
         * Hears the threads that nobody here has a hand in: those of the libraries, which such an error ends. There may be no
         * memory at all at that moment, so it tells before anything else. Then the error, as every other one that ends a
         * thread, goes on to where it went before.
         */
        fun hearEndedThreads() {
            val before = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                tell(error)
                if (before != null) {
                    before.uncaughtException(thread, error)
                } else {
                    // As the virtual machine does without a handler.
                    System.err.print("Exception in thread \"${thread.name}\" ")
                    error.printStackTrace()
                }
            }
        }

        /**
         * For everybody who lets an [error] go no further, after recording what it has to: whether it is one of the memory is
         * asked here. It throws nothing.
         */
        fun tell(error: Throwable) {
            ofProcess?.hear(error)
        }
    }
}
