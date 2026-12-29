// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import java.util.Collections
import java.util.IdentityHashMap

/**
 * Whether the memory ran out. The database's driver and the HTTP client, for two, give an exception of their own when it
 * happens to them.
 */
internal fun Throwable.byLackOfMemory(): Boolean {
    // Causes can form a ring: none is looked at twice.
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause }.takeWhile(seen::add).any { it is OutOfMemoryError }
}
