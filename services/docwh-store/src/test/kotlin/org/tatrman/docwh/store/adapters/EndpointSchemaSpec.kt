// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.adapters.graph.EndpointSchema
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef

/**
 * The walk width `POST /traverse` is bounded by: the directed labelled paths the endpoint schema
 * expands from a start (AGE's `UNION` branches), counted without building them. Expected branch counts
 * are cumulative by start kind and hop.
 */
class EndpointSchemaSpec :
    FunSpec({
        val every = GraphEdgeKind.entries.toSet()

        test("pathCount over every kind: the reference table, cumulative per hop") {
            val table =
                mapOf(
                    GraphNodeRef.PAGE to listOf(18L, 282L, 4_088L),
                    GraphNodeRef.CONCEPT to listOf(6L, 51L, 521L),
                    GraphNodeRef.UNIT to listOf(3L, 29L, 359L),
                    GraphNodeRef.SOURCE to listOf(2L, 23L, 313L),
                )
            table.forEach { (kind, totals) ->
                (1..3).map { EndpointSchema.pathCount(kind, every, it) } shouldBe totals
            }
        }

        test("pathCount is the number of paths AGE's walk expands, for every label, kind subset and depth") {
            val subsets =
                listOf(every, setOf(GraphEdgeKind.RELATED), setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT))
            for (kind in listOf(GraphNodeRef.PAGE, GraphNodeRef.CONCEPT, GraphNodeRef.UNIT, GraphNodeRef.SOURCE)) {
                for (kinds in subsets) {
                    for (hops in 0..3) {
                        EndpointSchema.pathCount(kind, kinds, hops) shouldBe
                            EndpointSchema.paths(EndpointSchema.LABELS.getValue(kind), kinds, hops).size.toLong()
                    }
                }
            }
            // a part is a unit; a kind with no label has no paths
            EndpointSchema.pathCount(GraphNodeRef.PART, every, 2) shouldBe 29L
            EndpointSchema.pathCount("nope", every, 2) shouldBe 0L
        }
    })
