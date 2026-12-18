// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.insertSections

/**
 * The mart's unit ids are read only for a walk that runs: `GET /pages/{id}` checks the mart's pages
 * alone, and `/traverse` checks its start against the mart's sources and pages, then its width, then reads them.
 */
class BrowseServiceSpec :
    FunSpec({
        /** The memory relational plane, counting the mart-wide unit reads. */
        class Counting(
            val inner: RelationalPort,
        ) : RelationalPort by inner {
            var unitIdReads = 0

            override fun unitIdsOfSources(sourceIds: Collection<Long>): Set<Long> {
                unitIdReads++
                return inner.unitIdsOfSources(sourceIds)
            }
        }

        test("page(): mart membership by its pages, no unit-id read; outside the mart is still a 404") {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("B")
            val s = c.relational.insertSource(NewSource(title = "Recenze"))
            c.notebooks.addMember("A", NodeKind.SOURCE, s.id)
            c.relational.insertSections(s.id, "Sluchátka jsou skvělá.")
            val (inA, inB) =
                c.relational.insertPages(
                    listOf(NewPage("SUMMARY", "A", "a"), NewPage("SUMMARY", "B", "b")),
                )
            c.notebooks.addMember("A", NodeKind.PAGE, inA.id)
            c.notebooks.addMember("B", NodeKind.PAGE, inB.id)
            val counting = Counting(c.relational)
            val browse = BrowseService(counting, c.notebooks, c.graph, c.concepts, c.tx)

            browse.page(inA.id, ReadScope.Mart("A")).page.title shouldBe "A"
            shouldThrow<NotVisibleException> { browse.page(inB.id, ReadScope.Mart("A")) }.slug shouldBe "page/not-found"
            shouldThrow<NotebookNotFoundException> { browse.page(inA.id, ReadScope.Mart("Z")) }
            browse.page(inB.id, ReadScope.Service).page.title shouldBe "B"
            counting.unitIdReads shouldBe 0
        }

        test(
            "a too-wide walk is refused before the mart's unit ids are read; one that runs reads them once",
        ) {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("B")
            val s = c.relational.insertSource(NewSource(title = "Recenze"))
            c.notebooks.addMember("A", NodeKind.SOURCE, s.id)
            c.relational.insertSections(s.id, "Sluchátka jsou skvělá.")
            val (inA, inB) =
                c.relational.insertPages(
                    listOf(NewPage("SUMMARY", "A", "a"), NewPage("SUMMARY", "B", "b")),
                )
            c.notebooks.addMember("A", NodeKind.PAGE, inA.id)
            c.notebooks.addMember("B", NodeKind.PAGE, inB.id)
            val counting = Counting(c.relational)
            val browse = BrowseService(counting, c.notebooks, c.graph, c.concepts, c.tx)

            // from a page over every kind, 3 hops are 4 088 paths
            shouldThrow<LoadRefusedException> {
                browse.traverse(TraverseInput(inA.id, null, emptySet(), 3), ReadScope.Mart("A"))
            }.slug shouldBe "traverse/too-wide"
            counting.unitIdReads shouldBe 0
            // visibility comes before the bound: another mart's page is a 404, never a too-wide that names its kind
            shouldThrow<NotVisibleException> {
                browse.traverse(TraverseInput(inB.id, null, emptySet(), 3), ReadScope.Mart("A"))
            }.slug shouldBe "node/not-found"
            counting.unitIdReads shouldBe 0
            browse.traverse(TraverseInput(inA.id, null, emptySet(), 2), ReadScope.Mart("A"))
            counting.unitIdReads shouldBe 1
            // the service identity walks unfiltered: nothing to read
            browse.traverse(TraverseInput(inA.id, null, emptySet(), 2), ReadScope.Service)
            counting.unitIdReads shouldBe 1
        }
    })
