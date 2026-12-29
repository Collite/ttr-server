// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.db

import java.sql.SQLException

/**
 * For the end of a log line: the class of this failure and the database's code, which it carries also when another
 * exception wraps the database's error. Empty for any other failure.
 */
internal fun Throwable.databaseError(): String {
    // Causes can go round in a circle.
    val causes = generateSequence(this) { it.cause }.take(MAX_CAUSES)
    val state = causes.filterIsInstance<SQLException>().firstNotNullOfOrNull { it.sqlState?.ifEmpty { null } }
    return state?.let { ": ${javaClass.name} sqlstate=$it" }.orEmpty()
}

private const val MAX_CAUSES = 20
