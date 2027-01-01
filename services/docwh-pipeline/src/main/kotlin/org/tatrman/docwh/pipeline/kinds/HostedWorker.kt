// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.artefacts.ArtefactOutputs
import org.tatrman.docwh.pipeline.artefacts.ArtefactParts
import org.tatrman.docwh.pipeline.artefacts.RunArtefact
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.dispatch.DEFAULT_MAX_DELIVERIES
import org.tatrman.docwh.pipeline.dispatch.isTransient
import org.tatrman.docwh.pipeline.errorNumber
import org.tatrman.docwh.pipeline.keptWords
import org.tatrman.docwh.pipeline.manifest.KindHosts
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.runs.JOB_ABORTED
import org.tatrman.docwh.pipeline.runs.abortedJobOf
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.Usage
import org.tatrman.dx.protocol.WorkItem
import org.tatrman.dx.protocol.unspecifiedFields
import org.tatrman.pgmq.PgmqMessage
import org.tatrman.pgmq.Queues

/**
 * A hosted kind's deterministic refusal of its input (a split that cannot parse the file, an embed whose vectors do
 * not have the corpus dimension): FAILED at once and **permanent** (`Completion.permanent`), so
 * the planner fails the step without spending its retries, as it does docproc's `KindRefused`. [slug] leads the error.
 */
open class KindRefusedException(
    val slug: String,
    message: String,
) : RuntimeException("$slug: $message")

/**
 * What a hosted kind answers: its completion, the state writes that must commit with it, and what its run artefact
 * adds to the header and the outputs ([RunArtefact], written in the same transaction).
 */
class HostedResult(
    val completion: Completion,
    val effects: StateTx.() -> Unit = {},
    val artefact: ArtefactParts = ArtefactParts(),
)

/** A kind docwh-pipeline runs itself (`host: pipeline`): `split`, `embed` and `compile`. */
fun interface HostedKind {
    fun run(
        item: WorkItem,
        def: ProcessorDef,
    ): HostedResult

    /** What [item]'s run has spent so far, for the completion of a run that failed; null = nothing known. */
    fun spent(item: WorkItem): Usage? = null
}

/** [SplitKind] as a [HostedKind]: the completion commits with the plan's tree ids and the staged bundle. */
fun SplitKind.hosted(): HostedKind =
    HostedKind { item, def ->
        val out = run(item, def)
        HostedResult(
            completion(item, out),
            effects = {
                val plan = lockPlan(item.planId) ?: error("plan ${item.planId} is gone")
                putPlan(plan.copy(sourceId = out.sourceId, documentUnitId = out.documentUnitId))
                out.bundle?.let { putBundle(SplitKind.bundleRef(item.planId), item.planId, SplitKind.bundleJson(it)) }
            },
            artefact = ArtefactParts(outputs = ArtefactOutputs(byType = mapOf("Section" to out.sectionUnitIds.size))),
        )
    }

/**
 * The in-process worker of docwh-pipeline's own kinds: it reads `work_<family>_hi` then
 * `work_<family>` for every `host: pipeline` family of the pack, as a docproc pool reads its queues, runs the
 * [kinds] by `kind`, and posts the [Completion] on `done` **in the transaction that deletes the work message** (and
 * writes the kind's effects), so there is one completion code path — [org.tatrman.docwh.pipeline.dispatch.CompletionConsumer].
 *
 * Two bounds, as docproc's runner: an **infrastructure** failure ([isTransient] — the warehouse
 * unreachable, a 5xx/401/429, the transport, PostgreSQL's operational failures) leaves the message for redelivery
 * after its vt while it was read at most [maxDeliveries] times (`docwh.pipeline.max-deliveries`, default 10), then
 * posts FAILED `deliveries exhausted: …`; a work item with an `*_UNSPECIFIED` field (a newer producer — another
 * pod may know it) is never run and bounded the same way. A **kind's own** failure (any other exception) is
 * redelivered while read at most `budget.retries + 1` times, then FAILED. A deterministic refusal is
 * FAILED at once, and so is a step whose job was aborted before it started (`job/aborted`, the kind never run): a
 * [KindRefusedException] is posted **permanent** (the step fails without a retry); a warehouse 400/404/409/422 is not, and the planner's retry rule decides. A kind
 * this release does not host yet answers FAILED `kind/not-in-this-release`. Posting the answer is bounded too
 *: a post whose transaction throws on every delivery is FAILED `post/unrecoverable` past
 * [maxDeliveries]. A body that is not a WorkItem is archived;
 * when its `runId` and `stepId` can still be read, a FAILED `workitem/undecodable` completion goes with it, so its
 * step does not sit QUEUED.
 */
