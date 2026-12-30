// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.apply.PreviewPlan
import org.tatrman.automation.runner.DryRunAction
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.GuardResult
import org.tatrman.automation.runner.RouteSummary
import org.tatrman.automation.runner.VerdictSummary
import org.tatrman.automation.writer.ApplyRow
import org.tatrman.automation.writer.RowOutcome
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** [OldRuns] writes what the ledger itself writes for a recipe run, as long as the ledger still can. */
class OldRunsSpec :
    StringSpec({
        LedgerTestDb.ready()
        val at = Instant.parse("2026-11-11T10:00:00Z")
        val ledger = Ledger(Duration.ofMinutes(30), MutableClock(at))
        beforeEach { LedgerTestDb.reset() }

        val first = buildJsonObject { put("order_number", "4711") }
        val second = buildJsonObject { put("order_number", "4713") }
        val result =
            EvaluationResult(
                VerdictSummary(mapOf("release" to RouteSummary(1, "arrow:a"), "hold" to RouteSummary(1, "arrow:b")), 0),
                listOf(GuardResult("restricted-view", "orders", "passed")),
                "exclusive",
            )
        val routes = mapOf("release" to listOf(first), "hold" to listOf(second))

        fun rows(group: JsonObject?) =
            listOf(
                ApplyRow(1, "er.entity.order_verdict", "insert", first, row = JsonObject(first + ("note" to JsonNull))),
                ApplyRow(
                    2,
                    "er.entity.order",
                    "transition",
                    first,
                    attribute = "state",
                    from = listOf("placed"),
                    to = JsonPrimitive("released"),
                    history = true,
                ),
                ApplyRow(
                    3,
                    "er.entity.order",
                    "update",
                    second,
                    set = buildJsonObject { put("held_for", "Sales") },
                    group = group,
                ),
            )

        val actions =
            listOf(
                DryRunAction(first, "release", "release", "transition", first, listOf(2), "would release"),
                DryRunAction(second, "hold", "hold", "transition", second, listOf(3)),
            )

        fun claim(dry: Boolean) =
            ledger
                .claimRun(
                    RunOpen(
                        "release_order",
                        runAs = "decider",
                        callerSubject = "owner",
                        dryRun = dry,
                        openingProtocol = buildJsonObject { put("event", "opened") },
                    ),
                ).runId

        /** Every stored row of [run] as text, without the two ids. */
        fun stored(run: UUID): List<String> =
            transaction {
                val batch = storedRun(run)[Runs.batchId].toString()
                listOf(
                    "SELECT to_jsonb(t) FROM automation.runs t WHERE id = '$run'",
                    "SELECT to_jsonb(t) FROM automation.batches t WHERE run = '$run'",
                    "SELECT to_jsonb(t) FROM automation.batch_rows t WHERE batch = '$batch' ORDER BY seq",
                    "SELECT to_jsonb(t) FROM automation.run_route_rows t WHERE run = '$run' ORDER BY route, ordinal",
                    // The counts of a close's own entry are not compared: no read uses them.
                    "SELECT CASE WHEN section = 'writes' AND payload ->> 'event' = 'closed' " +
                        "THEN jsonb_build_object('batch', payload -> 'batch', 'state', payload -> 'state', 'seq', seq) " +
                        "ELSE to_jsonb(t) END FROM automation.run_protocol t WHERE run = '$run' ORDER BY section, seq",
                ).flatMap { sql ->
                    exec(sql) { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                        .orEmpty()
                        .also { it.shouldNotBeEmpty() }
                }.map { it.replace("$run", "RUN").replace(batch, "BATCH") }
            }

        "a closed preview, a committed run and a run that waits are stored alike by both" {
            for ((dry, group, state) in listOf(
                Triple(true, null, "preview"),
                Triple(false, null, "committed"),
                Triple(false, second, "held"),
            )) {
                val made = claim(dry)
                val plan = PreviewPlan(UUID.randomUUID().toString(), "$made", rows(group), actions)
                ledger.completeEvaluation(made, result, plan, routes)

                val written = claim(dry)
                val batch = OldBatch(rows(group), actions)
                OldRuns.evaluated(written, result, at, batch, routes)
                stored(written) shouldBe stored(made)

                if (dry) {
                    ledger.closePreview(made, "owner")
                } else {
                    val prior = buildJsonObject { put("state", "placed") }
                    val id = UUID.fromString(plan.batch)
                    ledger.recordApply(
                        id,
                        listOf(
                            RowOutcome(1, "applied"),
                            RowOutcome(2, "applied", prior = prior, history = "applied"),
                        ),
                    )
                    OldRuns.outcome(batch.id, 1, "applied")
                    OldRuns.outcome(
                        batch.id,
                        2,
                        "applied",
                        evidence = mapOf("prior" to prior, "history_outcome" to JsonPrimitive("applied")),
                    )
                    if (group == null) {
                        ledger.recordApply(id, listOf(RowOutcome(3, "failed", RowOutcome.STALE_STATE)))
                        OldRuns.outcome(batch.id, 3, "failed", "stale-state")
                    }
                    ledger.closeCommitted(made, "owner")
                }
                OldRuns.close(written, state, at)
                stored(written) shouldBe stored(made)
            }
        }
    })
