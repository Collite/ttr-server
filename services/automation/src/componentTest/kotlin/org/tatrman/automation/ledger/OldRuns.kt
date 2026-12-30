// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.runner.DryRunAction
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.writer.ApplyRow
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** One row of `run_outputs`. */
data class RunOutput(
    val run: UUID,
    val island: String,
    val port: String,
    val rows: Long,
    val bytes: Long,
    val path: String?,
    val sha256: String?,
)

/** The rows and actions that an old recipe run proposed. */
internal class OldBatch(
    val rows: List<ApplyRow>,
    val actions: List<DryRunAction> = emptyList(),
    val id: UUID = UUID.randomUUID(),
)

/**
 * Recipe runs as older versions of the service left them. Their callers opened, evaluated and closed them, and nothing
 * makes such a run any more. A spec that needs one claims it with [Ledger.claimRun] and writes the rest of it here,
 * straight into the tables, in the form in which those versions stored it. Nothing here checks what the ledger checked.
 */
internal object OldRuns {
    /** Gives the run a status; a terminal one ends it at [at]. */
    fun move(
        run: UUID,
        to: RunStatus,
        at: Instant,
        error: JsonElement? = null,
    ) = transaction {
        Runs.update({ Runs.id eq run }) {
            it[status] = to.wire
            if (to.terminal) it[endedAt] = at.atOffset(ZoneOffset.UTC)
            if (error != null) it[Runs.error] = error
        }
        Unit
    }

    /** A failed run with its public [code]; [island] is where a guard refused it, for the versions that kept that. */
    fun fail(
        run: UUID,
        code: String,
        at: Instant,
        island: String? = null,
    ) = transaction {
        move(run, RunStatus.FAILED, at, buildJsonObject { put("code", code) })
        Runs.update({ Runs.id eq run }) { it[refusedIsland] = island }
        Unit
    }

    /** Appends one protocol entry to [section] and answers its number. */
    fun write(
        run: UUID,
        section: ProtocolSection,
        payload: JsonElement,
        at: Instant,
    ): Int =
        transaction {
            val last = RunProtocol.seq.max()
            val next =
                RunProtocol
                    .select(last)
                    .where { (RunProtocol.run eq run) and (RunProtocol.section eq section.wire) }
                    .single()[last]
                    .let { (it ?: 0) + 1 }
            RunProtocol.insert {
                it[RunProtocol.run] = run
                it[RunProtocol.section] = section.wire
                it[seq] = next
                it[RunProtocol.payload] = payload
                it[RunProtocol.at] = at.atOffset(ZoneOffset.UTC)
            }
            next
        }

    fun seal(
        run: UUID,
        at: Instant,
    ): Int = write(run, ProtocolSection.AUTOMATION, buildJsonObject { put("sealed", true) }, at)

    fun output(output: RunOutput) =
        transaction {
            RunOutputs.insert {
                it[run] = output.run
                it[island] = output.island
                it[port] = output.port
                it[rows] = output.rows
                it[bytes] = output.bytes
                it[path] = output.path
                it[sha256] = output.sha256
            }
            Unit
        }

    /** An evaluated run: its decision, the batch it proposed and, where a version kept them, the rows of its routes. */
    fun evaluated(
        run: UUID,
        result: EvaluationResult,
        at: Instant,
        batch: OldBatch? = null,
        routes: Map<String, List<JsonObject>>? = null,
    ) = transaction {
        batch?.let { store(run, it, at) }
        routes?.forEach { (name, rows) ->
            RunRouteRows.batchInsert(rows.withIndex(), shouldReturnGeneratedValues = false) { (ordinal, row) ->
                this[RunRouteRows.run] = run
                this[RunRouteRows.route] = name
                this[RunRouteRows.ordinal] = ordinal
                this[RunRouteRows.payload] = row.toString()
            }
        }
        write(run, ProtocolSection.DECISION, Json.encodeToJsonElement(result), at)
        Runs.update({ Runs.id eq run }) {
            it[status] = RunStatus.EVALUATED.wire
            if (routes != null) it[routeHistory] = "available"
        }
        Unit
    }

