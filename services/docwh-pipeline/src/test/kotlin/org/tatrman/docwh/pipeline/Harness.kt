// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.tatrman.docwh.pipeline.catalog.InMemoryAssetCatalog
import org.tatrman.docwh.pipeline.catalog.LineageRecorder
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.dispatch.CompletionConsumer
import org.tatrman.docwh.pipeline.dispatch.WarehouseReadiness
import org.tatrman.docwh.pipeline.dispatch.WorkItemDispatcher
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.kinds.HostedWorker
import org.tatrman.docwh.pipeline.kinds.SplitKind
import org.tatrman.docwh.pipeline.kinds.hosted
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.queue.PipelineMetrics
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.runs.RunLifecycle
import org.tatrman.docwh.pipeline.state.Recovery
import org.tatrman.docwh.pipeline.state.InMemoryProcessingState
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.WorkItem
import org.tatrman.pgmq.Queues
import java.time.Duration

/**
 * The processing loop in memory, end to end: RegisterAsset → the plan → the hosted `split` → `done` → the consumer →
 * the next work items. [work] is a docproc stand-in: it takes the visible work items of a family's queues, posts the
 * completion its answer builds, and records the run in the warehouse only as docproc does — when the run loaded
 * something (`runner.py`'s `if output:`, so a completion with `annotationIds`). [docproc] is that
 * answer: SUCCEEDED, with annotations, except for the kinds whose docproc kind loads none (`lemmatize` posts
 * `/load/lemmas`, `record-etl` writes the world). [shared] runs this pack over another harness's state, warehouse and
 * catalogue — a pack reload.
 */
