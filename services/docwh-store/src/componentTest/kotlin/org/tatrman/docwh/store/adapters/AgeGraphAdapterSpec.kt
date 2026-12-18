// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.SQLException
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.relational.NewSource

/**
 * The AGE graph plane on the real `docwh-postgres` image, as the
 * non-superuser Store role with AGE preloaded:
 * (a) V6_1, the AGE half of V6, is idempotent; (b) CONTAINS + neighbours; (c) the concept walk
 * with the mart filter; (d) edge properties round-trip; (e) a concept's qname is
 * its key; (f) a failed graph write rolls back the relational row of the same
 * transaction; (g) the pool's per-connection preamble survives a rollback.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class AgeGraphAdapterSpec :
    StringSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var db: Database
        lateinit var tx: ExposedTransactor
        val graph = AgeGraphAdapter(AgeSession())

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            val (d, database) = DocwhPg.appDatabase(pg)
            ds = d
            db = database
            tx = ExposedTransactor(db)
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        "(a) V6_1, the AGE graph migration, runs again without error (the late-extension repair)" {
            ds.connection.use { c ->
                // Flyway already applied it; a second and third run change nothing
                DocwhPg.runScript(c, "db/migration/V6_1__age_graph.sql")
                DocwhPg.runScript(c, "db/migration/V6_1__age_graph.sql")
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "SELECT count(*) FROM pg_catalog.pg_namespace WHERE nspname = 'docwh_graph'",
                        ).use {
                            it.next()
                            it.getInt(1) shouldBe 1
                        }
                }
            }
        }

        "(b) CONTAINS from a source reaches its unit" {
            tx.inTransaction {
                graph.upsertNode(GraphNodeRef("source", 1))
                graph.upsertNode(GraphNodeRef(GraphNodeRef.UNIT, 10))
                graph.relate(GraphNodeRef("source", 1), GraphNodeRef(GraphNodeRef.UNIT, 10), GraphEdgeKind.CONTAINS)
            }
            val ns = tx.inTransaction { graph.neighbors(GraphNodeRef("source", 1), setOf(GraphEdgeKind.CONTAINS)) }
            ns shouldHaveSize 1
            ns.single().to shouldBe GraphNodeRef(GraphNodeRef.UNIT, 10)
            ns.single().kind shouldBe GraphEdgeKind.CONTAINS
        }

        "(c) a concept-seeded walk returns the mentioning units and the page, within the mart" {
            val concept = GraphNodeRef.concept("cn.BlockedOrder")
            val u1 = GraphNodeRef(GraphNodeRef.UNIT, 101)
            val u2 = GraphNodeRef(GraphNodeRef.UNIT, 102)
            val outside = GraphNodeRef(GraphNodeRef.UNIT, 199)
            val page = GraphNodeRef("page", 150)
            tx.inTransaction {
                graph.upsertConcept(
                    GraphConcept(
                        "cn.BlockedOrder",
                        kind = "phase",
                        labels =
                            mapOf(
                                "en" to "blocked order",
                            ),
                    ),
                )
                listOf(u1 to 1L, u2 to 2L, outside to 3L).forEach { (u, aid) ->
                    graph.relate(u, concept, GraphEdgeKind.MENTIONS, properties = mention(aid))
                }
                graph.relate(page, concept, GraphEdgeKind.ABOUT)
                graph.relate(page, u1, GraphEdgeKind.DERIVED_FROM)
            }
            val edges = setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT, GraphEdgeKind.DERIVED_FROM)
            val walked =
                tx.inTransaction {
                    graph.walk(
                        listOf(concept),
                        edges,
                        hops = 2,
                        martUnitIds = setOf(101L, 102L),
                        martPageIds = null,
                    )
                }
            walked shouldContainExactlyInAnyOrder listOf(u1, u2, page)
            walked shouldNotContain outside

            val unfiltered =
                tx.inTransaction {
                    graph.walk(listOf(concept), edges, hops = 2, martUnitIds = null, martPageIds = null)
                }
            unfiltered shouldContainExactlyInAnyOrder listOf(u1, u2, outside, page)
        }

        "(c2) a walk does not pass THROUGH a unit outside the mart" {
            // concept ← MENTIONS ← unit 299 (outside) ← DERIVED_FROM ← page 250: the page is
            // reachable at hop 2 only via the outside unit, so a filtered walk must not see it.
            val concept = GraphNodeRef.concept("cn.ReturnedItem")
            tx.inTransaction {
                graph.upsertConcept(GraphConcept("cn.ReturnedItem"))
                graph.relate(
                    GraphNodeRef(GraphNodeRef.UNIT, 299),
                    concept,
                    GraphEdgeKind.MENTIONS,
                    properties = mention(9),
                )
                graph.relate(
                    GraphNodeRef("page", 250),
                    GraphNodeRef(GraphNodeRef.UNIT, 299),
                    GraphEdgeKind.DERIVED_FROM,
                )
            }
            val edges = setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.DERIVED_FROM)
            tx.inTransaction { graph.walk(listOf(concept), edges, 2, setOf(101L), null) } shouldBe emptyList()
            tx.inTransaction { graph.walk(listOf(concept), edges, 2, null, null) } shouldContainExactlyInAnyOrder
                listOf(GraphNodeRef(GraphNodeRef.UNIT, 299), GraphNodeRef("page", 250))
        }

        "(d) MENTIONS properties round-trip agtype → Long / Double / String" {
            val concept = GraphNodeRef.concept("cn.BlockedOrder")
            val out =
                tx.inTransaction {
                    graph.neighbors(
                        GraphNodeRef(GraphNodeRef.UNIT, 101),
                        setOf(GraphEdgeKind.MENTIONS),
                    )
                }
            out shouldHaveSize 1
            val p = out.single().properties
            p["annotation_id"] shouldBe 1L
            p["span_start"] shouldBe 3L
            p["span_end"] shouldBe 17L
            p["confidence"].shouldBeInstanceOf<Double>() shouldBe 0.91
            p["producer"] shouldBe "cz-mentions"
            out.single().to shouldBe concept
            // incoming at the concept sees all three mentions
            tx.inTransaction { graph.incoming(concept, setOf(GraphEdgeKind.MENTIONS)) } shouldHaveSize 3
        }

        "(d2) two mentions of one concept in one unit are two edges; re-relating one is idempotent" {
            val concept = GraphNodeRef.concept("cn.BlockedOrder")
            val u = GraphNodeRef(GraphNodeRef.UNIT, 102)
            tx.inTransaction {
                graph.relate(u, concept, GraphEdgeKind.MENTIONS, properties = mention(4))
                graph.relate(u, concept, GraphEdgeKind.MENTIONS, properties = mention(4))
            }
            tx
                .inTransaction {
                    graph.neighbors(u, setOf(GraphEdgeKind.MENTIONS))
                }.map { it.properties["annotation_id"] } shouldContainExactlyInAnyOrder
                listOf(2L, 4L)
        }

        "(e) a concept node is keyed by qname: upsert twice → one node, attributes updated" {
            tx.inTransaction {
                graph.upsertConcept(GraphConcept("cn.Shipment", kind = "entity", snapshotId = "snap-1"))
                graph.upsertConcept(
                    GraphConcept("cn.Shipment", kind = "entity", status = "CANDIDATE", snapshotId = "snap-2"),
                )
            }
            val count =
                tx.inTransaction {
                    AgeSession().cypher("MATCH (c:Concept {qname: 'cn.Shipment'}) RETURN count(c)")
                }
            count.single().single().scalar() shouldBe 1L
            val c = tx.inTransaction { graph.concept("cn.Shipment") }!!
            c.status shouldBe "CANDIDATE"
            c.snapshotId shouldBe "snap-2"
            tx.inTransaction { graph.concept("cn.BlockedOrder") }!!.labels shouldBe mapOf("en" to "blocked order")
        }

        "an edge outside the declared endpoint schema is refused (the walk could never follow it)" {
            shouldThrow<IllegalArgumentException> {
                tx.inTransaction {
                    graph.relate(
                        GraphNodeRef("source", 1),
                        GraphNodeRef("page", 2),
                        GraphEdgeKind.RELATED,
                    )
                }
            }
        }

        "(f) a failed graph write rolls back the relational row written in the same transaction" {
            val relational = ExposedRelationalAdapter()
            var sourceId = 0L
            shouldThrow<SQLException> {
                tx.inTransaction {
                    sourceId = relational.insertSource(NewSource(title = "rollback probe")).id
                    graph.upsertNode(GraphNodeRef("source", sourceId))
                    // a DB-side failure inside cypher() (division by zero)
                    AgeSession().cypher("CREATE (n:Unit {id: 1 / 0})")
                }
            }
            tx.inTransaction { relational.getSource(sourceId) } shouldBe null
            tx.inTransaction { graph.neighbors(GraphNodeRef("source", sourceId), emptySet()) } shouldBe emptyList()
            val nodes =
                tx.inTransaction {
                    AgeSession().cypher(
                        "MATCH (s:Source {id: \$id}) RETURN count(s)",
                        mapOf("id" to sourceId),
                    )
                }
            nodes.single().single().scalar() shouldBe 0L
        }

        "(g) a rolled-back first graph call leaves the connection's search path in place" {
            // one connection, never borrowed: tx 1's cypher() is its first graph call, and tx 1 rolls back
            DocwhPg.pool(pg, maximumPoolSize = 1).use { one ->
                val oneTx = ExposedTransactor(Database.connect(one))
                shouldThrow<IllegalStateException> {
                    oneTx.inTransaction {
                        graph.upsertNode(GraphNodeRef("source", 7_001))
                        error("a later write of the same transaction fails")
                    }
                }
                oneTx.inTransaction {
                    graph.relate(
                        GraphNodeRef("source", 7_002),
                        GraphNodeRef(GraphNodeRef.UNIT, 7_003),
                        GraphEdgeKind.CONTAINS,
                    )
                }
                oneTx
                    .inTransaction {
                        graph.neighbors(
                            GraphNodeRef("source", 7_002),
                            emptySet(),
                        )
                    }.map { it.to } shouldBe
                    listOf(GraphNodeRef(GraphNodeRef.UNIT, 7_003))
            }
        }
    })

private fun mention(annotationId: Long): Map<String, Any> =
    mapOf(
        "annotation_id" to annotationId,
        "span_start" to 3L,
        "span_end" to 17L,
        "confidence" to 0.91,
        "producer" to "cz-mentions",
    )