class HostedWorker(
    private val state: ProcessingState,
    private val pack: Pack,
    private val kinds: Map<String, HostedKind>,
    private val maxDeliveries: Int = DEFAULT_MAX_DELIVERIES,
) {
    private val log = LoggerFactory.getLogger(HostedWorker::class.java)

    private val families: List<ProcessorDef> =
        pack.processors.values
            .filter { it.host == KindHosts.PIPELINE && it.role != "retired" }
            .sortedBy { it.family }

    /** The hosted families' queues (`work_<family>` + `_hi`), to create at boot beside the workers' ones. */
    fun queues(): List<String> = families.flatMap { listOf(Queues.work(it.family), Queues.work(it.family, hi = true)) }

    /** One pass over every hosted family; answers how many messages were handled. */
    fun pollOnce(qty: Int = 4): Int =
        families.sumOf { def ->
            val vt = (def.manifest.budget?.timeoutS ?: 30) + 30
            val hi = state.read(Queues.work(def.family, hi = true), vt, qty)
            val messages = hi.ifEmpty { state.read(Queues.work(def.family), vt, qty) }
            val queue = if (hi.isNotEmpty()) Queues.work(def.family, hi = true) else Queues.work(def.family)
            messages.forEach { handle(queue, it, def) }
            messages.size
        }

    fun start(scope: CoroutineScope): Job =
        scope.launch {
            while (isActive) {
                val n =
                    try {
                        pollOnce()
                    } catch (e: Exception) {
                        log.error("hosted worker pass failed: {}", e.message, e)
                        0
                    }
                if (n == 0) delay(IDLE_MS)
            }
        }

    private fun handle(
        queue: String,
        msg: PgmqMessage,
        def: ProcessorDef,
    ) {
        val item =
            try {
                DxReadJson.decodeFromString(WorkItem.serializer(), msg.body)
            } catch (e: SerializationException) {
                undecodable(queue, msg, e)
                return
            } catch (e: IllegalArgumentException) {
                undecodable(queue, msg, e)
                return
            }
        val retries = def.manifest.budget?.retries ?: 0
        val deliveriesExhausted = msg.readCount > maxDeliveries
        val unknown = unspecifiedFields(item)
        if (unknown.isNotEmpty()) {
            log.warn(
                "work item {} carries values this release does not know ({}): not run (read {} of {})",
                item.runId,
                unknown.joinToString(),
                msg.readCount,
                maxDeliveries,
            )
            if (deliveriesExhausted) {
                post(
                    queue,
                    msg,
                    failed(item, "workitem/unspecified: ${unknown.joinToString()}"),
                    item,
                    def,
                )
            }
            return
        }
        val kind = kinds[item.kind]
        val result =
            try {
                if (state.tx { plan(item.planId)?.let { abortedJobOf(it) } } != null) {
                    // read before the abort, not started: up to [pollOnce]'s qty messages are held at once
                    throw KindRefusedException(JOB_ABORTED, "not started")
                }
                kind?.run(item, def) ?: failed(item, "kind/not-in-this-release: ${item.kind}")
            } catch (e: KindRefusedException) {
                failed(item, e.message.orEmpty(), permanent = true)
            } catch (e: Exception) {
                when {
                    isTransient(e) && !deliveriesExhausted -> {
                        log.warn(
                            "{}: {} — left for redelivery (read {} of {})",
                            item.runId,
                            e.message,
                            msg.readCount,
                            maxDeliveries,
                        )
                        return
                    }
                    isTransient(e) -> failed(item, lastWords("deliveries exhausted", item, e))
                    e is StoreException -> failed(item, e.message.orEmpty()) // the warehouse's answer: final
                    msg.readCount <= retries + 1 -> {
                        log.warn("{}: {} — left for redelivery", item.runId, e.message, e)
                        return
                    }
                    else -> failed(item, lastWords(e.javaClass.simpleName, item, e))
                }
            }
        try {
            post(queue, msg, result, item, def)
        } catch (e: Exception) {
            unposted(queue, msg, item, e)
        }
    }

    /** The error [item]'s run keeps when its last delivery threw [e]: [what] and [keptWords], logged with [e]'s own. */
    private fun lastWords(
        what: String,
        item: WorkItem,
        e: Exception,
    ): String {
        val why = "$what: ${keptWords(e, errorNumber())}"
        log.error("{}: FAILED at its last delivery ({})", item.runId, why, e)
        return why
    }

    /**
     * Posting [item]'s answer threw (its effects, the send, the delete). Left for redelivery — the kind
     * runs again — while read at most [maxDeliveries] times; past that, FAILED `post/unrecoverable` and the message
     * archived in a fresh transaction, so a post that always throws is not redelivered (and re-run) for ever. Output the
     * kind already loaded stays the warehouse's: an operator's RetryStep supersedes it.
     */
    private fun unposted(
        queue: String,
        msg: PgmqMessage,
        item: WorkItem,
        e: Exception,
    ) {
        if (msg.readCount <= maxDeliveries) {
            log.warn(
                "{}: posting its answer failed — left for redelivery (read {} of {}): {}",
                item.runId,
                msg.readCount,
                maxDeliveries,
                e.message,
                e,
            )
            return
        }
        val why = "post/unrecoverable: ${e.javaClass.simpleName}: ${keptWords(e, errorNumber())}"
        log.error("{}: posting its answer failed {} times: FAILED ({})", item.runId, msg.readCount, why, e)
        runCatching {
            state.tx {
                send(Queues.DONE, DxJson.encodeToString(Completion.serializer(), failed(item, why).completion))
                archive(queue, msg.msgId)
            }
        }.onFailure { log.error("{}: the FAILED completion could not be posted either: {}", item.runId, it.message) }
    }

    /** A body that is not a WorkItem: archived, with a FAILED completion when its run and step can still be read. */
    private fun undecodable(
        queue: String,
        msg: PgmqMessage,
        e: Exception,
    ) {
        val why = "workitem/undecodable: ${e.message?.lineSequence()?.first()}"
        val ids =
            runCatching { Json.parseToJsonElement(msg.body).jsonObject }.getOrNull()?.let { o ->
                val runId = (o["runId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val stepId = (o["stepId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (runId.isNullOrEmpty() || stepId.isNullOrEmpty()) null else runId to stepId
            }
        log.warn("{} message {} is not a WorkItem ({}): archived, run {}", queue, msg.msgId, why, ids?.first)
        state.tx {
            ids?.let { (runId, stepId) ->
                val c = Completion(runId = runId, stepId = stepId, status = CompletionStatus.FAILED, error = why)
                send(Queues.DONE, DxJson.encodeToString(Completion.serializer(), c))
            }
            archive(queue, msg.msgId)
        }
    }

    /**
     * The completion posted, the work message deleted, the kind's effects and the run's artefact written — one
     * transaction (the artefact commits with the completion; a redelivered run keeps its first one).
     */
    private fun post(
        queue: String,
        msg: PgmqMessage,
        result: HostedResult,
        item: WorkItem,
        def: ProcessorDef,
    ) {
        val completion = result.completion.copy(artefactRef = RunArtefact.ref(item.runId))
        val artefact = RunArtefact.json(RunArtefact.build(item, def, completion, result.artefact))
        state.tx {
            result.effects(this)
            putArtefact(item.runId, artefact)
            send(Queues.DONE, DxJson.encodeToString(Completion.serializer(), completion))
            delete(queue, msg.msgId)
        }
    }

    private fun failed(
        item: WorkItem,
        error: String,
        permanent: Boolean = false,
    ) = HostedResult(
        Completion(
            runId = item.runId,
            stepId = item.stepId,
            status = CompletionStatus.FAILED,
            error = error,
            permanent = permanent,
            usage = kinds[item.kind]?.spent(item) ?: Usage(),
        ),
    )

    private companion object {
        const val IDLE_MS = 500L
    }
}
