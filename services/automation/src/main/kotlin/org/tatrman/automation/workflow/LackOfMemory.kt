// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import java.util.Collections
import java.util.IdentityHashMap

/** The database's driver, for one, gives an exception of its own when the memory runs out while it reads rows. */
internal fun Throwable.byLackOfMemory(): Boolean {
    // Causes can form a ring: none is looked at twice.
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause }.takeWhile(seen::add).any { it is OutOfMemoryError }
}
