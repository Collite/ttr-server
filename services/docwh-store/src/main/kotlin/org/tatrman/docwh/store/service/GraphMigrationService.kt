// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.graph.EdgeIdentity
import org.tatrman.docwh.store.adapters.graph.EndpointSchema
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphExport
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.bench.GraphArm
import org.tatrman.docwh.store.tx.Transactor

/** What a `migrateGraph` copied (`MigrateGraphResponse`). */
data class GraphMigrationReport(
    val to: GraphArm,
    val nodes: Int,
    val edges: Int,
    /** Nodes and edges the target cannot hold: outside AGE's labels or the endpoint schema. */
    val skippedOutsideEndpointSchema: Int,
    /** Target edges the source does not hold — removed, so the target's edges are a copy of the source's. */
    val removed: Int,
)

/**
 * `POST /admin/migrateGraph?to=age|adjacency` (replaces the Flyway Java
 * migration "V6_1 … dropped at V7"). Flyway runs whichever arm is selected, so a copy made at migrate time would be
 * stale by the time the switch flips, and dropping `graph_nodes`/`graph_edges` would take the rollback arm away.
 * Instead the operator copies the [live] arm into the standby one right before flipping `docwh.store.storage.graph`:
 * adjacency → AGE to move up, AGE → adjacency to roll back after writes on AGE. No dual-write, so writes on the live
 * arm between the copy and the flip are not in the copy: pause the pipeline, re-run the copy, then flip.
 *
 * `to` names the standby arm; the live arm is refused (`409 graph/migrate-into-live`) — a copy into it
 * would put back every edge the live arm removed since the standby was last written.
 *
 * Every node and edge of the source arm is read (`GraphExport`), then written through the target's `relateAll` in
 * batches of [BATCH], each its own transaction; the writes MERGE on identity, so a re-run changes nothing it already
 * copied. Endpoints are written with their edges; a node no copied edge touches is upserted alone. Into AGE, an edge
 * outside the endpoint schema or a node without a label is skipped and counted, and the mirrored concepts' attributes
 * (kind, labels, status, snapshot) are put on their nodes from `concepts`. Then the target's edges become the source's
 *: every target edge whose identity ([EdgeIdentity]) the source lacks — a superseded run's `MENTIONS`,
 * an `IS_A` the model dropped, while the other arm was live — is removed, in batches of [BATCH]. A node left without
 * edges may stay: a walk reaches nodes only over edges. Both edge lists are held in memory at once — an admin copy at
 * the benchmark corpus size (~70k edges) fits.
 *
 * Each transaction that touches AGE puts `ag_catalog` on its own search path and JIT off
 * ([AgeSession.useInThisTransaction]) and, with [loadAge], loads the library — so it runs from either arm's pool.
 * Refused (`409 graph/age-unavailable`) where the database cannot serve AGE: no grant or graph, a `LOAD 'age'` the
 * role may not run, or a probe `cypher()` that fails — all found in one readiness
 * transaction, the `LOAD` and the probe behind a savepoint. With [loadAge], the backends the copy used keep AGE
 * loaded ([AgeSession]).
 */
class GraphMigrationService(
    private val adjacency: ExposedGraphAdapter,
    private val age: AgeGraphAdapter,
    private val session: AgeSession,
    private val concepts: ConceptPort,
    private val transactor: Transactor,
    /** The arm the store serves the graph from (`docwh.store.storage.graph`) — never a copy's target. */
    private val live: GraphArm,
    /** `docwh.store.storage.age.load-library`: `LOAD 'age'` in each AGE transaction (a server that does not preload it). */
    private val loadAge: Boolean = false,
) {
    fun migrate(to: GraphArm): GraphMigrationReport {
        require(to == GraphArm.AGE || to == GraphArm.ADJACENCY) { "migrateGraph copies between age and adjacency" }
        if (to == live) {
            throw LoadRefusedException(
                409,
                "graph/migrate-into-live",
                "the store serves the graph from ${live.name.lowercase()}: copy into the standby arm, then flip " +
                    "docwh.store.storage.graph",
            )
        }
        val unavailable =
            transactor.inTransaction {
                // the LOAD runs in the probe's savepoint, where a refusal is an answer, not a 500
                session.useInThisTransaction(loadAge = false)
                if (!session.ready()) {
                    "this database has no AGE graph '${session.graph}' the app role may use (the age extension, " +
                        "USAGE on ag_catalog, and Flyway V6_1)"
                } else {
                    session.probe(loadAge)?.let {
                        if (it.load) {
                            "LOAD 'age' failed: ${it.message} — the role may not load it; preload AGE " +
                                "(shared_preload_libraries) instead and set docwh.store.storage.age.load-library = false"
                        } else {
                            "a probe cypher() failed: ${it.message} — where the server does not preload AGE, set " +
                                "docwh.store.storage.age.load-library = true (the role must be allowed to LOAD it)"
                        }
                    }
                }
            }
        if (unavailable != null) throw LoadRefusedException(409, "graph/age-unavailable", unavailable)
        val toAge = to == GraphArm.AGE
        val source: GraphExport = if (toAge) adjacency else age
        val targetExport: GraphExport = if (toAge) age else adjacency
        val target: GraphPort = if (toAge) age else adjacency
        val (nodes, edges) = read { source.allNodes() to source.allEdges() }
        val (copied, skippedEdges) = if (toAge) edges.partition(age::accepts) else edges to emptyList()
        val touched = copied.flatMap { listOf(it.from, it.to) }.toSet()
        val (alone, skippedNodes) = nodes.filterNot { it in touched }.partition { !toAge || isLabelled(it) }
        copied.chunked(BATCH).forEach { batch -> write { target.relateAll(batch) } }
        alone.chunked(BATCH).forEach { batch -> write { batch.forEach(target::upsertNode) } }
        if (toAge) {
            write {
                concepts.all().forEach {
                    age.upsertConcept(GraphConcept(it.qname, it.kind, it.labels, it.status.name, it.snapshotId))
                }
            }
        }
        val held = edges.map(EdgeIdentity::of).toSet()
        val stale = read { targetExport.allEdges() }.filterNot { EdgeIdentity.of(it) in held }
        stale.chunked(BATCH).forEach { batch -> write { target.unrelateAll(batch) } }
        val report =
            GraphMigrationReport(
                to = to,
                nodes = touched.size + alone.size,
                edges = copied.size,
                skippedOutsideEndpointSchema = skippedEdges.size + skippedNodes.size,
                removed = stale.size,
            )
        log.info("migrateGraph → {}: {}", to, report)
        return report
    }

    /** One write transaction, with `ag_catalog` on its search path. */
    private fun write(block: () -> Unit) =
        transactor.inTransaction {
            session.useInThisTransaction(loadAge)
            block()
        }

    /** One read transaction, with `ag_catalog` on its search path. */
    private fun <T> read(block: () -> T): T =
        transactor.read {
            session.useInThisTransaction(loadAge)
            block()
        }

    private fun isLabelled(node: GraphNodeRef): Boolean = node.kind in EndpointSchema.LABELS

    private companion object {
        val log = LoggerFactory.getLogger(GraphMigrationService::class.java)

        /** Rows per write transaction. */
        const val BATCH = 5_000
    }
}
