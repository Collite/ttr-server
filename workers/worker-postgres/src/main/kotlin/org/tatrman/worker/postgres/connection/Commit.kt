// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.connection

import java.sql.Connection
import java.sql.SQLException

/** No transaction is active. */
private const val NO_TRANSACTION = "25P01"

/**
 * Commits, and returns only when the transaction was committed. After a COMMIT refused with SQLSTATE 26000, or because a
 * cached plan has changed, the driver sends it again by itself. That one finds no transaction, and the database answers
 * with a warning and success.
 */
internal fun Connection.commitSeen() {
    clearWarnings()
    commit()
    if (generateSequence(warnings) { it.nextWarning }.any { it.sqlState == NO_TRANSACTION }) {
        throw SQLException("the database refused the commit", NO_TRANSACTION)
    }
}
