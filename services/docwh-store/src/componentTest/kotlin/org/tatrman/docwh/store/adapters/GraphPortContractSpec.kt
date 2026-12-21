// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.annotation.InMemoryAnnotationAdapter
import org.tatrman.docwh.store.adapters.concept.InMemoryConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedNotebookAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import io.kotest.assertions.throwables.shouldThrow
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.graph.InMemoryGraphAdapter
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.InMemoryRelationalAdapter
import org.tatrman.docwh.store.concepts.ConceptMirror
import org.tatrman.docwh.store.concepts.ConceptSnapshot
import org.tatrman.docwh.store.concepts.ConceptSource
import org.tatrman.docwh.store.concepts.SourcedConcept
import org.tatrman.docwh.store.service.LinkLoad
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.docwh.store.service.PageLoadService
import org.tatrman.docwh.store.tx.Transactor

/**
 * One `GraphPort` contract, three adapters: in-memory,
 * the adjacency tables (V4 + V6) and AGE (V6_1), the latter two on the same
 * `docwh-postgres` container, migrated by Flyway as the service is. Every case
 * runs on every arm. Each case uses its
 * own id range so the arms never see each other's nodes.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class GraphPortContractSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        val arms = mutableListOf<Arm>()

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            val (d, db) = DocwhPg.appDatabase(pg)
            ds = d
            val tx = ExposedTransactor(db)
            arms += Arm("memory", InMemoryGraphAdapter(), null)
            arms += Arm("adjacency", ExposedGraphAdapter(), tx)
            arms += Arm("age", AgeGraphAdapter(AgeSession()), tx)
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        for (armName in listOf("memory", "adjacency", "age")) {
            context(armName) {
                fun a() = arms.single { it.name == armName }

                test("relate writes CONTAINS and neighbours fetch by kind") {
                    val arm = a()
                    val g = arm.graph
                    val s = GraphNodeRef("source", 1_001)
                    val page = GraphNodeRef("page", 1_100)
                    arm.run {
                        g.relate(s, GraphNodeRef(GraphNodeRef.UNIT, 1_002), GraphEdgeKind.CONTAINS)
                        g.relate(s, GraphNodeRef(GraphNodeRef.UNIT, 1_003), GraphEdgeKind.CONTAINS)
                        g.relate(page, GraphNodeRef(GraphNodeRef.UNIT, 1_002), GraphEdgeKind.DERIVED_FROM)
                        g.relate(page, GraphNodeRef("page", 1_101), GraphEdgeKind.RELATED)
                    }
                    arm
                        .run {
                            g.neighbors(
                                s,
                                setOf(GraphEdgeKind.CONTAINS),
                            )
                        }.map { it.to } shouldContainExactlyInAnyOrder
                        listOf(GraphNodeRef(GraphNodeRef.UNIT, 1_002), GraphNodeRef(GraphNodeRef.UNIT, 1_003))
                    arm.run { g.neighbors(page, setOf(GraphEdgeKind.DERIVED_FROM)) }.map { it.to } shouldBe
                        listOf(GraphNodeRef(GraphNodeRef.UNIT, 1_002))
                    arm.run { g.neighbors(page, emptySet()) }.size shouldBe 2 // empty == all kinds
                    arm
                        .run {
                            g.incoming(
                                GraphNodeRef(GraphNodeRef.UNIT, 1_002),
                                emptySet(),
                            )
                        }.map { it.from } shouldContainExactlyInAnyOrder
                        listOf(s, page)
                }

                test("removeNodes takes the nodes and every edge touching them, and nothing else") {
                    val arm = a()
                    val g = arm.graph
                    val s = GraphNodeRef("source", 9_001)
                    val u1 = GraphNodeRef(GraphNodeRef.UNIT, 9_002)
                    val u2 = GraphNodeRef(GraphNodeRef.UNIT, 9_003)
                    val other = GraphNodeRef(GraphNodeRef.UNIT, 9_004)
                    val page = GraphNodeRef("page", 9_100)
                    val c = GraphNodeRef.concept("cn.Remove${armName.length}")
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relate(s, u1, GraphEdgeKind.CONTAINS)
                        g.relate(s, u2, GraphEdgeKind.CONTAINS)
                        // out of a gone node
                        g.relate(u1, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to "9"))
                        g.relate(page, u1, GraphEdgeKind.DERIVED_FROM) // into a gone node, from one that stays
                        g.relate(page, other, GraphEdgeKind.DERIVED_FROM) // untouched
                        g.relate(other, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to "10"))
                    }
                    arm.run { g.removeNodes(listOf(s, u1, u2, GraphNodeRef(GraphNodeRef.UNIT, 9_999))) }
                    arm.run { g.neighbors(s, emptySet()) } shouldBe emptyList()
                    arm.run { g.incoming(u1, emptySet()) } shouldBe emptyList()
                    arm.run { g.neighbors(u1, emptySet()) } shouldBe emptyList()
                    arm.run { g.neighbors(page, setOf(GraphEdgeKind.DERIVED_FROM)) }.map { it.to } shouldBe
                        listOf(other)
                    arm.run { g.incoming(c, setOf(GraphEdgeKind.MENTIONS)) }.map { it.from } shouldBe listOf(other)
                    shouldThrow<IllegalArgumentException> { arm.run { g.removeNodes(listOf(c)) } }
                }

                test("edge upsert is idempotent") {
                    val arm = a()
                    val g = arm.graph
                    val s = GraphNodeRef("source", 2_001)
                    arm.run {
                        g.relate(s, GraphNodeRef(GraphNodeRef.UNIT, 2_002), GraphEdgeKind.CONTAINS)
                        g.relate(s, GraphNodeRef(GraphNodeRef.UNIT, 2_002), GraphEdgeKind.CONTAINS)
                    }
                    arm.run { g.neighbors(s, emptySet()) }.size shouldBe 1
                }

                test("a concept is keyed by qname and reachable from its mentions") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Contract${armName.length}")
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.upsertConcept(GraphConcept(c.qname!!, status = "CANDIDATE"))
                        g.relate(
                            GraphNodeRef(GraphNodeRef.UNIT, 3_001),
                            c,
                            GraphEdgeKind.MENTIONS,
                            properties =
                                mapOf(
                                    "annotation_id" to 31L,
                                ),
                        )
                    }
                    arm.run { g.incoming(c, setOf(GraphEdgeKind.MENTIONS)) }.map { it.from } shouldBe
                        listOf(GraphNodeRef(GraphNodeRef.UNIT, 3_001))
                    arm.run { g.neighbors(GraphNodeRef(GraphNodeRef.UNIT, 3_001), emptySet()) }.map { it.to } shouldBe
                        listOf(c)
                }

                test("walk: concept seed, two hops, mart filter excludes and blocks outside units") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Walk${armName.length}")
                    val inA = GraphNodeRef(GraphNodeRef.UNIT, 4_001)
                    val inB = GraphNodeRef(GraphNodeRef.UNIT, 4_002)
                    val out = GraphNodeRef(GraphNodeRef.UNIT, 4_009)
                    val page = GraphNodeRef("page", 4_100)
                    val behindOut = GraphNodeRef("page", 4_200)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relate(inA, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 41L))
                        g.relate(inB, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 42L))
                        g.relate(out, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 49L))
                        g.relate(page, c, GraphEdgeKind.ABOUT)
                        g.relate(page, inA, GraphEdgeKind.DERIVED_FROM)
                        g.relate(behindOut, out, GraphEdgeKind.DERIVED_FROM)
                        g.relate(GraphNodeRef("source", 4_500), inA, GraphEdgeKind.CONTAINS) // kind not walked
                    }
                    val kinds = setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT, GraphEdgeKind.DERIVED_FROM)
                    arm.run { g.walk(listOf(c), kinds, 2, setOf(4_001L, 4_002L), null) } shouldContainExactlyInAnyOrder
                        listOf(inA, inB, page)
                    arm.run { g.walk(listOf(c), kinds, 2, null, null) } shouldContainExactlyInAnyOrder
                        listOf(inA, inB, out, page, behindOut)
                    arm.run { g.walk(listOf(c), kinds, 1, null, null) } shouldContainExactlyInAnyOrder
                        listOf(inA, inB, out, page)
                    // Each node at its LEAST hop count — the page is ABOUT the concept (1) and derives
                    // from inA (2), inA mentions it (1) and sits under the page (2)
                    arm.run { g.reach(listOf(c), kinds, 2, null, null) } shouldBe
                        mapOf(inA to 1, inB to 1, out to 1, page to 1, behindOut to 2)
                }

                test("walk: a page outside the mart is neither returned nor walked through") {
                    val arm = a()
                    val g = arm.graph
                    // the concept is mentioned in mart A and in mart B; mart B compiled a page ABOUT it,
                    // and that page derives from a unit that is in mart A's unit list too
                    val c = GraphNodeRef.concept("cn.Scope${armName.length}")
                    val unitA = GraphNodeRef(GraphNodeRef.UNIT, 8_001)
                    val unitB = GraphNodeRef(GraphNodeRef.UNIT, 8_002)
                    val shared = GraphNodeRef(GraphNodeRef.UNIT, 8_003)
                    val pageA = GraphNodeRef(GraphNodeRef.PAGE, 8_100)
                    val pageB = GraphNodeRef(GraphNodeRef.PAGE, 8_200)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relate(unitA, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 81L))
                        g.relate(unitB, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 82L))
                        g.relate(pageA, c, GraphEdgeKind.ABOUT)
                        g.relate(pageB, c, GraphEdgeKind.ABOUT)
                        g.relate(pageB, shared, GraphEdgeKind.DERIVED_FROM)
                    }
                    val kinds = setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT, GraphEdgeKind.DERIVED_FROM)
                    val martA = setOf(8_001L, 8_003L)
                    arm.run { g.walk(listOf(c), kinds, 2, martA, setOf(8_100L)) } shouldContainExactlyInAnyOrder
                        listOf(unitA, pageA)
                    // pages unscoped: B's page and the unit behind it come back
                    arm.run { g.walk(listOf(c), kinds, 2, martA, null) } shouldContainExactlyInAnyOrder
                        listOf(unitA, pageA, pageB, shared)
                }

                test("two MENTIONS with different annotation ids are two edges, each with its span") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Twice${armName.length}")
                    val u = GraphNodeRef(GraphNodeRef.UNIT, 5_001)
                    // span_unit_id round-trips as a Long like the offsets
                    val first =
                        mapOf("annotation_id" to 4L, "span_unit_id" to 5_002L, "span_start" to 0L, "span_end" to 5L)
                    val second =
                        mapOf("annotation_id" to 5L, "span_unit_id" to 5_001L, "span_start" to 9L, "span_end" to 14L)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relate(u, c, GraphEdgeKind.MENTIONS, properties = first)
                        g.relate(u, c, GraphEdgeKind.MENTIONS, properties = second)
                    }
                    arm
                        .run {
                            g.incoming(
                                c,
                                setOf(GraphEdgeKind.MENTIONS),
                            )
                        }.map { it.properties } shouldContainExactlyInAnyOrder
                        listOf(first, second)
                }

                test("re-relating the same key updates its weight and properties instead of adding an edge") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Again${armName.length}")
                    val u = GraphNodeRef(GraphNodeRef.UNIT, 6_001)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relate(
                            u,
                            c,
                            GraphEdgeKind.MENTIONS,
                            1.0,
                            mapOf("annotation_id" to 6L, "span_start" to 0L),
                        )
                        g.relate(
                            u,
                            c,
                            GraphEdgeKind.MENTIONS,
                            0.5,
                            mapOf("annotation_id" to 6L, "span_start" to 2L),
                        )
                    }
                    val edges = arm.run { g.incoming(c, setOf(GraphEdgeKind.MENTIONS)) }
                    edges.map { it.weight to it.properties } shouldBe
                        listOf(0.5 to mapOf("annotation_id" to 6L, "span_start" to 2L))
                }

                test("a keyless relate after a keyed one is a second edge") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Keyless${armName.length}")
                    val u = GraphNodeRef(GraphNodeRef.UNIT, 7_001)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relate(u, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 7L))
                        g.relate(u, c, GraphEdgeKind.MENTIONS)
                    }
                    arm.run { g.incoming(c, setOf(GraphEdgeKind.MENTIONS)) }.map {
                        it.properties["annotation_id"]
                    } shouldContainExactlyInAnyOrder listOf(7L, null)
                }

                test("a re-relate that drops a property → the property is gone") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Drop${armName.length}")
                    val u = GraphNodeRef(GraphNodeRef.UNIT, 9_001)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relate(
                            u,
                            c,
                            GraphEdgeKind.MENTIONS,
                            properties = mapOf("annotation_id" to 9L, "span_start" to 0L, "producer" to "p"),
                        )
                        g.relate(u, c, GraphEdgeKind.MENTIONS, 0.5, mapOf("annotation_id" to 9L, "span_start" to 4L))
                    }
                    arm.run { g.incoming(c, setOf(GraphEdgeKind.MENTIONS)) }.map { it.weight to it.properties } shouldBe
                        listOf(0.5 to mapOf("annotation_id" to 9L, "span_start" to 4L))
                }

                test("relateAll: 100 edges in three (kind, from, to) groups are the edges of 100 relates") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Batch${armName.length}")
                    val units = (0 until 60).map { GraphNodeRef(GraphNodeRef.UNIT, 10_000L + it) }
                    val pages = (0 until 20).map { GraphNodeRef(GraphNodeRef.PAGE, 10_100L + it) }
                    val entity = GraphNodeRef("entity", 10_200)
                    val edges =
                        units.mapIndexed { i, u ->
                            // a property only some edges of the group carry
                            val props = mapOf("annotation_id" to 10_000L + i, "span_start" to i.toLong())
                            GraphEdgeRef(
                                u,
                                c,
                                GraphEdgeKind.MENTIONS,
                                1.0,
                                if (i % 2 ==
                                    0
                                ) {
                                    props + ("producer" to "p")
                                } else {
                                    props
                                },
                            )
                        } + pages.map { GraphEdgeRef(it, entity, GraphEdgeKind.MENTIONS) } +
                            pages.map { GraphEdgeRef(it, c, GraphEdgeKind.ABOUT, 0.25) }
                    edges.size shouldBe 100
                    // one identity twice in the batch: the later wins, as with two relates
                    val again = edges[0].copy(weight = 0.5, properties = mapOf("annotation_id" to 10_000L))
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relateAll(edges + again)
                    }
                    val expected = listOf(again) + edges.drop(1)
                    val stored =
                        arm.run {
                            g.incoming(c, setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT)) +
                                g.incoming(entity, setOf(GraphEdgeKind.MENTIONS))
                        }
                    stored shouldContainExactlyInAnyOrder expected
                }

                test("unrelateAll removes the edges with those identities and skips the ones that are not there") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Gone${armName.length}")
                    val u = GraphNodeRef(GraphNodeRef.UNIT, 11_001)
                    val kept = GraphEdgeRef(u, c, GraphEdgeKind.MENTIONS, 1.0, mapOf("annotation_id" to 111L))
                    val gone = GraphEdgeRef(u, c, GraphEdgeKind.MENTIONS, 1.0, mapOf("annotation_id" to 112L))
                    val keyless = GraphEdgeRef(u, c, GraphEdgeKind.MENTIONS)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relateAll(listOf(kept, gone, keyless))
                        // weight and properties other than the key are not compared; 113 was never there
                        g.unrelateAll(
                            listOf(
                                gone.copy(weight = 0.1, properties = mapOf("annotation_id" to 112L, "x" to 1L)),
                                keyless,
                                GraphEdgeRef(u, c, GraphEdgeKind.MENTIONS, 1.0, mapOf("annotation_id" to 113L)),
                            ),
                        )
                    }
                    arm.run { g.incoming(c, setOf(GraphEdgeKind.MENTIONS)) } shouldBe listOf(kept)
                }

                test("one unrelateAll removes 2 500 edges of one run and leaves the other run's") {
                    val arm = a()
                    val g = arm.graph
                    val c = GraphNodeRef.concept("cn.Many${armName.length}")

                    fun run(
                        base: Long,
                        n: Int,
                    ) = (0 until n).map {
                        GraphEdgeRef(
                            GraphNodeRef(GraphNodeRef.UNIT, 12_000L + it % 50),
                            c,
                            GraphEdgeKind.MENTIONS,
                            properties = mapOf("annotation_id" to base + it, "span_start" to it.toLong()),
                        )
                    }
                    val retired = run(120_000L, 2_500)
                    val active = run(130_000L, 10)
                    arm.run {
                        g.upsertConcept(GraphConcept(c.qname!!))
                        g.relateAll(retired + active)
                    }
                    arm.run { g.unrelateAll(retired) }
                    arm.run { g.incoming(c, setOf(GraphEdgeKind.MENTIONS)) } shouldContainExactlyInAnyOrder active
                }

                test("a concept in the snapshot has exactly its IS_A; one gone from it keeps its own") {
                    val arm = a()
                    val q = { name: String -> "cn.$name${armName.replaceFirstChar { it.uppercase() }}" }
                    val source =
                        object : ConceptSource {
                            var snapshot =
                                ConceptSnapshot(
                                    "f1-$armName-1",
                                    listOf(
                                        SourcedConcept(q("Review"), "event", emptyMap()),
                                        SourcedConcept(q("Feedback"), "event", emptyMap()),
                                        SourcedConcept(q("Negative"), "phase", emptyMap(), isA = listOf(q("Review"))),
                                        SourcedConcept(q("Old"), "phase", emptyMap(), isA = listOf(q("Review"))),
                                    ),
                                )

                            override suspend fun snapshot(snapshotId: String?) = snapshot
                        }
                    val mirror = arm.mirror(source)
                    mirror.refresh().unchanged shouldBe false
                    source.snapshot =
                        ConceptSnapshot(
                            "f1-$armName-2",
                            listOf(
                                SourcedConcept(q("Review"), "event", emptyMap()),
                                SourcedConcept(q("Feedback"), "event", emptyMap()),
                                SourcedConcept(q("Negative"), "phase", emptyMap(), isA = listOf(q("Feedback"))),
                            ),
                        )
                    mirror.refresh().removedEdges shouldBe 1

                    fun isA(name: String) =
                        arm
                            .run { arm.graph.neighbors(GraphNodeRef.concept(q(name)), setOf(GraphEdgeKind.IS_A)) }
                            .map { it.to }
                    isA("Negative") shouldBe listOf(GraphNodeRef.concept(q("Feedback")))
                    isA("Old") shouldBe listOf(GraphNodeRef.concept(q("Review")))
                }

                // The in-memory arm is covered by PageLoadServiceSpec (unit tier)
                test("a page link of a concept-only kind (IS_A) commits, stored as RELATED")
                    .config(enabled = armName != "memory") {
                        val arm = a()
                        val relational = ExposedRelationalAdapter()
                        val notebooks = ExposedNotebookAdapter()
                        val tx = requireNotNull(arm.tx)
                        tx.inTransaction { notebooks.create(NewNotebook("nb-f3-$armName", "Mart", "u")) }
                        val (p0, p1) =
                            PageLoadService(relational, arm.graph, notebooks, tx, ExposedConceptAdapter()).loadPages(
                                notebookId = "nb-f3-$armName",
                                pages =
                                    listOf(
                                        PageLoad(0, "SUMMARY", "A", "a", emptyList()),
                                        PageLoad(1, "ENTITY", "B", "b", emptyList()),
                                    ),
                                links = listOf(LinkLoad(0, 1, "IS_A")),
                            )
                        tx.inTransaction { relational.getPage(p1) }!!.title shouldBe "B"
                        arm
                            .run {
                                arm.graph.neighbors(
                                    GraphNodeRef("page", p0),
                                    emptySet(),
                                )
                            }.map { it.kind to it.to } shouldBe
                            listOf(GraphEdgeKind.RELATED to GraphNodeRef("page", p1))
                    }
            }
        }
    })

private class Arm(
    val name: String,
    val graph: GraphPort,
    val tx: ExposedTransactor?,
) {
    fun <T> run(block: () -> T): T = if (tx == null) block() else tx.inTransaction(block)

    /** The concept mirror over this arm's graph: the memory planes beside the memory arm, the Postgres ones else. */
    fun mirror(source: ConceptSource): ConceptMirror =
        if (tx == null) {
            val relational = InMemoryRelationalAdapter()
            ConceptMirror(
                source,
                InMemoryConceptAdapter(),
                graph,
                InMemoryAnnotationAdapter(relational, relational.ids),
                relational,
                object : Transactor {
                    override fun <T> inTransaction(block: () -> T): T = block()
                },
            )
        } else {
            ConceptMirror(
                source,
                ExposedConceptAdapter(),
                graph,
                ExposedAnnotationAdapter(),
                ExposedRelationalAdapter(),
                tx,
            )
        }
}
