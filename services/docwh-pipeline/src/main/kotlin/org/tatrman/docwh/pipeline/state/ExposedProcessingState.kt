// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.state

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.Usage
import org.tatrman.pgmq.Pgmq
import org.tatrman.pgmq.PgmqMessage
import org.tatrman.pgmq.QueueMetrics
import java.sql.Connection
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource

/**
 * [ProcessingState] on the `pipeline` DB: Exposed DSL for the rows, [Pgmq] on the transaction's own JDBC connection,
 * so a [StateTx.send] commits with the state write that announces it. [lockPlan] is `SELECT … FOR UPDATE`;
 * the barrier decrement is the guarded `UPDATE … WHERE remaining > 0` of the task list.
 */
class ExposedProcessingState(
    private val database: Database,
    dataSource: DataSource,
) : ProcessingState {
    private val pgmq = Pgmq(dataSource)

    // READ COMMITTED, pinned — [Tx.lockApprovals] needs every statement after the advisory
    // lock to see the commits made while it waited. Exposed adopts the pool's level otherwise (Hikari's
    // `transactionIsolation`, else the server's `default_transaction_isolation`): REPEATABLE READ would take the
    // snapshot at the lock itself, and two approvals over one document would both pass.
    override fun <T> tx(block: StateTx.() -> T): T =
        transaction(database, transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            val jdbc = TransactionManager.current().connection.connection as Connection
            Tx(jdbc, pgmq, Instant.now()).block()
        }

    override fun <T> readSnapshot(block: StateTx.() -> T): T =
        transaction(database, transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
            val jdbc = TransactionManager.current().connection.connection as Connection
            Tx(jdbc, pgmq, Instant.now()).block()
        }

    override fun read(
        queue: String,
        vtSeconds: Int,
        qty: Int,
    ): List<PgmqMessage> = pgmq.read(queue, vtSeconds, qty)

    override fun ensureQueues(queues: List<String>) {
        queues.forEach { pgmq.ensureQueue(it) }
    }

    override fun metrics(queue: String): QueueMetrics = pgmq.metrics(queue)

    override fun queuedRunIds(queue: String): Set<String> =
        transaction(database) {
            val jdbc = TransactionManager.current().connection.connection as Connection
            // a queue's table is pgmq.q_<name>; the name is an identifier (Queues.checked), never user input
            val sql = "SELECT message->>'runId' FROM pgmq.q_${org.tatrman.pgmq.Queues.checked(queue)}"
            jdbc.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    val out = mutableSetOf<String>()
                    while (rs.next()) rs.getString(1)?.let(out::add)
                    out
                }
            }
        }

    private class Tx(
        private val jdbc: Connection,
        private val pgmq: Pgmq,
        override val now: Instant,
    ) : StateTx {
        private val nowTz: OffsetDateTime get() = now.atOffset(ZoneOffset.UTC)

        override fun document(
            documentId: String,
            version: String,
        ): DocumentState? =
            Documents
                .selectAll()
                .where { (Documents.documentId eq documentId) and (Documents.version eq version) }
                .singleOrNull()
                ?.toDocument()

        override fun documents(): List<DocumentState> =
            Documents
                .selectAll()
                .orderBy(Documents.documentId to SortOrder.ASC, Documents.registeredAt to SortOrder.ASC)
                .map { it.toDocument() }

        override fun putDocument(d: DocumentState) {
            Documents.upsert {
                it[documentId] = d.documentId
                it[version] = d.version
                it[feed] = d.feed
                it[subjectId] = d.subjectId
                it[assetId] = d.assetId
                it[planId] = d.planId
                it[planHash] = d.planHash
                it[status] = d.status
                it[registeredAt] = d.registeredAt.atOffset(ZoneOffset.UTC)
            }
        }

        override fun plan(planId: String): PlanRow? =
            Plans
                .selectAll()
                .where { Plans.planId eq planId }
                .singleOrNull()
                ?.toPlan()

        override fun documentsOf(documentId: String): List<DocumentState> =
            Documents
                .selectAll()
                .where { Documents.documentId eq documentId }
                .orderBy(Documents.registeredAt to SortOrder.ASC)
                .map { it.toDocument() }

        override fun lockDocument(documentId: String) {
            jdbc.prepareStatement("SELECT version FROM documents WHERE document_id = ? FOR UPDATE").use { ps ->
                ps.setString(1, documentId)
                ps.executeQuery().use { while (it.next()) Unit }
            }
        }

        override fun documentWithdrawn(documentId: String): Boolean =
            jdbc.prepareStatement("SELECT status FROM documents WHERE document_id = ? FOR KEY SHARE").use { ps ->
                ps.setString(1, documentId)
                ps.executeQuery().use { rs ->
                    var withdrawn = false
                    while (rs.next()) if (rs.getString(1) == DocumentState.WITHDRAWN) withdrawn = true
                    withdrawn
                }
            }

        override fun inFlightRuns(documentId: String): List<String> =
            jdbc.prepareStatement(IN_FLIGHT_RUNS).use { ps ->
                ps.setString(1, documentId)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }

        override fun inFlightSubjectRuns(subjectIds: Collection<String>): List<String> =
            if (subjectIds.isEmpty()) {
                emptyList()
            } else {
                jdbc.prepareStatement(IN_FLIGHT_SUBJECT_RUNS).use { ps ->
                    ps.setString(1, PlanRow.KIND_SUBJECT)
                    ps.setArray(2, jdbc.createArrayOf("text", subjectIds.toTypedArray()))
                    ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                }
            }

        override fun lockPlan(planId: String): PlanRow? {
            jdbc.prepareStatement("SELECT plan_id FROM plans WHERE plan_id = ? FOR UPDATE").use { ps ->
                ps.setString(1, planId)
                ps.executeQuery().use { if (!it.next()) return null }
            }
            return plan(planId)
        }

        override fun putPlan(p: PlanRow) {
            Plans.upsert { it.write(p) }
        }

        override fun insertPlan(p: PlanRow): Boolean = Plans.insertIgnore { it.write(p) }.insertedCount > 0

        private fun UpdateBuilder<*>.write(p: PlanRow) {
            this[Plans.planId] = p.planId
            this[Plans.kind] = p.kind
            this[Plans.documentId] = p.documentId
            this[Plans.version] = p.version
            this[Plans.subjectId] = p.subjectId
            this[Plans.feed] = p.feed
            this[Plans.generation] = p.generation
            this[Plans.round] = p.round
            this[Plans.status] = p.status.name
            this[Plans.registryVersion] = p.registryVersion
            this[Plans.planHash] = p.planHash
            this[Plans.sourceId] = p.sourceId
            this[Plans.documentUnitId] = p.documentUnitId
            this[Plans.createdAt] = p.createdAt.atOffset(ZoneOffset.UTC)
            this[Plans.rerun] = p.rerun
        }

        override fun plansOfSubject(
            subjectId: String,
            generation: String,
            kind: String,
        ): List<PlanRow> =
            Plans
                .selectAll()
                .where { (Plans.subjectId eq subjectId) and (Plans.generation eq generation) and (Plans.kind eq kind) }
                .orderBy(Plans.createdAt to SortOrder.ASC, Plans.round to SortOrder.ASC, Plans.planId to SortOrder.ASC)
                .map { it.toPlan() }

        override fun subjectsWithPlans(
            generation: String,
            kind: String,
            atLeast: Int,
        ): List<String> =
            Plans
                .selectAll()
                .where { (Plans.generation eq generation) and (Plans.kind eq kind) }
                .map { it[Plans.subjectId] }
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()
                .filterValues { it >= atLeast }
                .keys
                .sorted()

        override fun step(stepId: String): StepRow? =
            Steps
                .selectAll()
                .where { Steps.stepId eq stepId }
                .singleOrNull()
                ?.toStep()

        override fun steps(planId: String): List<StepRow> =
            Steps
                .selectAll()
                .where { Steps.planId eq planId }
                .orderBy(Steps.stepId to SortOrder.ASC)
                .map { it.toStep() }

        override fun putStep(s: StepRow) {
            Steps.upsert {
                it[stepId] = s.stepId
                it[planId] = s.planId
                it[family] = s.family
                it[versionHash] = s.versionHash
                it[unitScope] = s.unitScope
                it[unitId] = s.unitId
                it[state] = s.state.name
                it[remaining] = s.remaining
                it[dependsOn] = s.dependsOn
                it[whenExpr] = s.whenExpr
                it[runId] = s.runId
                it[attempt] = s.attempt
                it[visibility] = s.visibility
                it[notBefore] = s.notBefore?.atOffset(ZoneOffset.UTC)
                it[error] = s.error
                it[updatedAt] = s.updatedAt.atOffset(ZoneOffset.UTC)
                it[reused] = s.reused
                it[errors] = s.errors
            }
        }

        override fun deleteStep(stepId: String) {
            Steps.deleteWhere { Steps.stepId eq stepId }
        }

        override fun decrement(stepId: String): Int? =
            jdbc
                .prepareStatement(
                    "UPDATE steps SET remaining = remaining - 1, updated_at = ? WHERE step_id = ? AND remaining > 0 RETURNING remaining",
                ).use { ps ->
                    ps.setObject(1, nowTz)
                    ps.setString(2, stepId)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else null }
                }

        override fun stepsInState(
            state: StepState,
            limit: Int,
        ): List<StepRow> =
            Steps
                .selectAll()
                .where { Steps.state eq state.name }
                .orderBy(Steps.updatedAt to SortOrder.ASC)
                .limit(limit)
                .map { it.toStep() }

        override fun dueSteps(
            at: Instant,
            limit: Int,
        ): List<StepRow> =
            Steps
                .selectAll()
                .where {
                    (Steps.state eq StepState.STEP_WAITING.name) and Steps.notBefore.isNotNull() and
                        (Steps.notBefore lessEq at.atOffset(ZoneOffset.UTC))
                }.orderBy(Steps.notBefore to SortOrder.ASC)
                .limit(limit)
                .map { it.toStep() }

        override fun applyOnce(runId: String): Boolean =
            AppliedCompletions.insertIgnore { it[AppliedCompletions.runId] = runId }.insertedCount > 0

        override fun run(runId: String): RunRow? =
            Runs
                .selectAll()
                .where { Runs.runId eq runId }
                .singleOrNull()
                ?.toRun()

        override fun putRun(r: RunRow) {
            Runs.upsert {
                it[runId] = r.runId
                it[stepId] = r.stepId
                it[planId] = r.planId
                it[family] = r.family
                it[versionHash] = r.versionHash
                it[documentId] = r.documentId
                it[visibility] = r.visibility
                it[status] = r.status?.name.orEmpty()
                it[worker] = r.worker
                it[startedAt] = r.startedAt.atOffset(ZoneOffset.UTC)
                it[finishedAt] = r.finishedAt?.atOffset(ZoneOffset.UTC)
                it[usage] = r.usage?.let { u -> DxJson.encodeToString(Usage.serializer(), u) }
                it[artefactRef] = r.artefactRef
                it[annotations] = r.annotations
                it[generation] = r.generation
                it[error] = r.error
                it[verdictIds] = r.verdictIds
                it[supersededBy] = r.supersededBy
            }
        }

        override fun runs(q: RunQuery): List<RunRow> =
            Runs
                .selectAll()
                .apply {
                    q.documentId?.let { andWhere { Runs.documentId eq it } }
                    q.stepId?.let { andWhere { Runs.stepId eq it } }
                    q.family?.let { andWhere { Runs.family eq it } }
                    q.visibility?.let { andWhere { Runs.visibility eq it } }
                    q.afterRunId?.let { andWhere { Runs.runId greater it } }
                }.orderBy(Runs.runId to SortOrder.ASC)
                .limit(q.limit)
                .map { it.toRun() }

        override fun putBundle(
            ref: String,
            planId: String,
            body: String,
        ) {
            Bundles.upsert {
                it[bundleRef] = ref
                it[Bundles.planId] = planId
                it[Bundles.body] = body
            }
        }

        override fun bundle(ref: String): String? =
            Bundles
                .selectAll()
                .where { Bundles.bundleRef eq ref }
                .singleOrNull()
                ?.get(Bundles.body)

        override fun bundleRefOf(planId: String): String? =
            Bundles
                .selectAll()
                .where { Bundles.planId eq planId }
                .orderBy(Bundles.bundleRef to SortOrder.ASC)
                .firstOrNull()
                ?.get(Bundles.bundleRef)

        override fun send(
            queue: String,
            json: String,
        ): Long = pgmq.send(queue, json, conn = jdbc)

        override fun delete(
            queue: String,
            msgId: Long,
        ): Boolean = pgmq.delete(queue, msgId, jdbc)

        override fun archive(
            queue: String,
            msgId: Long,
        ): Boolean = pgmq.archive(queue, msgId, jdbc)

        // a read of the message locks its row and moves `vt` on: this delete waits for it, checks `vt` again and keeps it
        override fun deleteUnheld(
            queue: String,
            runIds: Collection<String>,
        ): Map<String, Int> {
            if (runIds.isEmpty()) return emptyMap()
            // the queue's name is an identifier (Queues.checked), never user input
            val sql =
                "DELETE FROM pgmq.q_${org.tatrman.pgmq.Queues.checked(queue)} " +
                    "WHERE message->>'runId' = ANY(?) AND vt <= clock_timestamp() RETURNING message->>'runId', read_ct"
            return jdbc.prepareStatement(sql).use { ps ->
                ps.setArray(1, jdbc.createArrayOf("text", runIds.toTypedArray()))
                ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getInt(2)) } }
            }
        }

        override fun putChange(c: ChangeRow) {
            Changes.upsert {
                it[changeId] = c.changeId
                it[family] = c.family
                it[versionHash] = c.versionHash
                it[visibility] = c.visibility
                it[familiesTransitive] = c.familiesTransitive
                it[createdAt] = c.createdAt.atOffset(ZoneOffset.UTC)
                it[roots] = c.roots
            }
        }

        override fun change(changeId: String): ChangeRow? =
            Changes
                .selectAll()
                .where { Changes.changeId eq changeId }
                .singleOrNull()
                ?.let {
                    ChangeRow(
                        it[Changes.changeId],
                        it[Changes.family],
                        it[Changes.versionHash],
                        it[Changes.visibility],
                        it[Changes.familiesTransitive],
                        it[Changes.createdAt].toInstant(),
                        it[Changes.roots],
                    )
                }

        override fun putAffected(a: AffectedRow) {
            AffectedSets.upsert {
                it[changeId] = a.changeId
                it[family] = a.family
                it[versionHash] = a.versionHash
                it[documentId] = a.documentId
                it[version] = a.version
                it[planId] = a.planId
                it[state] = a.state
                it[subjectId] = a.subjectId
            }
        }

        override fun affected(changeId: String): List<AffectedRow> =
            AffectedSets
                .selectAll()
                .where { AffectedSets.changeId eq changeId }
                .orderBy(AffectedSets.documentId to SortOrder.ASC)
                .map { it.toAffected() }

        override fun affectedRow(
            changeId: String,
            documentId: String,
        ): AffectedRow? =
            AffectedSets
                .selectAll()
                .where { (AffectedSets.changeId eq changeId) and (AffectedSets.documentId eq documentId) }
                .singleOrNull()
                ?.toAffected()

        private fun ResultRow.toAffected() =
            AffectedRow(
                this[AffectedSets.changeId],
                this[AffectedSets.family],
                this[AffectedSets.versionHash],
                this[AffectedSets.documentId],
                this[AffectedSets.version],
                this[AffectedSets.planId],
                this[AffectedSets.state],
                this[AffectedSets.subjectId],
            )

        override fun putJob(j: JobRow) {
            Jobs.upsert {
                it[jobId] = j.jobId
                it[family] = j.family
                it[versionHash] = j.versionHash
                it[generation] = j.generation
                it[scope] = j.scopeJson
                it[documents] = j.documents
                it[done] = j.done
                it[costEstimate] = j.costEstimateUsd
                it[status] = j.status.name
                it[createdAt] = j.createdAt.atOffset(ZoneOffset.UTC)
                it[changeId] = j.changeId
                it[priority] = j.priority
                it[verdict] = j.verdict
                it[reportRef] = j.reportRef
                it[updatedAt] = j.updatedAt.atOffset(ZoneOffset.UTC)
                it[detail] = j.detail
            }
        }

        override fun job(jobId: String): JobRow? =
            Jobs
                .selectAll()
                .where { Jobs.jobId eq jobId }
                .singleOrNull()
                ?.toJob()

        override fun lockJob(jobId: String): JobRow? {
            jdbc.prepareStatement("SELECT job_id FROM reprocessing_jobs WHERE job_id = ? FOR UPDATE").use { ps ->
                ps.setString(1, jobId)
                ps.executeQuery().use { if (!it.next()) return null }
            }
            return job(jobId)
        }

        /** A transaction-scoped advisory lock on one key; at READ COMMITTED the statements after it see what it waited for. */
        override fun lockApprovals() {
            check(jdbc.transactionIsolation == Connection.TRANSACTION_READ_COMMITTED) {
                "the approvals lock needs READ COMMITTED, the transaction is ${jdbc.transactionIsolation}"
            }
            jdbc.prepareStatement("SELECT pg_advisory_xact_lock($APPROVAL_LOCK)").use { ps ->
                ps.executeQuery().use { it.next() }
            }
        }

        override fun jobs(
            limit: Int,
            before: JobRow?,
        ): List<JobRow> =
            Jobs
                .selectAll()
                .apply {
                    before?.let { cursor ->
                        val createdAt = cursor.createdAt.atOffset(ZoneOffset.UTC)
                        where {
                            (Jobs.createdAt less createdAt) or
                                ((Jobs.createdAt eq createdAt) and (Jobs.jobId less cursor.jobId))
                        }
                    }
                }.orderBy(Jobs.createdAt to SortOrder.DESC, Jobs.jobId to SortOrder.DESC)
                .limit(limit)
                .map { it.toJob() }

        override fun jobOfGeneration(generation: String): JobRow? =
            Jobs
                .selectAll()
                .where { Jobs.generation eq generation }
                .limit(1)
                .firstOrNull()
                ?.toJob()

        override fun nextGeneration(): String = "g" + nextval("generations")

        override fun nextJobId(): String = "job-" + nextval("jobs")

        override fun seedSequences(n: Long) {
            for (sequence in listOf("generations", "jobs")) {
                // the value nextval answered last (a sequence never called has answered nothing: last_value - 1)
                val current =
                    jdbc.prepareStatement("SELECT last_value, is_called FROM $sequence").use { ps ->
                        ps.executeQuery().use { rs ->
                            rs.next()
                            if (rs.getBoolean(2)) rs.getLong(1) else rs.getLong(1) - 1
                        }
                    }
                if (n > current) {
                    jdbc.prepareStatement("SELECT setval('$sequence', ?, true)").use { ps ->
                        ps.setLong(1, n)
                        ps.executeQuery().close()
                    }
                }
            }
        }

        private fun nextval(sequence: String): Long =
            jdbc.prepareStatement("SELECT nextval('$sequence')").use { ps ->
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }

        override fun putProcessorVersion(
            family: String,
            versionHash: String,
            json: String,
        ) {
            ProcessorVersions.insertIgnore {
                it[ProcessorVersions.family] = family
                it[ProcessorVersions.versionHash] = versionHash
                it[processor] = json
            }
        }

        override fun processorVersion(
            family: String,
            versionHash: String,
        ): String? =
            ProcessorVersions
                .selectAll()
                .where { (ProcessorVersions.family eq family) and (ProcessorVersions.versionHash eq versionHash) }
                .singleOrNull()
                ?.get(ProcessorVersions.processor)

        override fun putRegistryVersion(
            version: String,
            body: String,
        ) {
            RegistryVersions.insertIgnore {
                it[RegistryVersions.version] = version
                it[RegistryVersions.body] = body
            }
        }

        override fun registryVersion(version: String): String? =
            RegistryVersions
                .selectAll()
                .where { RegistryVersions.version eq version }
                .singleOrNull()
                ?.get(RegistryVersions.body)

        override fun putArtefact(
            runId: String,
            json: String,
        ) {
            RunArtefacts.insertIgnore {
                it[RunArtefacts.runId] = runId
                it[protocol] = json
                it[createdAt] = nowTz
            }
        }

        override fun artefact(runId: String): String? =
            RunArtefacts
                .selectAll()
                .where { RunArtefacts.runId eq runId }
                .singleOrNull()
                ?.get(RunArtefacts.protocol)

        override fun artefactsBefore(
            before: Instant,
            limit: Int,
        ): List<String> =
            RunArtefacts
                .select(RunArtefacts.runId)
                .where { RunArtefacts.createdAt less before.atOffset(ZoneOffset.UTC) }
                .orderBy(RunArtefacts.createdAt to SortOrder.ASC)
                .limit(limit)
                .map { it[RunArtefacts.runId] }

        override fun deleteArtefact(runId: String) {
            RunArtefacts.deleteWhere { RunArtefacts.runId eq runId }
        }

        private fun ResultRow.toDocument() =
            DocumentState(
                this[Documents.documentId],
                this[Documents.version],
                this[Documents.feed],
                this[Documents.subjectId],
                this[Documents.assetId],
                this[Documents.planId],
                this[Documents.planHash],
                this[Documents.status],
                this[Documents.registeredAt].toInstant(),
            )

        private fun ResultRow.toJob() =
            JobRow(
                jobId = this[Jobs.jobId],
                family = this[Jobs.family],
                versionHash = this[Jobs.versionHash],
                generation = this[Jobs.generation],
                scopeJson = this[Jobs.scope],
                documents = this[Jobs.documents],
                done = this[Jobs.done],
                costEstimateUsd = this[Jobs.costEstimate] ?: 0.0,
                status = JobStatus.valueOf(this[Jobs.status]),
                changeId = this[Jobs.changeId],
                priority = this[Jobs.priority],
                verdict = this[Jobs.verdict],
                reportRef = this[Jobs.reportRef],
                createdAt = this[Jobs.createdAt].toInstant(),
                updatedAt = this[Jobs.updatedAt].toInstant(),
                detail = this[Jobs.detail],
            )

        private fun ResultRow.toPlan() =
            PlanRow(
                planId = this[Plans.planId],
                kind = this[Plans.kind],
                documentId = this[Plans.documentId],
                version = this[Plans.version],
                subjectId = this[Plans.subjectId],
                feed = this[Plans.feed],
                generation = this[Plans.generation],
                round = this[Plans.round],
                status = PlanStatus.valueOf(this[Plans.status]),
                registryVersion = this[Plans.registryVersion],
                planHash = this[Plans.planHash],
                sourceId = this[Plans.sourceId],
                documentUnitId = this[Plans.documentUnitId],
                createdAt = this[Plans.createdAt].toInstant(),
                rerun = this[Plans.rerun],
            )

        private fun ResultRow.toStep() =
            StepRow(
                stepId = this[Steps.stepId],
                planId = this[Steps.planId],
                family = this[Steps.family],
                versionHash = this[Steps.versionHash],
                unitScope = this[Steps.unitScope],
                unitId = this[Steps.unitId],
                state = StepState.valueOf(this[Steps.state]),
                remaining = this[Steps.remaining],
                dependsOn = this[Steps.dependsOn],
                whenExpr = this[Steps.whenExpr],
                runId = this[Steps.runId],
                attempt = this[Steps.attempt],
                visibility = this[Steps.visibility],
                notBefore = this[Steps.notBefore]?.toInstant(),
                error = this[Steps.error],
                updatedAt = this[Steps.updatedAt].toInstant(),
                reused = this[Steps.reused],
                errors = this[Steps.errors],
            )

        private fun ResultRow.toRun() =
            RunRow(
                runId = this[Runs.runId],
                stepId = this[Runs.stepId],
                planId = this[Runs.planId],
                family = this[Runs.family],
                versionHash = this[Runs.versionHash],
                documentId = this[Runs.documentId],
                visibility = this[Runs.visibility],
                status = this[Runs.status].takeIf { it.isNotEmpty() }?.let { CompletionStatus.valueOf(it) },
                worker = this[Runs.worker],
                startedAt = this[Runs.startedAt].toInstant(),
                finishedAt = this[Runs.finishedAt]?.toInstant(),
                usage = this[Runs.usage]?.let { DxReadJson.decodeFromString(Usage.serializer(), it) },
                artefactRef = this[Runs.artefactRef],
                annotations = this[Runs.annotations],
                generation = this[Runs.generation],
                error = this[Runs.error],
                verdictIds = this[Runs.verdictIds],
                supersededBy = this[Runs.supersededBy],
            )
    }
}

/** The advisory-lock key of [StateTx.lockApprovals] (`docwhap` in ASCII) — one key for the whole database. */
private const val APPROVAL_LOCK = 0x646F6377686170L

/** A document's runs in flight: `status` is empty until the run's completion is recorded. */
private const val IN_FLIGHT_RUNS = "SELECT run_id FROM runs WHERE document_id = ? AND status = '' ORDER BY run_id"

/** The runs in flight of the subject plans of some subjects (every generation). */
private const val IN_FLIGHT_SUBJECT_RUNS =
    "SELECT r.run_id FROM runs r JOIN plans p ON p.plan_id = r.plan_id " +
        "WHERE p.kind = ? AND p.subject_id = ANY(?) AND r.status = '' ORDER BY r.run_id"
