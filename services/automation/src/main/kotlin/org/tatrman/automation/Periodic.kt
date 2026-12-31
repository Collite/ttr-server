// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runInterruptible

/*
 * For a loop that must go on whatever happens to it, also while no memory is left. Both are inline, because a suspending
 * call needs memory before its own first line, and neither uses runCatching, which needs some for its result.
 */

/** Waits [ms] by [wait]. When there is no memory even for that the thread sleeps, so that the loop does not spin. */
internal suspend inline fun pause(
    ms: Long,
    wait: suspend (Long) -> Unit,
) {
    try {
        wait(ms)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        EndOfMemory.tell(e)
        Thread.sleep(minOf(ms, 1_000))
    }
}

/**
 * How such a loop waits: its own thread sleeps, and is woken when the loop is cancelled. A `delay` is ended by a thread of
 * the library's own; without memory that thread dies, and the loop is never woken. For `Dispatchers.IO` only.
 */
internal suspend fun rest(ms: Long) = runInterruptible { Thread.sleep(ms) }

/** One [pass] of the loop, which reports its own failures: what still comes out of it had no memory for that. */
internal inline fun onePass(pass: () -> Unit) {
    try {
        pass()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        EndOfMemory.tell(e)
        // The next pass comes.
    }
}
