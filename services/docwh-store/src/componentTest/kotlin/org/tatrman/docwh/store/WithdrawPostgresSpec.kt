// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tatrman.docwh.store.adapters.DocwhImageGate
import org.tatrman.docwh.store.adapters.DocwhPg
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphExport
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.ConceptStatus
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.ContextQuery
import org.tatrman.docwh.store.service.NodeVectorInput
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.docwh.store.service.QuerySpec
import org.tatrman.docwh.store.service.WithdrawService
import org.tatrman.dx.protocol.RunVisibility

/**
 * A withdrawal on the `docwh-postgres` image, once per graph arm (`adjacency` and `age`): two
 * documents X and Y in one mart, a page from X alone, one from X and Y, one from Y alone, a Mention of a shared
 * concept on each, chunk and page vectors. Counted by SQL and by the arm's own export:
 * - after X is withdrawn, no row anywhere names X, nothing is orphaned, and Y's rows are exactly as before;
 * - retrieval (`getContext`) finds X before and nothing of X after, and finds Y the same both times;
 * - a throw at the last delete rolls the whole withdrawal back in Postgres, X included.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class WithdrawPostgresSpec :
    FunSpec({
        val pg = DocwhPg.container()
        val arms = linkedMapOf<String, Pair<CorpusStores, CorpusServices>>()

        val embeddings =
            object : EmbeddingsPort {
                override suspend fun embed(texts: List<String>): EmbedResult =
                    EmbedResult(texts.map { vectorOf(it) }, "fake", "1", 1536)
            }

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            for (arm in listOf("adjacency", "age")) {
                val config =
                    ConfigFactory
                        .parseString(
                            """
                            docwh.store.storage.profile = postgres
                            docwh.store.storage.graph = $arm
                            docwh.store.db.url = "${DocwhPg.url(pg, DocwhPg.APP_DB)}"
                            docwh.store.db.user = ${DocwhPg.APP_ROLE}
                            docwh.store.db.password = ${DocwhPg.APP_ROLE}
                            docwh.store.service-token = svc
                            """.trimIndent(),
                        ).withFallback(ConfigFactory.load())
                val s = CorpusStores.fromConfig(config)
                val stores =
                    CorpusStores(
                        s.relational,
                        s.annotations,
                        s.fullText,
                        s.notebooks,
                        s.graph,
                        s.vector,
                        embeddings,
                        s.embedConfig,
                        s.transactor,
                        s.profile,
                        s.concepts,
                    )
                arms[arm] = stores to CorpusServices.of(stores, config)
            }
        }
        afterSpec { pg.stop() }

        for (arm in listOf("adjacency", "age")) {
            context(arm) {
                test("X leaves every table and the graph; Y and the shared page stay exactly as they were") {
                    val (stores, services) = arms.getValue(arm)
                    val f = PgFixture(stores, services, "$arm-1")
                    val yBefore = f.footprint(f.y)
                    val yAnswerBefore = f.answer("yodel lessons").filter { it.sourceId == f.y.sourceId }
                    val yViewsBefore = f.views("yodel")
                    f.answer("xylophone lessons").map { it.sourceId } shouldContain f.x.sourceId
                    f.views("xylophone").let { v ->
                        v.query.any { it in f.x.unitIds } shouldBe true
                        v.similar shouldContain f.x.sourceId
                        v.pages shouldContainExactly listOf(f.pageX, f.pageXY, f.pageY).sorted()
                        v.sources shouldContainExactly listOf(f.x.sourceId, f.y.sourceId).sorted()
                    }

                    val r = services.withdraw.withdraw(f.x.documentId)

                    r.sourceIds shouldContainExactly listOf(f.x.sourceId)
                    r.pagesDropped shouldContainExactly listOf(f.pageX)
                    r.pagesKept shouldContainExactly listOf(f.pageXY)
                    // X's own page is gone; the shared page stays, with its vector, its load record and its node
                    f.footprint(f.x) shouldBe
                        Footprint.EMPTY.copy(pages = listOf(1), pageVectors = 1, pageLoads = 1, pageNodes = 1)
                    f.footprint(f.y) shouldBe yBefore
                    f.orphans() shouldBe
                        mapOf("chunkVectors" to 0L, "pageVectors" to 0L, "members" to 0L, "edges" to 0L)

                    f.answer("xylophone lessons").filter { it.sourceId == f.x.sourceId }.shouldBeEmpty()
                    f.answer("yodel lessons").filter { it.sourceId == f.y.sourceId } shouldBe yAnswerBefore
                    yAnswerBefore.size shouldBe 2
                    f.views("xylophone").let { v ->
                        v.query.filter { it in f.x.unitIds }.shouldBeEmpty()
                        v.similar.filter { it == f.x.sourceId }.shouldBeEmpty()
                        v.pages shouldContainExactly listOf(f.pageXY, f.pageY).sorted()
                        v.sources shouldContainExactly listOf(f.y.sourceId)
                    }
                    f.views("yodel").let { v ->
                        v.query shouldBe yViewsBefore.query
                        v.similar shouldBe yViewsBefore.similar
                    }
                }

                test("a throw at the last delete rolls everything back in Postgres, X included") {
                    val (stores, services) = arms.getValue(arm)
                    val f = PgFixture(stores, services, "$arm-2")
                    val xBefore = f.footprint(f.x)
                    val yBefore = f.footprint(f.y)
                    val failing =
                        object : RelationalPort by stores.relational {
                            override fun deleteSources(sourceIds: Collection<Long>): Int =
                                error("injected: the last delete fails")
                        }
                    val service =
                        WithdrawService(
                            failing,
                            stores.annotations,
                            stores.vector,
                            stores.notebooks,
                            stores.graph,
                            stores.fullText,
                            stores.transactor,
                        )

                    shouldThrow<IllegalStateException> { service.withdraw(f.x.documentId) }

                    f.footprint(f.x) shouldBe xBefore
                    f.footprint(f.y) shouldBe yBefore
                    f.answer("xylophone lessons").map { it.sourceId } shouldContain f.x.sourceId
                }
            }
        }
    })

/** One dimension per word: texts sharing a word share a dimension, so `getContext` finds them by vector too. */
private fun vectorOf(text: String): FloatArray =
    FloatArray(1536).also { v -> text.lowercase().split(' ').forEach { v[Math.floorMod(it.hashCode(), 1536)] = 1f } }

