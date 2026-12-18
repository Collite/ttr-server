// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.docwh.store.tx.Transactor

/**
 * Live transactor — wraps Exposed `transaction { }` against the `docwh-store`
 * database. The single boundary the ingestion fan-out runs inside; a throw rolls
 * every plane's write back. Integration-verified (the
 * mocked-unit proof uses `FakeTransactor`).
 */
class ExposedTransactor(
    private val database: Database,
) : Transactor {
    override fun <T> inTransaction(block: () -> T): T = transaction(database) { block() }
}
