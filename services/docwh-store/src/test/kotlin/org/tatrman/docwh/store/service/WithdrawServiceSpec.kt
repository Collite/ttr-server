// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.dx.protocol.RunVisibility

/**
 * A withdrawal over the memory profile: two documents X and Y in one mart, a page derived from X alone, one from
 * X and Y, one from Y alone, a Mention on each, vectors on every chunk and page. After X is withdrawn, nothing of X is
 * left and everything of Y is as it was ([Fixture.footprintOf]).
 */
class WithdrawServiceSpec :
    FunSpec({
        test("withdrawing X removes every row of X and its own page; Y and the shared page stay") {
            val f = Fixture()
            val yBefore = f.footprintOf(f.y)

            val r = f.c.withdraw.withdraw("doc-X")

            r.sourceIds shouldContainExactly listOf(f.x.sourceId)
            r.units shouldBe f.x.unitIds.size
            r.annotations shouldBe f.x.annotationIds.size
            r.chunkVectors shouldBe f.x.chunkIds.size
            r.pageVectors shouldBe 1
            r.memberships shouldBe 2 // X's source and its own page
            r.pagesDropped shouldContainExactly listOf(f.pageX)
            r.pagesKept shouldContainExactly listOf(f.pageXY)

            f.c.relational.getSource(f.x.sourceId) shouldBe null
            f.x.unitIds.forEach { f.c.relational.getUnit(it) shouldBe null }
            f.x.unitIds.forEach {
                f.c.annotations
                    .byUnit(it)
                    .shouldBeEmpty()
            }
            f.c.vector
                .embedded(NodeVectorRecord.CHUNK, f.x.chunkIds)
                .shouldBeEmpty()
            f.c.vector
                .embedded(NodeVectorRecord.PAGE, listOf(f.pageX))
                .shouldBeEmpty()
            f.c.relational.getPage(f.pageX) shouldBe null
            f.c.notebooks.memberSourceIds(f.mart) shouldBe setOf(f.y.sourceId)
            f.c.notebooks.memberPageIds(f.mart) shouldBe setOf(f.pageXY, f.pageY)
            f.c.fullText
                .search(FullTextQuery(text = "xylophone"), null)
                .shouldBeEmpty()
            f.c.fullText
                .searchPages(FullTextQuery(text = "xonly"), null)
                .shouldBeEmpty()

            val gone = f.xNodes() + GraphNodeRef(GraphNodeRef.PAGE, f.pageX)
            f.c.graph
                .allNodes()
                .filter { it in gone }
                .shouldBeEmpty()
            f.c.graph
                .allEdges()
                .filter { it.from.normalized() in gone || it.to.normalized() in gone }
                .shouldBeEmpty()
            f.c.graph.allNodes() shouldContainAll listOf(GraphNodeRef.concept("cn.Shared"))

            // the shared page keeps its edges into Y and loses those into X
            f.c.relational.getPage(f.pageXY) shouldNotBe null
            f.c.graph
                .neighbors(GraphNodeRef(GraphNodeRef.PAGE, f.pageXY), setOf(GraphEdgeKind.DERIVED_FROM))
                .map { it.to.id }
                .toSet() shouldBe
                f.y.sectionIds
                    .take(1)
                    .toSet()

            f.footprintOf(f.y) shouldBe yBefore
        }

        test("a second call and an unknown document remove nothing and answer zeros") {
            val f = Fixture()
            f.c.withdraw.withdraw("doc-X")
            val after = f.footprintOf(f.y)

            listOf("doc-X", "doc-unknown").forEach { id ->
                val r = f.c.withdraw.withdraw(id)
                r.sourceIds.shouldBeEmpty()
                r.units shouldBe 0
                r.annotations shouldBe 0
                r.chunkVectors shouldBe 0
                r.pageVectors shouldBe 0
                r.memberships shouldBe 0
                r.pagesDropped.shouldBeEmpty()
                r.pagesKept.shouldBeEmpty()
            }
            f.footprintOf(f.y) shouldBe after
        }

        test("a throw at the last delete rolls the whole withdrawal back, X included") {
            val f = Fixture()
            val xBefore = f.footprintOf(f.x)
            val yBefore = f.footprintOf(f.y)
            val failing =
                object : RelationalPort by f.c.relational {
                    override fun deleteSources(sourceIds: Collection<Long>): Int =
                        error("injected: the last delete fails")
                }
            val service =
                WithdrawService(failing, f.c.annotations, f.c.vector, f.c.notebooks, f.c.graph, f.c.fullText, f.c.tx)

            shouldThrow<IllegalStateException> { service.withdraw("doc-X") }

            f.footprintOf(f.x) shouldBe xBefore
            f.footprintOf(f.y) shouldBe yBefore
            f.c.relational.getPage(f.pageX) shouldNotBe null
            f.c.vector.embedded(NodeVectorRecord.PAGE, listOf(f.pageX)) shouldBe setOf(f.pageX)
        }

        test("a blank documentId is refused before anything is read") {
            shouldThrow<IllegalArgumentException> { Fixture().c.withdraw.withdraw(" ") }
        }
    })

