// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.state

import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.catalog.CatalogDocument
import org.tatrman.docwh.pipeline.catalog.DocumentWithdrawal
import org.tatrman.docwh.pipeline.catalog.LineageRun
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.dispatch.WorkItemDispatcher
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.pgmq.Queues

/** What one recovery pass did. */
data class RecoveryReport(
    val planned: Int,
    val replayed: Int,
    val dispatched: Int,
    val resent: Int,
)

/**
 * The `pipeline` DB is disposable — its loss is recovered from the durable
 * catalogue and the warehouse's `runs_visibility`. At boot, before the loops start:
 * 1. every catalogued document — its newest registered version — without a `pipeline.documents` row is
 *    planned again in the generation its live runs belong to, and its steps are **replayed**: for each
 *    step scope, the newest answered run (SUCCEEDED / ABSTAINED / REUSED) of the catalogue's lineage that is live —
 *    the warehouse holds it ACTIVE (SHADOW for a mentor's), or, for a run the warehouse never recorded (docproc
 *    records one only when it loaded output: `lemmatize`, `record-etl`, a run that found nothing), the lineage says
 *    it ran ACTIVE (SHADOW). Runs of any generation count, newest generation first, so a promoted generation is the
 *    plan again and a step it reused lends the older run that is still live; the plan's generation is the newest
 *    among them. A replayed step is DONE under that run **at the run's own version hash** (a pack change across
 *    the loss stays visible to [org.tatrman.docwh.pipeline.runs.RunLifecycle.detectChanges], which opens its job — a
 *    fresh dispatch would bypass the approval and its estimate; a lineage row with no hash matches nothing). A split
 *    is replayed with the source and tree the warehouse holds, and what a replay releases is replayed in turn; every
 *    other READY step is dispatched as new work (its run id is the attempt's, so a worker's own idempotency by run
 *    answers a half-written one). Subject steps go through the tick as usual.
 * 2. the generation and job sequences move past the highest generation the lineage and the warehouse hold, so a
 *    later job never reuses one.
 * 3. a QUEUED step whose work message is gone (not on its queues, no completion waiting on `done`) is sent again.
 * One transaction per document; a document that fails is logged and left for the next boot.
 */
