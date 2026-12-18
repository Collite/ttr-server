// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.migration

import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.store.adapters.DocwhImageGate
import org.tatrman.docwh.store.adapters.DocwhPg
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef

/**
 * `V6__graph_v2` on adjacency data written before it: a concept node stored the V4
 * fallback's way (kind `concept:<qname>`, id 0) becomes kind `concept` keyed by its qname, on nodes and on both edge
 * endpoints; two concepts no longer collide on `(concept, 0)`; every V4 edge gets `edge_key ''` and empty
 * properties, and the arm reads the result through its port.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class V6GraphSpec :
    FunSpec({
        val pg = DocwhPg.container()

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
        }
        afterSpec { pg.stop() }

        test("V4-shaped concept rows become qname-keyed nodes and endpoints") {
            DocwhPg.pool(pg).use { ds ->
                Flyway
                    .configure()
                    .dataSource(ds)
                    .target("5")
                    .load()
                    .migrate()
                ds.connection.use { c ->
                    c.createStatement().use {
                        it.execute(
                            "INSERT INTO graph_nodes (kind, id) VALUES ('unit', 11), ('concept:cn.Review', 0), " +
                                "('concept:cn.Claim', 0)",
                        )
                        it.execute(
                            "INSERT INTO graph_edges (from_kind, from_id, to_kind, to_id, kind, weight) VALUES " +
                                "('unit', 11, 'concept:cn.Review', 0, 'MENTIONS', 1.0), " +
                                "('unit', 11, 'concept:cn.Claim', 0, 'MENTIONS', 0.5), " +
                                "('concept:cn.Claim', 0, 'concept:cn.Review', 0, 'IS_A', 1.0)",
                        )
                    }
                }
                Flyway
                    .configure()
                    .dataSource(ds)
                    .load()
                    .migrate()
                val tx = ExposedTransactor(Database.connect(ds))
                val graph = ExposedGraphAdapter()
                val unit = GraphNodeRef(GraphNodeRef.UNIT, 11)
                val review = GraphNodeRef.concept("cn.Review")
                val claim = GraphNodeRef.concept("cn.Claim")
                tx.inTransaction { graph.allNodes() } shouldContainExactlyInAnyOrder listOf(unit, review, claim)
                tx.inTransaction { graph.neighbors(unit, emptySet()) } shouldContainExactlyInAnyOrder
                    listOf(
                        GraphEdgeRef(unit, review, GraphEdgeKind.MENTIONS),
                        GraphEdgeRef(unit, claim, GraphEdgeKind.MENTIONS, 0.5),
                    )
                tx.inTransaction { graph.neighbors(claim, setOf(GraphEdgeKind.IS_A)) }.map { it.to } shouldBe
                    listOf(review)
                tx.inTransaction {
                    graph.walk(listOf(review), setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.IS_A), 1, null, null)
                } shouldContainExactlyInAnyOrder listOf(unit, claim)
            }
        }
    })
