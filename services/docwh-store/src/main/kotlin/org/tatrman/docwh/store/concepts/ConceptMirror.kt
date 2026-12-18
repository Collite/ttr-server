// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.adapters.graph.EdgeIdentity
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.service.MENTION
import org.tatrman.docwh.store.service.conceptOf
import org.tatrman.docwh.store.service.mentionEdge
import org.tatrman.docwh.store.tx.Transactor
import kotlin.time.Duration

/** What a refresh did (`RefreshConceptsResponse`). */
data class RefreshResult(
    val snapshotId: String,
    /** True when the store already held this snapshot: nothing was written. */
    val unchanged: Boolean,
    /** Concepts written (every concept of a new snapshot). */
    val upserted: Int,
    /** Mirrored concepts the snapshot no longer has — kept, with their status, old snapshot id and edges. */
    val kept: Int,
    /** `IS_A`/`INVOLVES` targets the mirror does not hold — no edge, never an invented node. */
    val skippedEdges: Int,
    /** `IS_A`/`INVOLVES` edges of concepts in the snapshot that the snapshot no longer lists — removed. */
    val removedEdges: Int = 0,
    /** `MENTIONS` and `ABOUT` edges written for the concepts new to the mirror (loaded before it held them). */
    val linked: Int = 0,
)

/**
 * The concept mirror: a read-only copy of cn concepts, keyed by qname, refreshed per
 * model snapshot from a [ConceptSource]. One refresh, one transaction: the `concepts` rows, one `Concept` node per
 * concept (`GraphPort.upsertConcept` — AGE keeps kind, labels, status and snapshot on the node), the mirrored
 * `IS_A`/`INVOLVES` edges, and the late links of the concepts it did not hold before.
 *
 * Idempotent per snapshot: a refresh whose snapshot the store already holds writes nothing. A new snapshot:
 *  - rewrites every concept it has;
 *  - gives each concept IN it exactly the snapshot's `IS_A`/`INVOLVES` edges — one the snapshot no longer lists is
 *    removed, compared by identity (from, to, kind), never weight;
 *  - drops nothing else — a concept gone from the model keeps its row, status, old snapshot id and edges (a `MENTIONS`
 *    edge may point at it; logged);
 *  - skips an edge to a qname the mirror does not hold (logged): the mirror never invents a node;
 *  - links the concepts new to the mirror: the `MENTIONS` edge of every Mention of an ACTIVE run
 * that names one, and `ABOUT` from every page whose `conceptRef.metadataQname` names one. A load or a
 *    page load that came before the mirror held the concept wrote no edge (`annotation/concept-unknown`) — the first
 *    refresh had not run yet, or docproc ran a newer model than the last poll. One read of the active Mentions and
 *    one of the pages per [LINK_CHUNK] new concepts, the Mentions a page at a time: refreshes that add concepts are
 *    rare. A concept the mirror held before was linked at load.
 *
 * A refresh that writes takes the mirror's lock exclusively before it reads what the store holds
 * ([ConceptPort.lockMirror]); the annotation load, the promote and the page load take it shared before
 * they check which concepts are mirrored. A writer running beside the refresh then either waits for its commit and
 * sees the new concepts, or commits first and its rows are in the late link's reads — no edge is lost between them.
 * Every load waits while a refresh holds the lock, so the section stays short: the source is read before the
 * transaction opens (never a network call under the lock), and the mirrored edges are read once ([GraphPort.conceptEdges]).
 *
 * Switching `docwh.store.concepts.source` from `metadata` (which carries `INVOLVES`) to `archive` (which has none)
 * removes every `INVOLVES` edge at the next new snapshot — the snapshot lists none.
 */