    private fun store(
        run: UUID,
        batch: OldBatch,
        at: Instant,
    ) {
        Batches.insert {
            it[id] = batch.id
            it[Batches.run] = run
            it[state] = "preview"
            it[rows] = batch.rows.size
        }
        BatchRows.batchInsert(batch.rows, shouldReturnGeneratedValues = false) { item ->
            this[BatchRows.batch] = batch.id
            this[BatchRows.seq] = item.seq
            this[BatchRows.entity] = item.entity
            this[BatchRows.op] = item.op
            this[BatchRows.key] = item.key
            this[BatchRows.row] = stored(item)
            this[BatchRows.groupKey] = item.group
            this[BatchRows.status] = "staged"
        }
        batch.actions.forEach { write(run, ProtocolSection.ACTIONS, stored(it), at) }
        val writes =
            buildJsonObject {
                put("batch", batch.id.toString())
                put("rows", batch.rows.size)
                putJsonObject("entities") {
                    batch.rows
                        .groupingBy { it.entity }
                        .eachCount()
                        .forEach { (entity, count) -> put(entity, count) }
                }
                put("state", "preview")
            }
        write(run, ProtocolSection.WRITES, writes, at)
        Runs.update({ Runs.id eq run }) { it[batchId] = batch.id }
    }

    /** What became of one row of a batch; [evidence] is stored beside the row's own fields. */
    fun outcome(
        batch: UUID,
        seq: Int,
        status: String,
        error: String? = null,
        evidence: Map<String, JsonElement> = emptyMap(),
    ) = transaction {
        val row = (BatchRows.batch eq batch) and (BatchRows.seq eq seq)
        val fields = BatchRows.selectAll().where { row }.single()[BatchRows.row] as JsonObject
        BatchRows.update({ row }) {
            it[BatchRows.status] = status
            it[BatchRows.error] = error
            it[BatchRows.row] = JsonObject(fields + evidence)
        }
        Unit
    }

    /** The run's close: the batch gets its [state], the protocol is sealed. A batch that is `held` keeps the run waiting. */
    fun close(
        run: UUID,
        state: String,
        at: Instant,
        writes: JsonObject = JsonObject(emptyMap()),
    ) = transaction {
        val row = Runs.selectAll().where { Runs.id eq run }.single()
        val batch = requireNotNull(row[Runs.batchId]) { "the run has no batch" }
        val waits = state == "held"
        Batches.update({ Batches.id eq batch }) {
            it[Batches.state] = state
            if (state == "committed") {
                it[committedBy] = row[Runs.runAs]
                it[committedAt] = at.atOffset(ZoneOffset.UTC)
            }
        }
        val closed =
            buildJsonObject {
                put("event", "closed")
                put("batch", batch.toString())
                put("state", state)
            }
        write(run, ProtocolSection.WRITES, JsonObject(closed + writes), at)
        val closure =
            buildJsonObject {
                put("event", "closed")
                put("status", "closed")
                put("dryRun", row[Runs.dryRun])
                put("batch", batch.toString())
            }
        write(run, ProtocolSection.AUTOMATION, closure, at)
        seal(run, at)
        move(run, if (waits) RunStatus.WAITING else RunStatus.CLOSED, at)
    }

    /** `batch_rows.row`: an insert's values, or the fields by name that another operation sets. */
    private fun stored(row: ApplyRow): JsonObject =
        row.row ?: buildJsonObject {
            row.set?.let { put("set", it) }
            row.attribute?.let { put("attribute", it) }
            if (row.from.isNotEmpty()) put("from", JsonArray(row.from.map(::JsonPrimitive)))
            row.to?.let { put("to", it) }
            row.history?.let { put("history", it) }
        }

    /** Built field by field, so that a number keeps its digits. */
    private fun stored(action: DryRunAction): JsonObject =
        buildJsonObject {
            put("key", action.key)
            put("route", action.route)
            put("action", action.action)
            put("sink", action.sink)
            put("arguments", action.arguments)
            put("batchRows", JsonArray(action.batchRows.map(::JsonPrimitive)))
            action.would?.let { put("would", it) }
            put("event", action.event)
            put("dryRun", action.dryRun)
        }
}

/** The run's row, as the ledger holds it. */
internal fun storedRun(run: UUID) = transaction { Runs.selectAll().where { Runs.id eq run }.single() }

internal fun runStatus(run: UUID): RunStatus = RunStatus.of(storedRun(run)[Runs.status])
