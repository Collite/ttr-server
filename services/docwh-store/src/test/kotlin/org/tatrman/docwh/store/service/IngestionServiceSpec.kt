// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.InMemoryAnnotationAdapter
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.fulltext.InMemoryFullTextAdapter
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.InMemoryGraphAdapter
import org.tatrman.docwh.store.adapters.notebook.InMemoryNotebookAdapter
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.InMemoryRelationalAdapter
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.engineTypeRecords
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.tx.SnapshotStore
import org.tatrman.docwh.store.tx.SnapshotTransactor

/**
 * The ingestion fan-out. A v2 unit tree (`POST /load/source` with
 * `units`) fans out to the relational + full-text + graph (`CONTAINS`) planes inside ONE transaction; a throw in any
 * plane rolls the WHOLE fan-out back, leaving nothing. (The vector plane is the non-atomic edge, embedded out-of-band —
 * not part of this transaction.) The store has no v1 path: the specs that need a
 * pre-0.11.11 corpus seed it with [TestCorpus.seedV1].
 */
class IngestionServiceSpec :
    StringSpec({
        val paragraphs = listOf("Alpha first paragraph.", "Beta second paragraph.", "Gamma third paragraph.")

        /** The tree docwh-pipeline's split sends: a DOCUMENT root (the title in its metadata) over a SECTION each. */
        fun tree(sections: List<String> = paragraphs) =
            listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "", mapOf("title" to MetadataSingle("Doc")))) +
                sections.mapIndexed { i, text -> NewUnit(-(i + 2L), -1, i, UnitKind.SECTION, text) }

        fun fixtureNotebook(notebooks: InMemoryNotebookAdapter) =
            notebooks.create(NewNotebook(id = "nb1", displayName = "Mart", ownerUserId = "u")).id

        "loadTree fans out a unit tree + CONTAINS edges into the mart, and writes no chunks (a processor's)" {
            val c = TestCorpus()
            val nb = fixtureNotebook(c.notebooks)

            val result = c.ingestion.loadTree(nb, NewSource(mimeType = "text/plain", title = "Doc"), tree())

            c.notebooks.memberSourceIds(nb) shouldBe setOf(result.source.id)
            c.fullText.search(FullTextQuery(text = "Beta"), setOf(result.source.id)).isNotEmpty() shouldBe true
            val units = c.relational.unitsOfSource(result.source.id)
            units.map { it.kind } shouldBe
                listOf(UnitKind.DOCUMENT, UnitKind.SECTION, UnitKind.SECTION, UnitKind.SECTION)
            units[0].contentText shouldBe ""
            units[0].metadata["title"] shouldBe MetadataSingle("Doc")
            units.drop(1).map { it.parentId }.toSet() shouldBe setOf(units[0].id)
            result.unitIds.getValue(-2L) shouldBe units[1].id // each local id's real id, in input order
            units.forEach { c.annotations.byUnit(it.id).shouldBeEmpty() }
            // Four planes: the structural CONTAINS edges link the source to every unit of its tree.
            val contains = c.graph.neighbors(GraphNodeRef("source", result.source.id), setOf(GraphEdgeKind.CONTAINS))
            contains.map { it.to.id }.toSet() shouldBe units.map { it.id }.toSet()
            contains.map { it.to.kind }.toSet() shouldBe setOf(GraphNodeRef.UNIT)
        }

        "unit text is NFC-normalized on load" {
            val c = TestCorpus()
            val nb = fixtureNotebook(c.notebooks)
            val r = c.ingestion.loadTree(nb, NewSource(title = "Doc"), tree(listOf("Café koná")))
            c.relational.getUnit(r.unitIds.getValue(-2L))!!.contentText shouldBe "Café koná"
        }

        "a load into a non-existent mart is rejected (scope mandatory)" {
            shouldThrow<NotebookNotFoundException> {
                TestCorpus().ingestion.loadTree("ghost", NewSource(title = "Doc"), tree())
            }
        }

        "a failure at the LAST fan-out step rolls all four planes back" {
            val relational = InMemoryRelationalAdapter()
            val annotations =
                InMemoryAnnotationAdapter(
                    relational,
                    relational.ids,
                ).also { it.upsertTypes(engineTypeRecords()) }
            val fullText = InMemoryFullTextAdapter()
            val graph = InMemoryGraphAdapter()
            val realNotebooks = InMemoryNotebookAdapter()
            // The notebook plane throws on the final membership write — by then
            // relational + fulltext + graph have all written; the rollback must
            // undo every one of them.
            val explodingNotebooks =
                object : org.tatrman.docwh.store.adapters.notebook.NotebookPort by realNotebooks, SnapshotStore {
                    override fun addMember(
                        notebookId: String,
                        nodeKind: org.tatrman.docwh.store.corpus.NodeKind,
                        nodeId: Long,
                    ): Unit = throw IllegalStateException("boom")

                    override fun snapshot(): () -> Unit = realNotebooks.snapshot()
                }
            val tx = SnapshotTransactor(relational, annotations, fullText, explodingNotebooks, graph)
            val service = IngestionService(relational, fullText, explodingNotebooks, graph, annotations, tx)
            val nb = realNotebooks.create(NewNotebook(id = "nb1", displayName = "Mart", ownerUserId = "u")).id

            shouldThrow<IllegalStateException> { service.loadTree(nb, NewSource(title = "Doc"), tree()) }

            // All four planes rolled back — the source, its units, its CONTAINS edges, and the (would-be) membership.
            relational.getSource(1L).shouldBeNull()
            relational.unitsOfSource(1L).shouldBeEmpty()
            annotations
                .list(
                    AnnotationFilter(allowedSourceIds = null, activeOnly = false),
                    null,
                    10,
                ).annotations
                .shouldBeEmpty()
            fullText.search(FullTextQuery(text = "Beta"), null).shouldBeEmpty()
            graph.neighbors(GraphNodeRef("source", 1L), emptySet()).shouldBeEmpty()
            realNotebooks.memberSourceIds(nb).shouldBeEmpty()
        }

        "TestCorpus.seedV1 writes the pre-0.11.11 v1 shape: a legacy-load Chunk per section under an ACTIVE run" {
            val c = TestCorpus()
            val nb = fixtureNotebook(c.notebooks)
            val seeded = c.seedV1(nb, paragraphs, title = "Doc")
            seeded.parts.size shouldBe 3
            val section = c.relational.getUnit(seeded.parts.first().id)!!
            c.annotations.byUnit(section.id).single().let {
                it.type shouldBe "Chunk"
                it.producer shouldBe "legacy-load"
                it.runId shouldBe "legacy-src-${seeded.source.id}"
                it.spans.single().end shouldBe section.codePointLength
            }
        }
    })
