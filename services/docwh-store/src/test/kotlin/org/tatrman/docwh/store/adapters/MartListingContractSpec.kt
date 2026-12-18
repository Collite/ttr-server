// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import org.tatrman.docwh.store.adapters.notebook.InMemoryNotebookAdapter
import org.tatrman.docwh.store.adapters.relational.InMemoryRelationalAdapter
import org.tatrman.docwh.store.tx.SnapshotTransactor

/** The mart listings' contract ([martListingContract]) on the in-memory adapters (the unit gate). */
class MartListingContractSpec :
    FunSpec({
        martListingContract("memory") {
            val notebooks = InMemoryNotebookAdapter()
            val relational = InMemoryRelationalAdapter(notebooks = notebooks)
            ListingArm(relational, notebooks, SnapshotTransactor(relational, notebooks))
        }

        test("memory: a relational plane wired without its notebooks plane cannot list") {
            shouldThrow<IllegalStateException> { InMemoryRelationalAdapter().pagesOfMart("m", null, null, 1) }
            shouldThrow<IllegalStateException> { InMemoryRelationalAdapter().sourcesOfMart("m", null, 1) }
        }
    })
