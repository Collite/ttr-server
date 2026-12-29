// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import java.sql.SQLException

/** The database's code of this failure, also when another exception wraps the database's error; null without one. */
internal fun Throwable.sqlState(): String? =
    // Causes can go round in a circle.
    generateSequence(this) { it.cause }
        .take(MAX_CAUSES)
        .filterIsInstance<SQLException>()
        .firstNotNullOfOrNull { it.sqlState?.ifEmpty { null } }

/** For the end of a log line: the class and the code of a database's error; empty for any other failure. */
internal fun Throwable.databaseError(): String = sqlState()?.let { ": ${javaClass.name} sqlstate=$it" }.orEmpty()

private const val MAX_CAUSES = 20
