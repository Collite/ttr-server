// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.InMemoryGraphAdapter

/**
 * The graph port contract on the in-memory adjacency adapter
 * (spike verdict; the Exposed adjacency adapter is integration-verified):
 * `CONTAINS` on ingest, idempotent node/edge upsert, neighbour fetch by kind.
 * concept nodes + the concept-seeded walk (the same contract runs on
 * all three adapters in componentTest `GraphPortContractSpec`).
 */
class GraphAdapterSpec :
    StringSpec({
        val source = GraphNodeRef("source", 1)
        val partA = GraphNodeRef(GraphNodeRef.UNIT, 2)
        val partB = GraphNodeRef(GraphNodeRef.UNIT, 3)

        "the pre-DX kind part is read as unit (one release)" {
            val g = InMemoryGraphAdapter()
            g.relate(source, GraphNodeRef(GraphNodeRef.PART, 2), GraphEdgeKind.CONTAINS)
            g.neighbors(source, emptySet()).map { it.to } shouldContainExactlyInAnyOrder listOf(partA)
            g.incoming(GraphNodeRef(GraphNodeRef.PART, 2), emptySet()).map { it.from } shouldContainExactlyInAnyOrder
                listOf(source)
            g.walk(
                listOf(GraphNodeRef(GraphNodeRef.PART, 2)),
                setOf(GraphEdgeKind.CONTAINS),
                1,
                null,
                null,
            ) shouldContainExactlyInAnyOrder
                listOf(source)
        }

        "relate writes CONTAINS and neighbours fetch by kind" {
            val g = InMemoryGraphAdapter()
            g.relate(source, partA, GraphEdgeKind.CONTAINS)
            g.relate(source, partB, GraphEdgeKind.CONTAINS)

            val ns = g.neighbors(source, setOf(GraphEdgeKind.CONTAINS))
            ns.map { it.to } shouldContainExactlyInAnyOrder listOf(partA, partB)
            ns.all { it.kind == GraphEdgeKind.CONTAINS } shouldBe true
        }

        "edge upsert is idempotent" {
            val g = InMemoryGraphAdapter()
            g.relate(source, partA, GraphEdgeKind.CONTAINS)
            g.relate(source, partA, GraphEdgeKind.CONTAINS) // no duplicate
            g.neighbors(source, emptySet()).size shouldBe 1
        }

        "neighbours are filtered by the requested edge kinds" {
            val g = InMemoryGraphAdapter()
            g.relate(source, partA, GraphEdgeKind.CONTAINS)
            g.relate(source, GraphNodeRef("page", 9), GraphEdgeKind.RELATED)
            g.neighbors(source, setOf(GraphEdgeKind.CONTAINS)).size shouldBe 1
            g.neighbors(source, emptySet()).size shouldBe 2 // empty == all kinds
        }

        "a concept seed walks MENTIONS back to its units and stops at the mart edge" {
            val g = InMemoryGraphAdapter()
            val c = GraphNodeRef.concept("cn.BlockedOrder")
            g.upsertConcept(GraphConcept("cn.BlockedOrder", labels = mapOf("en" to "blocked order")))
            g.relate(partA, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 1L))
            g.relate(partB, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 2L))
            g.relate(GraphNodeRef("page", 9), partB, GraphEdgeKind.DERIVED_FROM)
            val kinds = setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.DERIVED_FROM)

            g.walk(listOf(c), kinds, 2, null, null) shouldContainExactlyInAnyOrder
                listOf(partA, partB, GraphNodeRef("page", 9))
            // partB outside the mart: neither it nor the page behind it is reached
            g.walk(listOf(c), kinds, 2, setOf(partA.id), null) shouldContainExactlyInAnyOrder listOf(partA)
            g.concept("cn.BlockedOrder")!!.labels shouldBe mapOf("en" to "blocked order")
        }

        "two mentions of one concept in one unit are two edges; the same annotation is one" {
            val g = InMemoryGraphAdapter()
            val c = GraphNodeRef.concept("cn.BlockedOrder")
            g.relate(partA, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 1L))
            g.relate(partA, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 2L))
            g.relate(partA, c, GraphEdgeKind.MENTIONS, properties = mapOf("annotation_id" to 2L))
            g.neighbors(partA, setOf(GraphEdgeKind.MENTIONS)).size shouldBe 2
        }
    })