class Harness(
    val pack: Pack = TestPack.pack,
    debounce: Duration = Duration.ofSeconds(30),
    registryReady: () -> Boolean = { true },
    /** What the warehouse holds — production's `warehouseReadiness` over real syncs, or [registryReady]'s types only. */
    warehouse: WarehouseReadiness = WarehouseReadiness(registryReady),
    extraKinds: Map<String, HostedKind>? = null,
    shared: Harness? = null,
    lostState: Boolean = false,
    /** False: a consumer without the warehouse, which retires nothing — a release from before earlier rounds were retired. */
    consumerRetires: Boolean = true,
) {
    val clock: TestClock = shared?.clock ?: TestClock()

    // lostState: the pipeline DB is gone — a fresh one, the warehouse and the catalogue kept
    val state: InMemoryProcessingState = shared?.state?.takeIf { !lostState } ?: InMemoryProcessingState(clock)
    val store: FakeStore = shared?.store ?: FakeStore()
    val stage: MemoryStage = shared?.stage ?: MemoryStage()
    val catalog: InMemoryAssetCatalog = shared?.catalog ?: InMemoryAssetCatalog()
    val meters = SimpleMeterRegistry()
    val metrics = PipelineMetrics(meters)
    val planner = Planner(pack, store, debounce)
    val dispatcher = WorkItemDispatcher(pack, planner, warehouse, metrics)
    val consumer =
        CompletionConsumer(
            state,
            pack,
            planner,
            dispatcher,
            metrics,
            lineage = LineageRecorder(state, catalog),
            store = store.takeIf { consumerRetires },
        )
    val hosted =
        HostedWorker(
            state,
            pack,
            mapOf("split" to SplitKind(catalog, stage, store).hosted()) +
                (
                    extraKinds ?: mapOf(
                        "embed" to HostedKind { item, _ -> HostedResult(recorded(item)) },
                        "compile" to HostedKind { item, _ -> HostedResult(recorded(item)) },
                    )
                ),
        )
    val lifecycle = RunLifecycle(pack, planner, dispatcher, state, store)
    val recovery = Recovery(pack, planner, dispatcher, state, store, catalog)
    val registration =
        RegisterAssetService(PackState.Loaded(pack), catalog, stage, state, planner, dispatcher, warehouse)

    // after registration: a property initializer reads only what is declared above it
    val operations = Operations(PackState.Loaded(pack), catalog, registration, state, lifecycle)

    init {
        state.ensureQueues((pack.feeds.values.flatMap { it.queues() } + hosted.queues() + Queues.DONE).distinct())
    }

    fun register(req: RegisterAssetRequest): Asset = registration.register(req)

    fun plan(planId: String): PlanRow = state.tx { plan(planId)!! }

    fun steps(planId: String): List<StepRow> = state.tx { steps(planId) }.sortedBy { it.stepId }

    fun step(
        planId: String,
        family: String,
        scope: String = StepRow.DOCUMENT,
    ): StepRow = state.tx { step(Planner.stepId(planId, family, scope))!! }

    /** Runs the hosted worker and the consumer until both find nothing. */
    fun drainHosted() {
        while (hosted.pollOnce() + consumer.pollOnce() > 0) Unit
    }

    /** The work items waiting on [family]'s queues, both lanes. */
    fun queued(family: String): List<WorkItem> =
        (state.messages(Queues.work(family, hi = true)) + state.messages(Queues.work(family))).map {
            DxReadJson.decodeFromString(WorkItem.serializer(), it)
        }

    /** docproc's part: answer every visible work item of [family] with [answer]; answers how many. */
    fun work(
        family: String,
        answer: (WorkItem) -> Completion = ::docproc,
    ): Int {
        var n = 0
        for (q in listOf(Queues.work(family, hi = true), Queues.work(family))) {
            for (m in state.read(q, 60, 100)) {
                val item = DxReadJson.decodeFromString(WorkItem.serializer(), m.body)
                val completion = answer(item)
                // the run recorded as docproc's load records it — only when it loaded something (a no-op when the
                // answer loaded its annotations itself)
                if (completion.annotationIds.isNotEmpty()) {
                    store.loadAnnotations(
                        item.runId,
                        item.visibility,
                        emptyList(),
                        item.generation.takeIf { it != "g0" },
                    )
                }
                state.tx {
                    send(Queues.DONE, DxJson.encodeToString(Completion.serializer(), completion))
                    delete(q, m.msgId)
                }
                n++
            }
        }
        return n
    }

    /** Posts a raw `done` body (a double post, a malformed message). */
    fun postDone(json: String) {
        state.tx { send(Queues.DONE, json) }
    }

    fun drain() {
        while (consumer.pollOnce() > 0) Unit
    }

    /**
     * Runs everything queued to the end: the hosted kinds, every docproc family answered with [answer], the consumer,
     * the tick (with the clock past any debounce) — until a pass finds nothing.
     */
    fun runToEnd(answer: (WorkItem) -> Completion = ::docproc) {
        val families =
            pack.processors.values
                .filter { it.host != "pipeline" }
                .map { it.family }
        repeat(MAX_PASSES) {
            var n = hosted.pollOnce() + consumer.pollOnce()
            families.forEach { n += work(it, answer) }
            n += consumer.pollOnce()
            clock.advance(60)
            dispatcher.tick(state)
            if (n == 0 &&
                families.none { queued(it).isNotEmpty() } &&
                hosted.queues().all { state.messages(it).isEmpty() } &&
                state.tx { stepsInState(org.tatrman.docwh.pipeline.v1.StepState.STEP_READY, 1) }.isEmpty()
            ) {
                return
            }
        }
        error("runToEnd: still busy after $MAX_PASSES passes")
    }

    /** docproc's SUCCEEDED answer for [item]'s family: no annotations from a kind that loads none (see the KDoc). */
    fun docproc(item: WorkItem): Completion {
        val kind = pack.processors[item.family]?.manifest?.kind
        return if (kind in NO_ANNOTATIONS) succeeded(item).copy(annotationIds = emptyList()) else succeeded(item)
    }

    /** A hosted stand-in's answer: the run recorded in the warehouse, then SUCCEEDED. */
    fun recorded(item: WorkItem): Completion {
        store.loadAnnotations(item.runId, item.visibility, emptyList(), item.generation.takeIf { it != "g0" })
        return succeeded(item)
    }

    companion object {
        private const val MAX_PASSES = 50

        /** The docproc kinds whose run loads no annotation (`lemmatize.py`, `record_etl.py`: an empty `KindResult`). */
        private val NO_ANNOTATIONS = setOf("lemmatize", Planner.RECORD_ETL_KIND)

        fun succeeded(item: WorkItem) =
            Completion(
                runId = item.runId,
                stepId = item.stepId,
                status = CompletionStatus.SUCCEEDED,
                annotationIds = listOf(1, 2),
            )
    }
}
