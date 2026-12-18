// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.tx

/**
 * The transaction boundary for the one-tx ingestion fan-out
 * ("ingestion fan-out is one transaction; the only non-atomic edge is the
 * embedding call"). The service runs the relational + full-text (+ vector +
 * graph) writes inside a single [inTransaction]; a throw rolls the whole fan-out
 * back, leaving nothing in any plane.
 *
 *  - [org.tatrman.docwh.store.adapters.ExposedTransactor] wraps Exposed
 *    `transaction { }` (live PG; integration-verified).
 *  - `FakeTransactor` (test) snapshots the in-memory adapters and restores them
 *    on a throw — the mocked-unit proof of the rollback invariant.
 */
interface Transactor {
    fun <T> inTransaction(block: () -> T): T

    /**
     * A read: Exposed needs a transaction for every statement (a read outside one throws "No transaction in context" —
     * the postgres profile's reads previously ran outside one), while the in-memory stores need no rollback
     * bookkeeping for it. Defaults to [inTransaction].
     */
    fun <T> read(block: () -> T): T = inTransaction(block)
}