class Recovery(
    private val pack: Pack,
    private val planner: Planner,
    private val dispatcher: WorkItemDispatcher,
    private val state: ProcessingState,
    private val store: StoreClient,
    private val catalog: AssetCatalog,
) {
    private val log = LoggerFactory.getLogger(Recovery::class.java)

    fun run(): RecoveryReport {
        var planned = 0
        var replayed = 0
        var dispatched = 0
        var highest = 0L
        val newest =
            catalog
                .documents()
                .groupBy { it.document.documentId }
                .values
                .map { versions -> versions.maxWith(compareBy({ it.registeredAt }, { it.document.version })) }
        for (doc in newest.filter { d -> state.tx { document(d.document.documentId, d.document.version) } == null }) {
            try {
                val r = recover(doc) ?: continue
                planned++
                replayed += r.replayed
                dispatched += r.dispatched
                highest = maxOf(highest, r.highest)
            } catch (e: Exception) {
                log.error(
                    "recovering {}@{} failed (left for the next boot): {}",
                    doc.document.documentId,
                    doc.document.version,
                    e.message,
                    e,
                )
            }
        }
        if (highest > 0) state.tx { seedSequences(highest) }
        val resent = resendLost()
        val report = RecoveryReport(planned, replayed, dispatched, resent)
        if (planned + resent > 0) log.info("recovery: {}", report)
        return report
    }

    private class Recovered(
        val replayed: Int,
        val dispatched: Int,
        val highest: Long,
    )

    /** One document: planned in its live generation, then replayed. A withdrawn document is never planned again. */
    private fun recover(doc: CatalogDocument): Recovered? {
        if (doc.document.status == DocumentWithdrawal.WITHDRAWN) {
            log.info("{}@{}: withdrawn — not recovered", doc.document.documentId, doc.document.version)
            return null
        }
        val graph =
            pack.feeds[doc.document.feed] ?: run {
                log.warn("{}: feed {} is not in the pack — not recovered", doc.document.documentId, doc.document.feed)
                return null
            }
        val lineage = catalog.lineage(doc.assetId).runs
        val answered = lineage.filter { it.status in ANSWERED }
        val states = if (answered.isEmpty()) emptyMap() else store.runStates(answered.map { it.runId })
        // the runs still live, each step scope's newest (generation, then attempt)
        val live =
            answered
                .filter { r ->
                    when (states[r.runId]?.state) {
                        ACTIVE, SHADOW -> true
                        null -> r.visibility == ACTIVE || r.visibility == SHADOW
                        else -> false
                    }
                }.groupBy { it.family to scopeOf(it.stepId) }
                .mapValues { (_, runs) ->
                    runs.maxWith(compareBy({ generationOf(it.generation) }, { attemptOf(it.runId) }))
                }
        val highest =
            (
                lineage.map {
                    generationOf(
                        it.generation,
                    )
                } + states.values.map { generationOf(it.generation) }
            ).maxOrNull()
                ?: 0L
        val generation =
            live.values.maxOfOrNull { generationOf(it.generation) }?.let { "g$it" } ?: Planner.LIVE_GENERATION
        return state.tx {
            val planned = planner.planDocument(this, doc.document, doc.assetId, graph, generation)
            var replayed = 0
            var dispatched = 0
            val queue = ArrayDeque(planned.ready)
            while (queue.isNotEmpty()) {
                val s = queue.removeFirst()
                val run = live[s.family to scopeOf(s.stepId)]
                if (run == null) {
                    dispatcher.dispatch(this, listOf(s))
                    dispatched++
                    continue
                }
                queue += replay(this, s, run, doc)
                replayed++
            }
            log.info(
                "{}@{} recovered in {}: {} steps replayed, {} dispatched",
                doc.document.documentId,
                doc.document.version,
                generation,
                replayed,
                dispatched,
            )
            Recovered(replayed, dispatched, highest)
        }
    }

    /**
     * [s] answered by [run] before the loss: its run row back, the step DONE at the run's own version hash (none
     * recorded = [UNKNOWN_HASH], which matches no pack); answers what that made READY.
     */
    private fun replay(
        tx: StateTx,
        s: StepRow,
        run: LineageRun,
        doc: CatalogDocument,
    ): List<StepRow> {
        val plan = tx.plan(s.planId)!!
        val def = pack.processors[s.family]
        var children = emptyList<Long>()
        if (def?.manifest?.kind == Planner.SPLIT_KIND) {
            val source =
                store.sourcesOf(doc.document.documentId, doc.document.version).firstOrNull()
                    ?: return tx.let {
                        dispatcher.dispatch(it, listOf(s))
                        emptyList()
                    }
            val tree = store.unitsOf(source.id).units
            val root = tree.firstOrNull { it.kind == DOCUMENT_KIND }?.id
            children = tree.filter { it.kind == SECTION_KIND }.sortedBy { it.idx }.map { it.id }
            tx.putPlan(plan.copy(sourceId = source.id, documentUnitId = root))
        }
        val attempt = attemptOf(run.runId)
        val versionHash = run.versionHash ?: UNKNOWN_HASH
        if (versionHash != s.versionHash) {
            log.warn(
                "{}: replayed under {} at {} — the pack has {}: the next change detection sees it",
                s.stepId,
                run.runId,
                versionHash,
                s.versionHash,
            )
        }
        tx.putRun(
            RunRow(
                runId = run.runId,
                stepId = s.stepId,
                planId = s.planId,
                family = s.family,
                versionHash = versionHash,
                documentId = plan.documentId,
                visibility = s.visibility,
                status = CompletionStatus.valueOf(run.status),
                worker = RECOVERED,
                startedAt = tx.now,
                finishedAt = tx.now,
                generation = run.generation,
            ),
        )
        tx.applyOnce(run.runId)
        return planner.onStepFinished(
            tx,
            s.copy(runId = run.runId, attempt = attempt, versionHash = versionHash),
            StepState.STEP_DONE,
            children,
        )
    }

    /** QUEUED steps whose work message is gone and whose completion is not waiting: sent again. */
    private fun resendLost(): Int {
        val queued = state.tx { stepsInState(StepState.STEP_QUEUED, MAX_RESEND) }
        if (queued.isEmpty()) return 0
        val onDone = state.queuedRunIds(Queues.DONE)
        var resent = 0
        for ((family, steps) in queued.groupBy { it.family }) {
            val onQueues = state.queuedRunIds(Queues.work(family)) + state.queuedRunIds(Queues.work(family, hi = true))
            for (s in steps.filter { it.runId != null && it.runId !in onQueues && it.runId !in onDone }) {
                state.tx {
                    step(s.stepId)?.takeIf { it.state == StepState.STEP_QUEUED }?.let {
                        lockPlan(it.planId)
                        dispatcher.dispatch(this, listOf(it.copy(state = StepState.STEP_READY)))
                    }
                }
                log.warn("{}: QUEUED with no work message and no completion — sent again", s.stepId)
                resent++
            }
        }
        return resent
    }

    private fun attemptOf(runId: String): Int = runId.substringAfterLast('/').toIntOrNull() ?: 1

    /** A step's scope tag (`doc`, `s<unit>`, `subj` — [Planner.stepId]'s last segment): one scope across generations. */
    private fun scopeOf(stepId: String): String = stepId.substringBefore('/').substringAfterLast('.')

    private fun generationOf(g: String): Long = Planner.generationNumber(g)

    private companion object {
        const val ACTIVE = "ACTIVE"
        const val SHADOW = "SHADOW"
        const val UNKNOWN_HASH = "unknown"
        const val RECOVERED = "recovered"
        const val DOCUMENT_KIND = "DOCUMENT"
        const val SECTION_KIND = "SECTION"
        const val MAX_RESEND = 10_000
        val ANSWERED =
            setOf(CompletionStatus.SUCCEEDED.name, CompletionStatus.ABSTAINED.name, CompletionStatus.REUSED.name)
    }
}
