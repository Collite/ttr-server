// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.dx.protocol.Completion

/**
 * Lineage v2's writer: after the consumer's transaction applied a completion, the
 * durable catalogue learns the run — under its document's asset, or under every member's asset for a subject run —
 * with the step and generation it answered, the version hash and visibility it ran with (what R-1b recovery rebuilds
 * steps from), its annotation ids, a split's
 * unit ids (the document unit and its sections) and a `record-etl` run's world rows (its artefact's
 * `outputs.recordRows`, docproc's RecordRowRefs). Every write is insert-only; a failure is logged, never thrown: the
 * catalogue is a second database, and a missing lineage row costs a recovery re-run at worst, not a stuck plan.
 */
class LineageRecorder(
    private val state: ProcessingState,
    private val catalog: AssetCatalog,
) {
    private val log = LoggerFactory.getLogger(LineageRecorder::class.java)

    fun record(c: Completion) {
        try {
            val facts =
                state.tx {
                    val run = run(c.runId) ?: return@tx null
                    val plan = plan(run.planId) ?: return@tx null
                    val members = if (plan.kind == PlanRow.KIND_SUBJECT) Planner.membersOf(this, plan) else listOf(plan)
                    val assets = members.mapNotNull { m -> document(m.documentId, m.version)?.assetId }
                    Facts(run, plan, assets, artefact(c.runId))
                } ?: return
            val run =
                LineageRun(
                    c.runId,
                    facts.run.stepId,
                    facts.run.family,
                    facts.run.generation,
                    c.status.name,
                    facts.run.versionHash,
                    facts.run.visibility,
                )
            val rows = recordRows(facts.artefact)
            for (asset in facts.assets) {
                catalog.recordRun(asset, run)
                if (c.annotationIds.isNotEmpty()) catalog.recordAnnotations(asset, c.runId, c.annotationIds)
                if (c.childUnitIds.isNotEmpty()) {
                    catalog.recordUnits(asset, listOfNotNull(facts.plan.documentUnitId) + c.childUnitIds)
                }
                if (rows.isNotEmpty()) catalog.recordRows(asset, rows)
            }
        } catch (e: Exception) {
            log.error("lineage of {} not recorded: {}", c.runId, e.message, e)
        }
    }

    private class Facts(
        val run: RunRow,
        val plan: PlanRow,
        val assets: List<String>,
        val artefact: String?,
    )

    /** `outputs.recordRows` of a run's artefact (docproc's `record-etl`), when it has one. */
    private fun recordRows(artefact: String?): List<RecordRowRef> {
        if (artefact == null || !artefact.contains("recordRows")) return emptyList()
        return runCatching {
            val turns = Json.parseToJsonElement(artefact).jsonObject["turns"] as? JsonArray ?: return emptyList()
            turns
                .flatMap { (it.jsonObject["sections"] as? JsonArray).orEmpty() }
                .mapNotNull { (it.jsonObject["outputs"] as? JsonObject)?.get("recordRows") as? JsonArray }
                .flatten()
                .map { r ->
                    val o = r.jsonObject

                    fun s(k: String) = (o[k] as? JsonPrimitive)?.content.orEmpty()
                    RecordRowRef(s("entity"), s("rowId"), s("consolidationRun"))
                }
        }.getOrElse {
            log.warn("a record-etl artefact's rows could not be read: {}", it.message)
            emptyList()
        }
    }
}
