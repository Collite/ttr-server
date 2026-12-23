// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.state

import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.pgmq.PgmqMessage
import org.tatrman.pgmq.QueueMetrics
import org.tatrman.pgmq.Queues
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * [ProcessingState] in memory — the unit specs' state and queues. A [tx] works on a copy and swaps it in only when the
 * block returns, so a throw leaves nothing (the rollback the specs rely on). The queues keep pgmq's semantics: a read
 * hides a message for its vt and counts the read; a message not deleted comes back. One lock serializes everything,
 * which is stricter than the row locks of the deploy path. [clock] is the specs' lever on vt and debounce.
 */
class InMemoryProcessingState(
    private val clock: Clock = Clock.systemUTC(),
) : ProcessingState {
    private data class Msg(
        val id: Long,
        val readCount: Int,
        val enqueuedAt: Instant,
        val vt: Instant,
        val body: String,
    )

    private data class Data(
        val documents: Map<Pair<String, String>, DocumentState> = emptyMap(),
        val plans: Map<String, PlanRow> = emptyMap(),
        val steps: Map<String, StepRow> = emptyMap(),
        val runs: Map<String, RunRow> = emptyMap(),
        val applied: Set<String> = emptySet(),
        val bundles: Map<String, Pair<String, String>> = emptyMap(), // ref → (plan, body)
        val queues: Map<String, List<Msg>> = emptyMap(),
        val archived: Map<String, List<Msg>> = emptyMap(),
        val nextMsgId: Long = 1,
        val changes: Map<String, ChangeRow> = emptyMap(),
        val affected: Map<Pair<String, String>, AffectedRow> = emptyMap(),
        val jobs: Map<String, JobRow> = emptyMap(),
        val generations: Long = 0,
        val jobSeq: Long = 0,
        val processorVersions: Map<Pair<String, String>, String> = emptyMap(),
        val registryVersions: Map<String, String> = emptyMap(),
        val artefacts: Map<String, Pair<Instant, String>> = emptyMap(),
    )

    private var data = Data()
    private val lock = Any()

    /** Every message on [queue] now, visible or not (spec inspection). */
    fun messages(queue: String): List<String> = synchronized(lock) { data.queues[queue].orEmpty().map { it.body } }

    fun archived(queue: String): List<String> = synchronized(lock) { data.archived[queue].orEmpty().map { it.body } }

    override fun queuedRunIds(queue: String): Set<String> =
        messages(queue)
            .mapNotNull(::runIdOf)
            .toSet()

    private companion object {
        val RUN_ID = Regex(""""runId"\s*:\s*"([^"]+)"""")

        fun runIdOf(body: String): String? = RUN_ID.find(body)?.groupValues?.get(1)
    }

    override fun <T> tx(block: StateTx.() -> T): T =
        synchronized(lock) {
            val t = Tx(data, clock.instant())
            val result = t.block()
            data = t.d
            result
        }

    override fun read(
        queue: String,
        vtSeconds: Int,
        qty: Int,
    ): List<PgmqMessage> =
        synchronized(lock) {
            val now = clock.instant()
            val q = data.queues[Queues.checked(queue)].orEmpty()
            val picked =
                q
                    .filter {
                        !it.vt.isAfter(now)
                    }.take(qty)
                    .map { it.copy(readCount = it.readCount + 1, vt = now.plusSeconds(vtSeconds.toLong())) }
            val byId = picked.associateBy { it.id }
            data = data.copy(queues = data.queues + (queue to q.map { byId[it.id] ?: it }))
            picked.map {
                PgmqMessage(
                    it.id,
                    it.readCount,
                    it.enqueuedAt.atOffset(ZoneOffset.UTC),
                    it.vt.atOffset(ZoneOffset.UTC),
                    it.body,
                )
            }
        }

    override fun ensureQueues(queues: List<String>) {
        synchronized(lock) {
            val missing = queues.map(Queues::checked).filter { it !in data.queues }
            data = data.copy(queues = data.queues + missing.associateWith { emptyList() })
        }
    }

    override fun metrics(queue: String): QueueMetrics =
        synchronized(lock) {
            val now = clock.instant()
            val q = data.queues[queue].orEmpty()
            QueueMetrics(
                queueName = queue,
                queueLength = q.size.toLong(),
                visibleLength = q.count { !it.vt.isAfter(now) }.toLong(),
                totalMessages = q.size.toLong(),
                oldestMessageAgeSeconds =
                    q.minOfOrNull { it.enqueuedAt }?.let {
                        (now.epochSecond - it.epochSecond)
                            .toInt()
                    },
            )
        }

    private class Tx(
        var d: Data,
        override val now: Instant,
    ) : StateTx {
        override fun document(
            documentId: String,
            version: String,
        ): DocumentState? = d.documents[documentId to version]

        override fun putDocument(d: DocumentState) {
            this.d = this.d.copy(documents = this.d.documents + ((d.documentId to d.version) to d))
        }

        override fun documents(): List<DocumentState> =
            d.documents.values.sortedWith(compareBy({ it.documentId }, { it.registeredAt }))

        override fun plan(planId: String): PlanRow? = d.plans[planId]

        override fun lockPlan(planId: String): PlanRow? = d.plans[planId]

        override fun putPlan(p: PlanRow) {
            d = d.copy(plans = d.plans + (p.planId to p))
        }

        override fun insertPlan(p: PlanRow): Boolean {
            if (p.planId in d.plans) return false
            putPlan(p)
            return true
        }

        override fun plansOfSubject(
            subjectId: String,
            generation: String,
            kind: String,
        ): List<PlanRow> =
            d.plans.values
                .filter { it.subjectId == subjectId && it.generation == generation && it.kind == kind }
                .sortedWith(compareBy({ it.createdAt }, { it.round }, { it.planId }))

        override fun subjectsWithPlans(
            generation: String,
            kind: String,
            atLeast: Int,
        ): List<String> =
            d.plans.values
                .filter { it.generation == generation && it.kind == kind && it.subjectId.isNotEmpty() }
                .groupingBy { it.subjectId }
                .eachCount()
                .filterValues { it >= atLeast }
                .keys
                .sorted()

        override fun step(stepId: String): StepRow? = d.steps[stepId]

        override fun steps(planId: String): List<StepRow> = d.steps.values.filter { it.planId == planId }

        override fun putStep(s: StepRow) {
            d = d.copy(steps = d.steps + (s.stepId to s))
        }

        override fun deleteStep(stepId: String) {
            d = d.copy(steps = d.steps - stepId)
        }

        override fun decrement(stepId: String): Int? {
            val s = d.steps[stepId] ?: return null
            if (s.remaining <= 0) return null
            putStep(s.copy(remaining = s.remaining - 1, updatedAt = now))
            return s.remaining - 1
        }

        override fun stepsInState(
            state: StepState,
            limit: Int,
        ): List<StepRow> =
            d.steps.values
                .filter { it.state == state }
                .sortedBy { it.updatedAt }
                .take(limit)

        override fun dueSteps(
            at: Instant,
            limit: Int,
        ): List<StepRow> =
            d.steps.values
                .filter { it.state == StepState.STEP_WAITING && it.notBefore != null && !it.notBefore.isAfter(at) }
                .sortedBy { it.notBefore }
                .take(limit)

        override fun applyOnce(runId: String): Boolean {
            if (runId in d.applied) return false
            d = d.copy(applied = d.applied + runId)
            return true
        }

        override fun run(runId: String): RunRow? = d.runs[runId]

        override fun putRun(r: RunRow) {
            d = d.copy(runs = d.runs + (r.runId to r))
        }

        override fun runs(q: RunQuery): List<RunRow> =
            d.runs.values
                .filter { q.documentId == null || it.documentId == q.documentId }
                .filter { q.stepId == null || it.stepId == q.stepId }
                .filter { q.family == null || it.family == q.family }
                .filter { q.visibility == null || it.visibility == q.visibility }
                .filter { q.afterRunId == null || it.runId > q.afterRunId }
                .sortedBy { it.runId }
                .take(q.limit)

        override fun putBundle(
            ref: String,
            planId: String,
            body: String,
        ) {
            d = d.copy(bundles = d.bundles + (ref to (planId to body)))
        }

        override fun bundle(ref: String): String? = d.bundles[ref]?.second

        override fun bundleRefOf(planId: String): String? =
            d.bundles.entries
                .firstOrNull { it.value.first == planId }
                ?.key

        override fun send(
            queue: String,
            json: String,
        ): Long {
            val q = d.queues[Queues.checked(queue)] ?: error("queue $queue does not exist")
            val id = d.nextMsgId
            d = d.copy(queues = d.queues + (queue to q + Msg(id, 0, now, now, json)), nextMsgId = id + 1)
            return id
        }

        override fun delete(
            queue: String,
            msgId: Long,
        ): Boolean {
            val q = d.queues[queue].orEmpty()
            if (q.none { it.id == msgId }) return false
            d = d.copy(queues = d.queues + (queue to q.filter { it.id != msgId }))
            return true
        }

        override fun archive(
            queue: String,
            msgId: Long,
        ): Boolean {
            val q = d.queues[queue].orEmpty()
            val m = q.firstOrNull { it.id == msgId } ?: return false
            d =
                d.copy(
                    queues = d.queues + (queue to q.filter { it.id != msgId }),
                    archived = d.archived + (queue to d.archived[queue].orEmpty() + m),
                )
            return true
        }

        override fun deleteUnheld(
            queue: String,
            runIds: Collection<String>,
        ): Map<String, Int> {
            val q = d.queues[queue].orEmpty()
            val removed = q.filter { !it.vt.isAfter(now) && runIdOf(it.body) in runIds }
            d = d.copy(queues = d.queues + (queue to q - removed.toSet()))
            return removed.associate { runIdOf(it.body)!! to it.readCount }
        }

        override fun putChange(c: ChangeRow) {
            d = d.copy(changes = d.changes + (c.changeId to c))
        }

        override fun change(changeId: String): ChangeRow? = d.changes[changeId]

        override fun putAffected(a: AffectedRow) {
            d = d.copy(affected = d.affected + ((a.changeId to a.documentId) to a))
        }

        override fun affected(changeId: String): List<AffectedRow> =
            d.affected.values
                .filter { it.changeId == changeId }
                .sortedBy { it.documentId }

        override fun affectedRow(
            changeId: String,
            documentId: String,
        ): AffectedRow? = d.affected[changeId to documentId]

        override fun putJob(j: JobRow) {
            d = d.copy(jobs = d.jobs + (j.jobId to j))
        }

        override fun job(jobId: String): JobRow? = d.jobs[jobId]

        override fun lockJob(jobId: String): JobRow? = d.jobs[jobId]

        override fun lockApprovals() = Unit // every transaction holds the state's lock

        override fun jobs(
            limit: Int,
            before: JobRow?,
        ): List<JobRow> =
            d.jobs.values
                .filter {
                    before == null ||
                        it.createdAt < before.createdAt ||
                        (it.createdAt == before.createdAt && it.jobId < before.jobId)
                }.sortedWith(compareByDescending<JobRow> { it.createdAt }.thenByDescending { it.jobId })
                .take(limit)

        override fun jobOfGeneration(generation: String): JobRow? =
            d.jobs.values.firstOrNull { it.generation == generation }

        override fun nextGeneration(): String {
            d = d.copy(generations = d.generations + 1)
            return "g${d.generations}"
        }

        override fun nextJobId(): String {
            d = d.copy(jobSeq = d.jobSeq + 1)
            return "job-${d.jobSeq}"
        }

        override fun seedSequences(n: Long) {
            d = d.copy(generations = maxOf(d.generations, n), jobSeq = maxOf(d.jobSeq, n))
        }

        override fun putProcessorVersion(
            family: String,
            versionHash: String,
            json: String,
        ) {
            if ((family to versionHash) !in d.processorVersions) {
                d = d.copy(processorVersions = d.processorVersions + ((family to versionHash) to json))
            }
        }

        override fun processorVersion(
            family: String,
            versionHash: String,
        ): String? = d.processorVersions[family to versionHash]

        override fun putRegistryVersion(
            version: String,
            body: String,
        ) {
            if (version !in d.registryVersions) d = d.copy(registryVersions = d.registryVersions + (version to body))
        }

        override fun registryVersion(version: String): String? = d.registryVersions[version]

        override fun putArtefact(
            runId: String,
            json: String,
        ) {
            if (runId !in d.artefacts) d = d.copy(artefacts = d.artefacts + (runId to (now to json)))
        }

        override fun artefact(runId: String): String? = d.artefacts[runId]?.second

        override fun artefactsBefore(
            before: Instant,
            limit: Int,
        ): List<String> =
            d.artefacts.entries
                .filter { it.value.first.isBefore(before) }
                .sortedBy { it.value.first }
                .take(limit)
                .map { it.key }

        override fun deleteArtefact(runId: String) {
            d = d.copy(artefacts = d.artefacts - runId)
        }
    }
}
