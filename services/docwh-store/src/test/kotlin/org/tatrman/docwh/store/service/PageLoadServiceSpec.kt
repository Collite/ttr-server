// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.kotest.core.spec.style.StringSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.graph.EndpointSchema
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.concept.InMemoryConceptAdapter
import org.tatrman.docwh.store.adapters.graph.InMemoryGraphAdapter
import org.tatrman.docwh.store.adapters.notebook.InMemoryNotebookAdapter
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.InMemoryRelationalAdapter
import org.tatrman.docwh.store.tx.SnapshotTransactor
import org.tatrman.docwh.store.tx.Transactor

/**
 * The LoadApi page write: compiled pages land in the corpus
 * with `DERIVED_FROM` provenance (page → source parts), page↔page content edges,
 * and mart membership, so graph-primary retrieval can lead with them.
 */
class PageLoadServiceSpec :
    StringSpec({
        "loadPages writes pages, DERIVED_FROM provenance, content edges + mart membership" {
            val relational = InMemoryRelationalAdapter()
            val graph = InMemoryGraphAdapter()
            val notebooks = InMemoryNotebookAdapter()
            notebooks.create(NewNotebook("nb", "Mart", "u"))
            val service =
                PageLoadService(
                    relational,
                    graph,
                    notebooks,
                    SnapshotTransactor(relational, graph, notebooks),
                    InMemoryConceptAdapter(),
                )

            // Two pages (a SUMMARY localId 0, an ENTITY localId 1) derived from parts 5,6.
            val pageIds =
                service.loadPages(
                    notebookId = "nb",
                    pages =
                        listOf(
                            PageLoad(0, "SUMMARY", "Overview", "...", listOf(5, 6)),
                            PageLoad(
                                1,
                                "ENTITY",
                                "Kaufland",
                                "# Kaufland",
                                listOf(5),
                                ConceptRefInput("customer", "wiki:kaufland", "Kaufland"),
                            ),
                        ),
                    links = listOf(LinkLoad(0, 1, "MENTIONS")),
                )

            pageIds.size shouldBe 2
            val (summaryId, entityId) = pageIds
            // Pages persisted; the concept_ref seam is stored on the ENTITY page.
            relational.getPage(entityId)!!.title shouldBe "Kaufland"
            relational.getPage(entityId)!!.conceptRef!!.contains("wiki:kaufland") shouldBe true

            // DERIVED_FROM: the SUMMARY page → parts 5,6.
            graph.neighbors(GraphNodeRef("page", summaryId), setOf(GraphEdgeKind.DERIVED_FROM)).map {
                it.to.id
            } shouldContainExactlyInAnyOrder
                listOf(5L, 6L)
            // Content edge SUMMARY → ENTITY: MENTIONS.
            graph.neighbors(GraphNodeRef("page", summaryId), setOf(GraphEdgeKind.MENTIONS)).map {
                it.to.id
            } shouldContainExactlyInAnyOrder
                listOf(entityId)
            // Both pages are members of the mart.
            notebooks.memberCount("nb") shouldBe 2
        }

        "a link with toPageId reaches a page already in the corpus (a cross-document CONTRADICTS)" {
            val relational = InMemoryRelationalAdapter()
            val graph = InMemoryGraphAdapter()
            val notebooks = InMemoryNotebookAdapter()
            notebooks.create(NewNotebook("nb", "Mart", "u"))
            val service =
                PageLoadService(
                    relational,
                    graph,
                    notebooks,
                    SnapshotTransactor(relational, graph, notebooks),
                    InMemoryConceptAdapter(),
                )
            val (older) =
                service.loadPages(
                    "nb",
                    listOf(PageLoad(0, "ENTITY", "Kůň", "Hnědý.", listOf(5))),
                    emptyList(),
                )
            val (newer) =
                service.loadPages(
                    "nb",
                    listOf(PageLoad(0, "ENTITY", "Kůň", "Bílý.", listOf(9))),
                    listOf(
                        LinkLoad(0, 0, "CONTRADICTS", toPageId = older),
                        LinkLoad(0, 0, "CONTRADICTS", toPageId = 999_999),
                    ),
                )
            graph.neighbors(GraphNodeRef("page", newer), setOf(GraphEdgeKind.CONTRADICTS)).map { it.to.id } shouldBe
                listOf(older) // the page that does not exist gets no edge
        }

        "a page link outside the page-link kinds (IS_A, concept-only) or unknown is stored as RELATED" {
            val relational = InMemoryRelationalAdapter()
            val graph = InMemoryGraphAdapter()
            val notebooks = InMemoryNotebookAdapter()
            notebooks.create(NewNotebook("nb", "Mart", "u"))
            val service =
                PageLoadService(
                    relational,
                    graph,
                    notebooks,
                    SnapshotTransactor(relational, graph, notebooks),
                    InMemoryConceptAdapter(),
                )
            val (a, b, c) =
                service.loadPages(
                    notebookId = "nb",
                    pages = (0..2).map { PageLoad(it, "SUMMARY", "p$it", "...", emptyList()) },
                    links = listOf(LinkLoad(0, 1, "IS_A"), LinkLoad(0, 2, "NOT_A_KIND"), LinkLoad(1, 2, "SAME_AS")),
                )
            graph
                .neighbors(
                    GraphNodeRef("page", a),
                    emptySet(),
                ).map { it.kind to it.to.id } shouldContainExactlyInAnyOrder
                listOf(GraphEdgeKind.RELATED to b, GraphEdgeKind.RELATED to c)
            graph.neighbors(GraphNodeRef("page", b), emptySet()).map { it.kind } shouldBe listOf(GraphEdgeKind.SAME_AS)
        }

        "a page whose conceptRef names a mirrored concept is ABOUT it; an unmirrored qname gets no edge" {
            val c = TestCorpus()
            c.notebook("nb")
            c.mirror("cn.Review")

            fun ref(qname: String) = ConceptRefInput("concept", qname, qname, metadataQname = qname)
            val (about, ghost, plain) =
                c.pageLoad.loadPages(
                    notebookId = "nb",
                    pages =
                        listOf(
                            PageLoad(0, "CONCEPT", "Reviews", "...", emptyList(), ref("cn.Review")),
                            PageLoad(1, "CONCEPT", "Ghosts", "...", emptyList(), ref("cn.Ghost")),
                            PageLoad(2, "SUMMARY", "Plain", "...", emptyList()),
                        ),
                    links = emptyList(),
                )
            c.graph.incoming(GraphNodeRef.concept("cn.Review"), setOf(GraphEdgeKind.ABOUT)).map { it.from } shouldBe
                listOf(GraphNodeRef("page", about))
            c.graph.neighbors(GraphNodeRef("page", ghost), emptySet()).shouldBeEmpty()
            c.graph.neighbors(GraphNodeRef("page", plain), emptySet()).shouldBeEmpty()
            c.graph.allNodes().filter { it.kind == GraphNodeRef.CONCEPT } shouldBe
                listOf(GraphNodeRef.concept("cn.Review"))
        }

        "PAGE_LINK_KINDS is exactly what AGE allows Page→Page" {
            GraphEdgeKind.entries
                .filter {
                    ("Page" to "Page") in
                        EndpointSchema.ENDPOINTS.getValue(
                            it,
                        )
                }.toSet() shouldBe
                GraphEdgeKind.PAGE_LINK_KINDS
        }

        "a repeat of one load key's /load/pages answers the same page ids — one copy, one edge set" {
            val relational = InMemoryRelationalAdapter()
            val graph = InMemoryGraphAdapter()
            val notebooks = InMemoryNotebookAdapter()
            notebooks.create(NewNotebook("nb", "Mart", "u"))
            val service =
                PageLoadService(
                    relational,
                    graph,
                    notebooks,
                    SnapshotTransactor(relational, graph, notebooks),
                    InMemoryConceptAdapter(),
                )
            val pages =
                listOf(
                    PageLoad(0, "SUMMARY", "Overview", "...", listOf(5, 6)),
                    PageLoad(1, "ENTITY", "Kaufland", "# K", listOf(5), ConceptRefInput("customer", "wiki:k", "K")),
                )
            val links = listOf(LinkLoad(0, 1, "MENTIONS"))
            val first = service.loadPages("nb", pages, links, loadKey = "p-1.compile.doc")
            // the store committed, the pipeline never recorded it: the redelivered compile drafts the same pages again
            service.loadPages("nb", pages, links, loadKey = "p-1.compile.doc") shouldBe first
            notebooks.memberCount("nb") shouldBe 2
            graph.neighbors(GraphNodeRef("page", first[0]), setOf(GraphEdgeKind.MENTIONS)).map { it.to.id } shouldBe
                listOf(first[1])
            // a repeat that drafts one more page (the LLM's second call) writes nothing: R3; another step writes its own
            val more =
                pages + PageLoad(2, "ENTITY", "Lidl", "# L", listOf(6), ConceptRefInput("customer", "wiki:l", "L"))
            service.loadPages("nb", more, links, loadKey = "p-1.compile.doc") shouldBe first
            notebooks.memberCount("nb") shouldBe 2
            service
                .loadPages("nb", pages, links, loadKey = "p-2.compile.doc")
                .toSet()
                .intersect(first.toSet())
                .shouldBeEmpty()
            // no run id: a one-off load, never deduplicated
            service
                .loadPages("nb", pages, links)
                .toSet()
                .intersect(first.toSet())
                .shouldBeEmpty()
        }

        "a redelivered compile whose LLM retitles its SUMMARY is answered the first load's page" {
            val relational = InMemoryRelationalAdapter()
            val graph = InMemoryGraphAdapter()
            val notebooks = InMemoryNotebookAdapter()
            notebooks.create(NewNotebook("nb", "Mart", "u"))
            val service =
                PageLoadService(
                    relational,
                    graph,
                    notebooks,
                    SnapshotTransactor(relational, graph, notebooks),
                    InMemoryConceptAdapter(),
                )
            val first =
                service.loadPages(
                    "nb",
                    listOf(PageLoad(0, "SUMMARY", "Overview", "...", listOf(5))),
                    emptyList(),
                    "p-1.compile.doc",
                )
            // the store committed, the pipeline never recorded it; the redelivery compiles again, and the LLM words the
            // summary's title and an ungrounded entity's wiki-local id differently
            val again =
                service.loadPages(
                    "nb",
                    listOf(
                        PageLoad(0, "SUMMARY", "Summary", "...", listOf(5)),
                        PageLoad(
                            1,
                            "ENTITY",
                            "Kaufland",
                            "# K",
                            listOf(5),
                            ConceptRefInput("customer", "wiki:k2", "K"),
                        ),
                    ),
                    emptyList(),
                    "p-1.compile.doc",
                )
            again shouldBe first
            notebooks.memberCount("nb") shouldBe 1
            relational.getPage(first.single())!!.title shouldBe "Overview"
        }

        "a load with no pages is answered its key's first load — and writes nothing for a new key" {
            val relational = InMemoryRelationalAdapter()
            val graph = InMemoryGraphAdapter()
            val notebooks = InMemoryNotebookAdapter()
            notebooks.create(NewNotebook("nb", "Mart", "u"))
            val service =
                PageLoadService(
                    relational,
                    graph,
                    notebooks,
                    SnapshotTransactor(relational, graph, notebooks),
                    InMemoryConceptAdapter(),
                )
            val first =
                service.loadPages(
                    "nb",
                    listOf(PageLoad(0, "SUMMARY", "Overview", "...", listOf(5))),
                    emptyList(),
                    "p-1.compile.doc",
                )
            // the step's next attempt: every draft merged into the pages the first attempt wrote, so it sends none
            service.loadPages("nb", emptyList(), emptyList(), "p-1.compile.doc") shouldBe first
            service.loadPages("nb", emptyList(), emptyList(), "p-2.compile.doc").shouldBeEmpty()
            relational.pagesOfLoad("p-2.compile.doc").shouldBeEmpty()
            service.loadPages("nb", emptyList(), emptyList()).shouldBeEmpty()
            notebooks.memberCount("nb") shouldBe 1
        }

        "memory profile — a keyed load rolled back keeps no page_loads rows; its retry writes the page" {
            val relational = InMemoryRelationalAdapter()
            val graph = InMemoryGraphAdapter()
            val notebooks = InMemoryNotebookAdapter()
            notebooks.create(NewNotebook("nb", "Mart", "u"))
            var fail = true
            // the graph write after the pages and the page_loads rows fails once (an injected graph error)
            val flaky =
                object : GraphPort by graph {
                    override fun relate(
                        from: GraphNodeRef,
                        to: GraphNodeRef,
                        kind: GraphEdgeKind,
                        weight: Double,
                        properties: Map<String, Any>,
                    ) {
                        check(!fail) { "injected: the graph refuses" }
                        graph.relate(from, to, kind, weight, properties)
                    }
                }
            val service =
                PageLoadService(
                    relational,
                    flaky,
                    notebooks,
                    SnapshotTransactor(relational, graph, notebooks),
                    InMemoryConceptAdapter(),
                )
            val drafts = listOf(PageLoad(0, "SUMMARY", "Overview", "...", listOf(5)))
            shouldThrow<IllegalStateException> { service.loadPages("nb", drafts, emptyList(), "p-1.compile.doc") }
            relational.pagesOfLoad("p-1.compile.doc") shouldBe emptyList()
            fail = false
            val again = service.loadPages("nb", drafts, emptyList(), "p-1.compile.doc")
            again.map { relational.getPage(it)?.title } shouldBe listOf("Overview")
            notebooks.memberCount("nb") shouldBe 1
        }

        "a keyed load with no pages reads the key's pages and opens no write transaction" {
            val c = TestCorpus()
            c.notebook("nb")
            val written =
                c.pageLoad.loadPages(
                    "nb",
                    listOf(PageLoad(0, "SUMMARY", "Overview", "...", emptyList())),
                    emptyList(),
                    "p-1.compile.doc",
                )
            var writes = 0
            var reads = 0
            val counting =
                object : Transactor {
                    override fun <T> inTransaction(block: () -> T): T {
                        writes++
                        return c.tx.inTransaction(block)
                    }

                    override fun <T> read(block: () -> T): T {
                        reads++
                        return c.tx.read(block)
                    }
                }
            val service = PageLoadService(c.relational, c.graph, c.notebooks, counting, c.concepts)
            service.loadPages("nb", emptyList(), emptyList(), "p-1.compile.doc") shouldBe written
            service.loadPages("nb", emptyList(), emptyList(), "p-2.compile.doc") shouldBe emptyList()
            writes shouldBe 0
            reads shouldBe 2
        }
    })
