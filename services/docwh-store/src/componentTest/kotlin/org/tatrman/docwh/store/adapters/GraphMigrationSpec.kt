// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.store.CorpusStores
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.bench.GraphArm
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.ConceptStatus
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.GraphMigrationService
import org.tatrman.dx.protocol.RunVisibility

/**
 * `POST /admin/migrateGraph`'s service on the `docwh-postgres` image: an adjacency graph copied into AGE
 * walks to the same set on both arms; a re-run copies nothing twice; an edge outside AGE's endpoint schema is
 * skipped and counted; the concepts' attributes land on their AGE nodes; writes made on AGE go back with
 * `to = adjacency`, and so do its removals — the target becomes a copy of the source. The service
 * runs on a pool WITHOUT the AGE arm's preamble — the adjacency arm's pool, where an operator calls it before flipping
 * the switch — so every AGE transaction sets its own search path.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class GraphMigrationSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var tx: ExposedTransactor
        val adjacency = ExposedGraphAdapter()
        val session = AgeSession()
        val age = AgeGraphAdapter(session)
        val concepts = ExposedConceptAdapter()
        lateinit var migration: GraphMigrationService
        lateinit var rollback: GraphMigrationService

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            DocwhPg.appDatabase(pg).first.close() // Flyway, V6_1 creates the AGE graph
            ds =
                CorpusStores.pool(
                    jdbcUrl = DocwhPg.url(pg, DocwhPg.APP_DB),
                    user = DocwhPg.APP_ROLE,
                    password = DocwhPg.APP_ROLE,
                    maximumPoolSize = 2,
                    connectionInitSql = null, // the adjacency arm's pool
                )
            tx = ExposedTransactor(Database.connect(ds))
            // live adjacency copies into AGE; once flipped, live AGE copies back (the rollback)
            migration = GraphMigrationService(adjacency, age, session, concepts, tx, live = GraphArm.ADJACENCY)
            rollback = GraphMigrationService(adjacency, age, session, concepts, tx, live = GraphArm.AGE)
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        /** A transaction that reaches AGE from this pool. */
        fun <T> onAge(block: () -> T): T =
            tx.inTransaction {
                session.useInThisTransaction()
                block()
            }

        val c = GraphNodeRef.concept("cn.Review")
        val source = GraphNodeRef(GraphNodeRef.SOURCE, 100)
        val u1 = GraphNodeRef(GraphNodeRef.UNIT, 101)
        val u2 = GraphNodeRef(GraphNodeRef.UNIT, 102)
        val page = GraphNodeRef(GraphNodeRef.PAGE, 150)
        val lonely = GraphNodeRef(GraphNodeRef.SOURCE, 199)
        val kinds =
            setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT, GraphEdgeKind.DERIVED_FROM, GraphEdgeKind.CONTAINS)

        test(
            "adjacency → AGE: the same walk on both arms, the outside-schema edge skipped, the concept's attributes set",
        ) {
            tx.inTransaction {
                concepts.upsert(
                    listOf(ConceptRecord("cn.Review", "event", mapOf("en" to "review"), ConceptStatus.PROMOTED, "s1")),
                )
                adjacency.upsertConcept(GraphConcept("cn.Review"))
                adjacency.relateAll(
                    listOf(
                        GraphEdgeRef(source, u1, GraphEdgeKind.CONTAINS),
                        GraphEdgeRef(source, u2, GraphEdgeKind.CONTAINS),
                        GraphEdgeRef(
                            u1,
                            c,
                            GraphEdgeKind.MENTIONS,
                            properties =
                                mapOf(
                                    "annotation_id" to 7L,
                                    "span_start" to 0L,
                                    "span_end" to 5L,
                                    "producer" to "p",
                                ),
                        ),
                        GraphEdgeRef(u2, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 8L)),
                        GraphEdgeRef(page, c, GraphEdgeKind.ABOUT, 0.5),
                        GraphEdgeRef(page, u1, GraphEdgeKind.DERIVED_FROM),
                        // adjacency takes any edge; AGE's endpoint schema has no Unit→Unit CONTAINS
                        GraphEdgeRef(u1, u2, GraphEdgeKind.CONTAINS),
                    ),
                )
                adjacency.upsertNode(lonely)
            }
            val report = migration.migrate(GraphArm.AGE)
            report.edges shouldBe 6
            report.skippedOutsideEndpointSchema shouldBe 1
            report.nodes shouldBe 6 // source, two units, page, concept + the lonely source

            for (hops in 1..2) {
                val onAdjacency = tx.inTransaction { adjacency.walk(listOf(c), kinds, hops, null, null) }
                onAge { age.walk(listOf(c), kinds, hops, null, null) } shouldContainExactlyInAnyOrder onAdjacency
                val mart = setOf(101L)
                onAge { age.walk(listOf(c), kinds, hops, mart, setOf(150L)) } shouldContainExactlyInAnyOrder
                    tx.inTransaction { adjacency.walk(listOf(c), kinds, hops, mart, setOf(150L)) }
            }
            onAge { age.incoming(c, setOf(GraphEdgeKind.MENTIONS)) } shouldContainExactlyInAnyOrder
                tx.inTransaction { adjacency.incoming(c, setOf(GraphEdgeKind.MENTIONS)) }
            onAge { age.allNodes() }.contains(lonely) shouldBe true
            onAge { age.concept("cn.Review") }!!.labels shouldBe mapOf("en" to "review")
        }

        test("a re-run copies nothing twice") {
            val before = onAge { age.allEdges().size to age.allNodes().size }
            migration.migrate(GraphArm.AGE).edges shouldBe 6
            onAge { age.allEdges().size to age.allNodes().size } shouldBe before
        }

        test("AGE → adjacency carries back what was written on AGE (the rollback)") {
            val u3 = GraphNodeRef(GraphNodeRef.UNIT, 103)
            onAge {
                age.relate(
                    u3,
                    c,
                    GraphEdgeKind.MENTIONS,
                    properties =
                        mapOf(
                            "annotation_id" to 9L,
                            "span_start" to 1L,
                        ),
                )
            }
            val report = rollback.migrate(GraphArm.ADJACENCY)
            report.skippedOutsideEndpointSchema shouldBe 0
            // adjacency's Unit→Unit CONTAINS was never on AGE: the copy makes adjacency's edges AGE's
            report.removed shouldBe 1
            tx.inTransaction { adjacency.neighbors(u1, setOf(GraphEdgeKind.CONTAINS)) }.shouldBeEmpty()
            tx
                .inTransaction {
                    adjacency.incoming(c, setOf(GraphEdgeKind.MENTIONS))
                }.map { it.from to it.properties } shouldContainExactlyInAnyOrder
                listOf(
                    u1 to mapOf("annotation_id" to 7L, "span_start" to 0L, "span_end" to 5L, "producer" to "p"),
                    u2 to mapOf("annotation_id" to 8L),
                    u3 to mapOf("annotation_id" to 9L, "span_start" to 1L),
                )
        }

        test("a promote on AGE goes back with the rollback copy — the superseded run's edges too") {
            val agePool = DocwhPg.pool(pg, maximumPoolSize = 2) // the AGE arm's pool, with its preamble
            try {
                val onAgeArm = ExposedTransactor(Database.connect(agePool))
                val relational = ExposedRelationalAdapter()
                val annotations = ExposedAnnotationAdapter()
                val loadOnAdjacency = AnnotationLoadService(relational, annotations, tx, adjacency, concepts)
                loadOnAdjacency.upsertEngineTypes()
                val loadOnAge = AnnotationLoadService(relational, annotations, onAgeArm, age, concepts)
                val gadget = GraphNodeRef.concept("cn.Gadget")
                val (a, b) =
                    tx.inTransaction {
                        concepts.upsert(
                            listOf(ConceptRecord("cn.Gadget", "kind", emptyMap(), ConceptStatus.PROMOTED, "s1")),
                        )
                        adjacency.upsertConcept(GraphConcept("cn.Gadget"))
                        val s = relational.insertSource(NewSource(title = "Gadgets"))
                        relational.insertUnits(
                            s.id,
                            listOf(
                                NewUnit(-1, null, 0, UnitKind.SECTION, "Gadget A."),
                                NewUnit(-2, null, 1, UnitKind.SECTION, "Gadget B."),
                            ),
                        )
                    }

                fun mention(unit: Long) =
                    AnnotationInput(
                        NewAnnotation(
                            unit,
                            listOf(SpanRecord(unit, 0, 6)),
                            "Mention",
                            """{"concept":"cn.Gadget","surface":"Gadget"}""",
                            "cz-mentions",
                        ),
                    )
                // run A is active on adjacency, then the store moves up to AGE
                loadOnAdjacency.load("mig/A", RunVisibility.ACTIVE, listOf(mention(a.id))).mentionsLinked shouldBe 1
                migration.migrate(GraphArm.AGE)
                // on AGE, B supersedes A: A's edge goes, B's comes
                loadOnAge.load("mig/B", RunVisibility.CANDIDATE, listOf(mention(b.id)))
                loadOnAge.supersede("mig/A", "mig/B")
                val one = setOf(GraphEdgeKind.MENTIONS)
                onAge { age.walk(listOf(gadget), one, 1, null, null) } shouldBe
                    listOf(GraphNodeRef(GraphNodeRef.UNIT, b.id))

                // the rollback copy removes A's edge from adjacency: both arms walk to B's unit alone
                rollback.migrate(GraphArm.ADJACENCY).removed shouldBe 1
                tx.inTransaction { adjacency.walk(listOf(gadget), one, 1, null, null) } shouldBe
                    onAge { age.walk(listOf(gadget), one, 1, null, null) }
                // a re-run removes nothing more
                rollback.migrate(GraphArm.ADJACENCY).removed shouldBe 0
            } finally {
                agePool.close()
            }
        }

        test("a failing probe answers its error and leaves the transaction usable (a savepoint)") {
            tx.inTransaction {
                session.useInThisTransaction()
                AgeSession("no_such_graph").probe()!!.message shouldContain "no_such_graph"
                session.probe() shouldBe null
                adjacency.allNodes().contains(lonely) shouldBe true // still in the same, healthy transaction
            }
        }
    })
