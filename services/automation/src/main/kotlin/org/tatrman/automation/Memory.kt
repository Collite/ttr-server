// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.sql.SQLException

/**
 * How DuckDB's driver words an error of the JVM that it met: as text only, without the error as its cause. It begins with
 * its class, because the words alone can come from the data, as in the error of a text that is no number.
 */
private val DRIVERS_WORDS =
    Regex("Invalid Error: .*(Java heap space|GC overhead limit exceeded|of direct buffer memory|OutOfMemoryError).*")

/** DuckDB's own memory, outside the heap. The process itself is whole when that is used up. */
private val DATABASES_WORDS = Regex("Out of Memory Error: .*")

/**
 * Whether this process ran out of memory. The error itself seldom arrives: a database's driver and gRPC make an exception
 * of their own of it, which keeps it as a cause, and DuckDB's driver keeps no more than its text.
 */
internal fun Throwable.byLackOfMemory(): Boolean = byLackOfOwnMemory() || causes { it.worded(DATABASES_WORDS) }

/**
 * Whether it was the memory of the virtual machine itself. Only then may any thread have died of it, also one of a library
 * that tells nobody. What another service says of its own memory arrives as a text, and is none.
 */
internal fun Throwable.byLackOfOwnMemory(): Boolean = causes { it is OutOfMemoryError || it.worded(DRIVERS_WORDS) }

/** [byLackOfMemory], for whoever lets [this] go no further: the service is told, and ends when it was its own memory. */
internal fun Throwable.toldAsLackOfMemory(): Boolean {
    EndOfMemory.tell(this)
    return byLackOfMemory()
}

/** Causes can form a ring, and to remember which were seen needs memory. */
private inline fun Throwable.causes(what: (Throwable) -> Boolean): Boolean {
    var at: Throwable? = this
    repeat(LONGEST_CHAIN) {
        val now = at ?: return false
        if (what(now)) return true
        at = now.cause ?: now.behindItsStatus()
    }
    return false
}

private const val LONGEST_CHAIN = 1_000

private fun Throwable.worded(words: Regex): Boolean =
    this is SQLException &&
        message
            ?.lineSequence()
            ?.firstOrNull()
            ?.matches(words) == true

private fun Throwable.behindItsStatus(): Throwable? =
    when (this) {
        is StatusException -> status.cause
        is StatusRuntimeException -> status.cause
        else -> null
    }