class ConceptMirror(
    private val source: ConceptSource,
    private val concepts: ConceptPort,
    private val graph: GraphPort,
    private val annotations: AnnotationPort,
    private val relational: RelationalPort,
    private val transactor: Transactor,
) {
    /** Refresh from the source's current snapshot, or — with [snapshotId] — that one ([ConceptSourceException] if not). */
    suspend fun refresh(snapshotId: String? = null): RefreshResult {
        val snapshot = source.snapshot(snapshotId)
        return transactor.inTransaction { apply(snapshot) }
    }

    /**
     * Refresh at once, then every [interval] until [scope] ends — the poll that follows the mounted archive
     * (lex-matcher's two-clock precedent: the content id moves only when the file does, so most ticks are no-ops). The
     * first tick is the boot refresh, and it runs in [scope], not in the caller: with F3's late link it
     * may scan every active Mention, and the servers answer meanwhile. A failed tick is logged and the mirror keeps
     * what it holds.
     */
    fun poll(
        scope: CoroutineScope,
        interval: Duration,
    ): Job =
        scope.launch {
            while (isActive) {
                refreshLogged()
                delay(interval)
            }
        }

    /** A refresh whose failure is logged, not thrown (the poll's ticks). */
    suspend fun refreshLogged() {
        try {
            val r = refresh()
            if (!r.unchanged) {
                log.info(
                    "concept mirror: snapshot {}, {} concepts, {} kept, {} edges removed, {} linked",
                    r.snapshotId,
                    r.upserted,
                    r.kept,
                    r.removedEdges,
                    r.linked,
                )
            }
        } catch (e: Exception) {
            log.warn("concept mirror refresh failed, keeping what it holds: {}", e.message)
        }
    }

    private fun apply(snapshot: ConceptSnapshot): RefreshResult {
        val incoming = snapshot.concepts.map { it.qname }.toSet()
        if (concepts.lastSnapshotId() == snapshot.snapshotId) {
            val kept = (concepts.all().map { it.qname }.toSet() - incoming).size
            return RefreshResult(snapshot.snapshotId, unchanged = true, upserted = 0, kept = kept, skippedEdges = 0)
        }
        // before the first read of what the store holds: a writer deciding by `existing` commits first or waits (R1)
        concepts.lockMirror(exclusive = true)
        val stored = concepts.all().map { it.qname }.toSet()
        val kept = (stored - incoming).size
        val records =
            snapshot.concepts.map { ConceptRecord(it.qname, it.kind, it.labels, it.status, snapshot.snapshotId) }
        concepts.upsert(records)
        records.forEach {
            graph.upsertConcept(GraphConcept(it.qname, it.kind, it.labels, it.status.name, it.snapshotId))
        }
        val known = stored + incoming
        val wanted =
            snapshot.concepts.flatMap { c ->
                c.isA.map { Triple(c.qname, it, GraphEdgeKind.IS_A) } +
                    c.involves.map { Triple(c.qname, it, GraphEdgeKind.INVOLVES) }
            }
        val (present, missing) = wanted.partition { it.second in known }
        missing.forEach { (from, to, kind) ->
            log.warn("concept mirror: {} {} {} — no such concept, no edge", from, kind, to)
        }
        val edges =
            present.map { (from, to, kind) ->
                GraphEdgeRef(GraphNodeRef.concept(from), GraphNodeRef.concept(to), kind)
            }
        // a concept in the snapshot has exactly the snapshot's edges: what it no longer lists goes (one read, R1)
        val listed = edges.map(EdgeIdentity::of).toSet()
        val stale =
            graph
                .conceptEdges(MIRRORED)
                .filter { it.from.qname in incoming && EdgeIdentity.of(it) !in listed }
        graph.unrelateAll(stale)
        graph.relateAll(edges)
        val linked = link(incoming - stored)
        if (kept > 0) log.info("concept mirror: {} concepts gone from snapshot {} are kept", kept, snapshot.snapshotId)
        return RefreshResult(
            snapshot.snapshotId,
            unchanged = false,
            upserted = records.size,
            kept = kept,
            skippedEdges = missing.size,
            removedEdges = stale.size,
            linked = linked,
        )
    }

    /** The `MENTIONS` (active Mentions) and `ABOUT` (pages) edges of the concepts [added] to the mirror; their count. */
    private fun link(added: Set<String>): Int {
        if (added.isEmpty()) return 0
        var linked = 0
        // one bound value per qname in each read, so both sides are chunked
        added.chunked(LINK_CHUNK).forEach { chunk ->
            val qnames = chunk.toSet()
            var after: Long? = null
            do {
                val page =
                    annotations.list(
                        AnnotationFilter(
                            allowedSourceIds = null,
                            types = listOf(TypeSelector(MENTION)),
                            concepts = qnames,
                        ),
                        after,
                        PAGE,
                    )
                val mentions =
                    page.annotations.mapNotNull { a ->
                        conceptOf(a.payloadJson)?.takeIf { it in qnames }?.let { mentionEdge(a, it) }
                    }
                graph.relateAll(mentions)
                linked += mentions.size
                after = page.nextAfterId
            } while (after != null)
            val about =
                relational.pagesAbout(chunk).map { (pageId, qname) ->
                    GraphEdgeRef(
                        GraphNodeRef(GraphNodeRef.PAGE, pageId),
                        GraphNodeRef.concept(qname),
                        GraphEdgeKind.ABOUT,
                    )
                }
            graph.relateAll(about)
            linked += about.size
        }
        return linked
    }

    companion object {
        private val log = LoggerFactory.getLogger(ConceptMirror::class.java)

        /** The edges the mirror owns: a concept's outgoing `IS_A`/`INVOLVES`. */
        private val MIRRORED = setOf(GraphEdgeKind.IS_A, GraphEdgeKind.INVOLVES)

        /** New qnames per read of the active Mentions and of the pages about them (one bound value each). */
        internal const val LINK_CHUNK = 1_000

        /** Annotations per read page of the late link. */
        private const val PAGE = 1_000
    }
}