private infix fun <T> Collection<T>.shouldContainAll(expected: Collection<T>) {
    expected.filter { it !in this }.shouldBeEmpty()
}

/** One document's ids as seeded. */
internal data class Doc(
    val sourceId: Long,
    val unitIds: Set<Long>,
    val sectionIds: List<Long>,
    val annotationIds: Set<Long>,
    val chunkIds: Set<Long>,
)

/** Everything a document has in the warehouse, read through the ports: equal before and after = untouched. */
internal data class Footprint(
    val source: Any?,
    val units: List<Any?>,
    val annotations: List<Any>,
    val chunkVectors: Set<Long>,
    val nodes: Set<GraphNodeRef>,
    val edges: List<String>,
    val member: Boolean,
    val pages: List<Any?>,
    val pageVectors: Set<Long>,
)

private class Fixture {
    val c = TestCorpus()
    val mart = c.notebook("mart")
    val x: Doc
    val y: Doc
    val pageX: Long
    val pageXY: Long
    val pageY: Long

    init {
        c.mirror("cn.Shared")
        x = seed("doc-X", listOf("xylophone lessons for X", "more about X"))
        y = seed("doc-Y", listOf("yodel lessons for Y", "more about Y"))
        val ids =
            c.pageLoad.loadPages(
                mart,
                listOf(
                    PageLoad(1, "SUMMARY", "Xonly", "xonly page", x.sectionIds),
                    PageLoad(2, "SUMMARY", "Both", "both page", listOf(x.sectionIds[0], y.sectionIds[0])),
                    PageLoad(3, "SUMMARY", "Yonly", "yonly page", y.sectionIds),
                ),
                emptyList(),
            )
        pageX = ids[0]
        pageXY = ids[1]
        pageY = ids[2]
        c.tx.inTransaction {
            c.vector.upsert(
                ids.map { NodeVectorRecord(NodeVectorRecord.PAGE, it, floatArrayOf(1f, 0f), "m", "1", "pages") },
            )
        }
    }

    private fun seed(
        documentId: String,
        parts: List<String>,
    ): Doc {
        val s = c.seedV1(mart, parts, title = documentId, metadata = mapOf("documentId" to MetadataSingle(documentId)))
        val sections = s.parts.map { it.id }
        c.annotationLoad.load(
            "mentions/$documentId",
            RunVisibility.ACTIVE,
            listOf(
                AnnotationInput(
                    NewAnnotation(
                        sections[0],
                        listOf(SpanRecord(sections[0], 0, 4)),
                        "Mention",
                        """{"concept":"cn.Shared","surface":"less"}""",
                        "golden",
                    ),
                ),
            ),
        )
        val units = c.relational.unitIdsOfSources(listOf(s.source.id))
        val chunks =
            sections
                .flatMap { u ->
                    c.annotations
                        .byUnit(u)
                        .filter { it.type == "Chunk" }
                        .map { it.id }
                }.toSet()
        c.tx.inTransaction {
            c.vector.upsert(
                chunks.map { NodeVectorRecord(NodeVectorRecord.CHUNK, it, floatArrayOf(0f, 1f), "m", "1", "embed") },
            )
        }
        return Doc(s.source.id, units, sections, c.annotations.idsOfUnits(units), chunks)
    }

    fun xNodes(): Set<GraphNodeRef> =
        setOf(GraphNodeRef(GraphNodeRef.SOURCE, x.sourceId)) + x.unitIds.map { GraphNodeRef(GraphNodeRef.UNIT, it) }

    fun footprintOf(d: Doc): Footprint {
        val nodes =
            setOf(GraphNodeRef(GraphNodeRef.SOURCE, d.sourceId)) + d.unitIds.map { GraphNodeRef(GraphNodeRef.UNIT, it) }
        val ownPages = if (d == x) listOf(pageX, pageXY) else listOf(pageXY, pageY)
        val pageNodes = ownPages.map { GraphNodeRef(GraphNodeRef.PAGE, it) }
        return Footprint(
            source = c.relational.getSource(d.sourceId),
            units = d.unitIds.sorted().map { c.relational.getUnit(it) },
            annotations = d.unitIds.sorted().flatMap { c.annotations.byUnit(it) },
            chunkVectors = c.vector.embedded(NodeVectorRecord.CHUNK, d.chunkIds),
            nodes =
                c.graph
                    .allNodes()
                    .filter { it in nodes || it in pageNodes }
                    .toSet(),
            edges =
                c.graph
                    .allEdges()
                    .filter { it.from.normalized() in nodes || it.to.normalized() in nodes }
                    .map { "${it.from}-${it.kind}->${it.to}" }
                    .sorted(),
            member = d.sourceId in c.notebooks.memberSourceIds(mart),
            pages = ownPages.map { c.relational.getPage(it) },
            pageVectors = c.vector.embedded(NodeVectorRecord.PAGE, ownPages),
        )
    }
}
