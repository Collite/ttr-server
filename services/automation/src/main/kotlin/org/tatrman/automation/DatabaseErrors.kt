// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import java.sql.SQLException

/**
 * The database's code of this failure, also when another exception wraps the database's error, or when the database failed
 * while this one was dealt with, as at a rollback; null without one.
 */
internal fun Throwable.sqlState(): String? = failures().firstNotNullOfOrNull { it.ownSqlState() }

/** For the end of a log line: the class and the code of a database's error; empty for any other failure. */
internal fun Throwable.databaseError(): String =
    failures()
        .firstNotNullOfOrNull { failure -> failure.ownSqlState()?.let { ": ${failure.javaClass.name} sqlstate=$it" } }
        .orEmpty()

/** This failure, and then those that came while it or a cause of it was dealt with. */
private fun Throwable.failures(): Sequence<Throwable> =
    sequenceOf(this) + causes().flatMap { it.suppressedExceptions.asSequence() }

private fun Throwable.ownSqlState(): String? =
    causes().filterIsInstance<SQLException>().firstNotNullOfOrNull { it.sqlState?.ifEmpty { null } }

/** Causes can go round in a circle. */
private fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(MAX_CAUSES)

private const val MAX_CAUSES = 20
