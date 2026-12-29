// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap

/** The code of a call whose answer this process had no memory for: the other side has done nothing wrong. */
internal const val OUT_OF_MEMORY = "out-of-memory"
internal const val NO_MEMORY_FOR_ANSWER = "this service had no memory left for the answer"

/**
 * How DuckDB's driver words an error of the JVM that it met: as text only, without the error as its cause. The other form
 * is of DuckDB's own memory, outside the heap: the process itself is whole then. Each begins with its class, because the
 * words alone can come from the data, as in the error of a text that is no number.
 */
private val DRIVERS_WORDS =
    Regex(
        "Invalid Error: .*(Java heap space|GC overhead limit exceeded|of direct buffer memory|OutOfMemoryError).*" +
            "|Out of Memory Error: .*",
    )

/**
 * Whether this process ran out of memory. The error itself seldom arrives: a database's driver and gRPC make an exception
 * of their own of it, which keeps it as a cause, and DuckDB's driver keeps no more than its text.
 */
internal fun Throwable.byLackOfMemory(): Boolean {
    // Causes can form a ring: none is looked at twice.
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause ?: it.behindItsStatus() }.takeWhile(seen::add).any {
        it is OutOfMemoryError ||
            (
                it is SQLException &&
                    it.message
                        ?.lineSequence()
                        ?.firstOrNull()
                        ?.matches(DRIVERS_WORDS) == true
            )
    }
}

private fun Throwable.behindItsStatus(): Throwable? =
    when (this) {
        is StatusException -> status.cause
        is StatusRuntimeException -> status.cause
        else -> null
    }