private data class PgDoc(
    val documentId: String,
    val sourceId: Long,
    val unitIds: List<Long>,
    val sectionIds: List<Long>,
)

/** Row counts naming one document, read by SQL and from the arm's export; `pages` lists which of its pages exist. */
private data class Footprint(
    val sources: Long,
    val units: Long,
    val annotations: Long,
    val chunkVectors: Long,
    val members: Long,
    val pages: List<Int>,
    val pageVectors: Long,
    val pageLoads: Long,
    val nodes: Int,
    val edges: Int,
    val pageNodes: Int,
) {
    companion object {
        val EMPTY = Footprint(0, 0, 0, 0, 0, emptyList(), 0, 0, 0, 0, 0)
    }
}

private class PgFixture(
    val stores: CorpusStores,
    val services: CorpusServices,
    tag: String,
) {
    val mart = "mart-$tag"
    val x: PgDoc
    val y: PgDoc
    val pageX: Long
    val pageXY: Long
    val pageY: Long
    private val concept = "cn.Shared"

    init {
        stores.transactor.inTransaction {
            stores.notebooks.create(NewNotebook(mart, "Mart $tag", "u"))
            stores.concepts.upsert(
                listOf(ConceptRecord(concept, "kind", mapOf("en" to "shared"), ConceptStatus.PROMOTED, "s")),
            )
            stores.graph.upsertConcept(GraphConcept(concept))
        }
        x = seed("doc-X-$tag", listOf("xylophone lessons for $tag", "more xylophone $tag"))
        y = seed("doc-Y-$tag", listOf("yodel lessons for $tag", "more yodel $tag"))
        val ids =
            services.pageLoad.loadPages(
                mart,
                listOf(
                    PageLoad(1, "SUMMARY", "Xonly $tag", "xylophone page", x.sectionIds),
                    PageLoad(2, "SUMMARY", "Both $tag", "both page", listOf(x.sectionIds[0], y.sectionIds[0])),
                    PageLoad(3, "SUMMARY", "Yonly $tag", "yodel page", y.sectionIds),
                ),
                emptyList(),
                loadKey = "compile/$tag",
            )
        pageX = ids[0]
        pageXY = ids[1]
        pageY = ids[2]
        stores.transactor.inTransaction {
            stores.vector.upsert(
                ids.map {
                    NodeVectorRecord(
                        NodeVectorRecord.PAGE,
                        it,
                        vectorOf("page $it"),
                        "fake",
                        "1",
                        "pages/$tag",
                    )
                },
            )
        }
    }

    private fun seed(
        documentId: String,
        parts: List<String>,
    ): PgDoc {
        val tree =
            listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "", mapOf("title" to MetadataSingle(documentId)))) +
                parts.mapIndexed { i, t -> NewUnit(-(i + 2L), -1, i, UnitKind.SECTION, t) }
        val loaded =
            services.ingestion.loadTree(
                mart,
                NewSource(title = documentId, metadata = mapOf("documentId" to MetadataSingle(documentId))),
                tree,
            )
        val sections = loaded.units.filter { it.kind == UnitKind.SECTION }
        val chunks =
            services.annotationLoad
                .load(
                    "chunk/$documentId",
                    RunVisibility.ACTIVE,
                    sections.map { u ->
                        AnnotationInput(
                            NewAnnotation(
                                u.id,
                                listOf(SpanRecord(u.id, 0, u.codePointLength)),
                                "Chunk",
                                """{"ordinal":0,"strategy":"test"}""",
                                "chunk-recursive",
                            ),
                        )
                    },
                ).ids
        services.annotationLoad.load(
            "mentions/$documentId",
            RunVisibility.ACTIVE,
            listOf(
                AnnotationInput(
                    NewAnnotation(
                        sections[0].id,
                        listOf(SpanRecord(sections[0].id, 0, 4)),
                        "Mention",
                        """{"concept":"$concept","surface":"less"}""",
                        "golden",
                    ),
                ),
            ),
        )
        services.annotationLoad.load("embed/$documentId", RunVisibility.ACTIVE, emptyList())
        services.vectorLoad.load(
            chunks.zip(sections).map { (id, u) ->
                NodeVectorInput(NodeVectorRecord.CHUNK, id, vectorOf(u.contentText), "fake", "1", "embed/$documentId")
            },
        )
        return PgDoc(documentId, loaded.source.id, loaded.units.map { it.id }, sections.map { it.id })
    }

    /** The other reads a caller has: `/query`'s part ids, `/findSimilar`'s sources, the mart's pages and sources. */
    data class Views(
        val query: List<Long>,
        val similar: List<Long>,
        val pages: List<Long>,
        val sources: List<Long>,
    )

    suspend fun views(word: String): Views =
        Views(
            query =
                services.queries
                    .query(QuerySpec(mart, text = word, limit = 50))
                    .map { it.id }
                    .sorted(),
            similar =
                services.context
                    .findSimilar(mart, word, 50)
                    .chunks
                    .map { it.sourceId }
                    .distinct()
                    .sorted(),
            pages =
                stores.transactor
                    .read {
                        stores.relational.pagesOfMart(
                            mart,
                            null,
                            null,
                            100,
                        )
                    }.map { it.id }
                    .sorted(),
            sources =
                stores.transactor
                    .read {
                        stores.relational.sourcesOfMart(
                            mart,
                            null,
                            100,
                        )
                    }.map { it.id }
                    .sorted(),
        )

    suspend fun answer(query: String) =
        services.context.getContext(ContextQuery(mart, query, includePages = false)).chunks

    private fun count(
        sql: String,
        ids: Collection<Long>,
    ): Long =
        stores.transactor.read {
            val jdbc = TransactionManager.current().connection.connection as java.sql.Connection
            jdbc.prepareStatement(sql).use { ps ->
                ps.setArray(1, jdbc.createArrayOf("bigint", ids.toTypedArray()))
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    fun footprint(d: PgDoc): Footprint {
        val own = if (d == x) listOf(pageX, pageXY) else listOf(pageXY, pageY)
        val nodes =
            (
                listOf(GraphNodeRef(GraphNodeRef.SOURCE, d.sourceId)) +
                    d.unitIds.map { GraphNodeRef(GraphNodeRef.UNIT, it) }
            ).toSet()
        val export = stores.graph as GraphExport
        val (allNodes, allEdges) = stores.transactor.read { export.allNodes() to export.allEdges() }
        return Footprint(
            sources = count("SELECT count(*) FROM sources WHERE id = ANY(?)", listOf(d.sourceId)),
            units = count("SELECT count(*) FROM units WHERE source_id = ANY(?)", listOf(d.sourceId)),
            annotations = count("SELECT count(*) FROM annotations WHERE unit_id = ANY(?)", d.unitIds),
            chunkVectors =
                count(
                    "SELECT count(*) FROM doc_vectors WHERE node_kind = 'chunk' AND node_id IN " +
                        "(SELECT id FROM annotations WHERE unit_id = ANY(?))",
                    d.unitIds,
                ),
            members =
                count(
                    "SELECT count(*) FROM notebook_members WHERE node_kind = 'source' AND node_id = ANY(?)",
                    listOf(d.sourceId),
                ),
            pages =
                own.indices.filter {
                    count(
                        "SELECT count(*) FROM pages WHERE id = ANY(?)",
                        listOf(own[it]),
                    ) > 0
                },
            pageVectors =
                count(
                    "SELECT count(*) FROM doc_vectors WHERE node_kind = 'page' AND node_id = ANY(?)",
                    own,
                ),
            pageLoads = count("SELECT count(*) FROM page_loads WHERE page_id = ANY(?)", own),
            nodes = allNodes.count { it.normalized() in nodes },
            edges = allEdges.count { it.from.normalized() in nodes || it.to.normalized() in nodes },
            pageNodes = allNodes.count { it.kind == GraphNodeRef.PAGE && it.id in own },
        )
    }

    private fun idsOf(sql: String): Set<Long> =
        stores.transactor.read {
            val jdbc = TransactionManager.current().connection.connection as java.sql.Connection
            jdbc.prepareStatement(sql).use { ps ->
                ps.executeQuery().use { rs ->
                    val out = HashSet<Long>()
                    while (rs.next()) out += rs.getLong(1)
                    out
                }
            }
        }

    /** Rows anywhere in the database, or edges in the arm, that name a source, unit or page no longer there. */
    fun orphans(): Map<String, Long> {
        val export = stores.graph as GraphExport
        val edges = stores.transactor.read { export.allEdges() }
        val live =
            mapOf(
                GraphNodeRef.SOURCE to idsOf("SELECT id FROM sources"),
                GraphNodeRef.UNIT to idsOf("SELECT id FROM units"),
                GraphNodeRef.PAGE to idsOf("SELECT id FROM pages"),
            )

        fun dead(n: GraphNodeRef) = live[n.normalized().kind]?.let { n.id !in it } ?: false
        return mapOf(
            "chunkVectors" to
                idsOf(
                    "SELECT dv.node_id FROM doc_vectors dv WHERE dv.node_kind = 'chunk' " +
                        "AND NOT EXISTS (SELECT 1 FROM annotations a WHERE a.id = dv.node_id)",
                ).size.toLong(),
            "pageVectors" to
                idsOf(
                    "SELECT dv.node_id FROM doc_vectors dv WHERE dv.node_kind = 'page' " +
                        "AND NOT EXISTS (SELECT 1 FROM pages p WHERE p.id = dv.node_id)",
                ).size.toLong(),
            "members" to
                idsOf(
                    "SELECT m.node_id FROM notebook_members m WHERE " +
                        "(m.node_kind = 'source' AND NOT EXISTS (SELECT 1 FROM sources s WHERE s.id = m.node_id)) OR " +
                        "(m.node_kind = 'page' AND NOT EXISTS (SELECT 1 FROM pages p WHERE p.id = m.node_id))",
                ).size.toLong(),
            "edges" to edges.count { dead(it.from) || dead(it.to) }.toLong(),
        )
    }
}
