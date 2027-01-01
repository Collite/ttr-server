// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.connection

import org.postgresql.core.BaseConnection
import org.postgresql.core.Parser
import org.postgresql.jdbc.PreferQueryMode
import java.sql.Connection

/** A question that the worker does not send to the database. [message] never quotes the question's text. */
class QuestionRefused(
    val code: String,
    override val message: String,
) : RuntimeException(message)

/**
 * Makes this connection ready for the one question [sql]: a read-only transaction, whatever the pool may do, with
 * [sql] as its only statement. Nothing is sent here, the driver opens the transaction with the first statement.
 *
 * pgjdbc cuts a text into its statements and sends them one after the other, so every one of them would run, and one
 * could end the transaction before the next. So they are counted first, by the driver's own parser. What the parser
 * takes for one statement and PostgreSQL does not, PostgreSQL refuses, because the extended protocol takes one
 * statement at a time. A connection's own `jdbc-url` can switch both off, and then it answers no question.
 */
internal fun Connection.beginQuestion(sql: String) {
    isReadOnly = true
    autoCommit = false
    val driver = unwrap(BaseConnection::class.java)
    val switchedOff =
        when {
            !driver.hintReadOnly() -> "readOnlyMode=ignore"
            driver.preferQueryMode == PreferQueryMode.SIMPLE -> "preferQueryMode=simple"
            else -> null
        }
    if (switchedOff != null) {
        throw QuestionRefused(
            "connection_not_for_questions",
            "The jdbc-url of this connection sets $switchedOff, and with it a question could write. Nothing was run.",
        )
    }
    val statements = statementsIn(sql, driver.standardConformingStrings)
    if (statements > 1) {
        throw QuestionRefused(
            "more_than_one_statement",
            "A question is one statement, and this one has $statements. Nothing was run.",
        )
    }
}

/**
 * How many statements pgjdbc would send for [sql], counted as `prepareStatement` does it. Without
 * [standardConformingStrings] a backslash in a literal escapes the next character, so the literal can end elsewhere.
 */
internal fun statementsIn(
    sql: String,
    standardConformingStrings: Boolean,
): Int =
    Parser
        .parseJdbcSql(
            Parser.replaceProcessing(sql, true, standardConformingStrings),
            standardConformingStrings,
            true, // withParameters
            true, // splitStatements
            false, // isBatchedReWriteConfigured
            false, // quoteReturningIdentifiers
        ).size
