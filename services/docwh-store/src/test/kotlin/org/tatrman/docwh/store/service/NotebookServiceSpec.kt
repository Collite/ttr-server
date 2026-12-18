// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.tx.SnapshotTransactor
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.adapters.notebook.InMemoryNotebookAdapter
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.notebook.NotebookExistsException
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.retrieval.RetrievalRefusedException

/**
 * Marts (notebooks): create / list / get, owner from a fixture
 * principal, `visibility_roles` stored (the store does not enforce them).
 */
class NotebookServiceSpec :
    StringSpec({
        "create stores owner + visibility_roles and is retrievable" {
            val service = NotebookService(InMemoryNotebookAdapter(), SnapshotTransactor())
            val nb =
                service.create(
                    displayName = "Finance",
                    ownerUserId = "user-a",
                    visibilityRoles = listOf("platform-area-finance"),
                )

            nb.ownerUserId shouldBe "user-a"
            nb.visibilityRoles shouldBe listOf("platform-area-finance")
            service.get(nb.id)!!.displayName shouldBe "Finance"
        }

        "list returns every mart at v1 (the store applies no visibility predicate)" {
            val service = NotebookService(InMemoryNotebookAdapter(), SnapshotTransactor())
            val a = service.create("A", "user-a")
            val b = service.create("B", "someone-else")
            service.list("user-a").map { it.id } shouldContainExactlyInAnyOrder listOf(a.id, b.id)
        }

        "get of an unknown mart is null" {
            NotebookService(InMemoryNotebookAdapter(), SnapshotTransactor()).get("nope").shouldBeNull()
        }

        "the memory adapter never replaces a mart; a create that raced past the read is 409 too" {
            val adapter = InMemoryNotebookAdapter()
            adapter.create(NewNotebook("M", "First", "a", listOf("r-a")))
            shouldThrow<NotebookExistsException> { adapter.create(NewNotebook("M", "Second", "b", listOf("r-b"))) }
                .id shouldBe "M"
            adapter.get("M")!!.let {
                it.displayName shouldBe "First"
                it.ownerUserId shouldBe "a"
                it.visibilityRoles shouldBe listOf("r-a")
            }
            // the other create committed after this one's read: the read misses it, the adapter does not
            val raced =
                object : NotebookPort by adapter {
                    override fun get(id: String) = null
                }
            shouldThrow<RetrievalRefusedException> {
                NotebookService(raced, SnapshotTransactor()).create("Second", "b", listOf("r-b"), id = "M")
            }.let {
                it.status shouldBe 409
                it.slug shouldBe "notebook/exists"
            }
            adapter.get("M")!!.displayName shouldBe "First"
        }
    })
