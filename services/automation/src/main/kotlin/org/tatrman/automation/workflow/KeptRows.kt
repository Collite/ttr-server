// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import java.util.concurrent.Semaphore

/**
 * The room for the questions that load the rows a run has kept: "why not", and a run as a golden case. Loaded they are in
 * memory several times, so there is one question at a time; one over many rows also takes the place of a large
 * evaluation, for that is the same memory. Nobody waits here, as it is a request's thread: whoever finds it taken is told to ask
 * again.
 */
class KeptRows(
    /** The place of a large evaluation for what a request asks, in words for the log; null when it is not free. */
    private val large: (String) -> AutoCloseable?,
) {
    private val place = Semaphore(1)

    fun <T> alone(work: (Room) -> T): T {
        if (!place.tryAcquire()) busy("another such question is being answered; ask again")
        return try {
            Room().use(work)
        } finally {
            place.release()
        }
    }

    inner class Room internal constructor() : AutoCloseable {
        private var turn: AutoCloseable? = null

        /** Asked before rows of [bytes] together are loaded, once; [what] is the question. */
        fun over(
            bytes: Long,
            what: String,
        ) {
            check(turn == null) { "it was asked already" }
            if (bytes > SMALL) turn = large(what) ?: busy("a large decision is being made; ask again")
        }

        override fun close() {
            turn?.close()
        }
    }

    private fun busy(message: String): Nothing = throw RequestRefused(RequestErrorCode.WHY_BUSY, message)

    companion object {
        /** So many bytes of kept rows, as they are stored, need no place of a large evaluation. */
        const val SMALL = 1L shl 20
    }
}
