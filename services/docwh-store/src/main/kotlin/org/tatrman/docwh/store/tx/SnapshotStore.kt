// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.tx

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * An in-memory store that can capture its state and hand back a restore thunk —
 * the seam the test [FakeTransactor] uses to prove the one-tx rollback invariant
 * without a live database.
 */
interface SnapshotStore {
    /** Capture current state; the returned thunk restores it when invoked. */
    fun snapshot(): () -> Unit
}

/**
 * Snapshot transactor: snapshots every store before the block and restores them
 * all if it throws — the in-memory equivalent of an Exposed `transaction { }`
 * rollback. Used both as the mocked-unit rollback proof AND
 * as the boundary for the running in-memory profile. Sequence counters are
 * intentionally NOT rolled back, mirroring real PG sequence semantics ("rollback
 * leaves no data", ids are simply not reused).
 */
class SnapshotTransactor(
    private vararg val stores: SnapshotStore,
) : Transactor {
    private val lock = ReentrantLock()

    // The same boundary protects reads and writes, so a rollback cannot restore over another request's commit.
    override fun <T> inTransaction(block: () -> T): T =
        lock.withLock {
            val restores = stores.map { it.snapshot() }
            try {
                block()
            } catch (e: Throwable) {
                restores.forEach { it() }
                throw e
            }
        }

    /** A read writes nothing, so there is nothing to restore — no snapshot of every store per request. */
    override fun <T> read(block: () -> T): T = lock.withLock(block)
}
