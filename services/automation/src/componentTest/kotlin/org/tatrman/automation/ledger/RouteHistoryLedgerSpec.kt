// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.apply.PreviewPlan
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.RouteSummary
import org.tatrman.automation.runner.VerdictSummary
import java.time.Duration
import java.util.UUID

class RouteHistoryLedgerSpec :
    StringSpec({
        LedgerTestDb.ready()
        beforeEach { LedgerTestDb.reset() }

        "interrupting the decision transaction leaves no route rows or preview and an identical retry is immutable" {
            val budget = Duration.ofMinutes(30)
            val ledger = Ledger(budget)
            val subject = "owner"
            val run = ledger.claimRun(RunOpen("release_order", callerSubject = subject, dryRun = true)).runId
            ledger.startEvaluation(run)
            val result =
                EvaluationResult(
                    VerdictSummary(
                        mapOf(
                            "hold" to RouteSummary(2, "ref"),
                            "empty" to RouteSummary(0, "ref"),
                        ),
                        0,
                    ),
                    emptyList(),
                )
            val preview = PreviewPlan(UUID.randomUUID().toString(), run.toString(), emptyList(), emptyList())
            val keys = listOf("002", "001").map { key -> buildJsonObject { put("order_number", key) } }
            val rows = mapOf("hold" to keys, "empty" to emptyList())
            // Reject the final status update after the preview, projection and decision inserts have run.
            transaction {
                exec(
                    "ALTER TABLE automation.runs ADD CONSTRAINT test_route_interrupt CHECK (route_history IS NULL)",
                )
            }
            try {
                shouldThrow<ExposedSQLException> { ledger.completeEvaluation(run, result, preview, rows) }
                ledger.findRun(run)!!.status shouldBe RunStatus.RUNNING
                ledger.readRunProgress(run, subject).verdict shouldBe null
                transaction {
                    RunRouteRows.selectAll().count() shouldBe 0L
                    Batches.selectAll().count() shouldBe 0L
                    Runs.selectAll().single()[Runs.routeHistory] shouldBe null
                }
                shouldThrow<IllegalRunTransition> { ledger.closePreview(run, subject) }
            } finally {
                transaction { exec("ALTER TABLE automation.runs DROP CONSTRAINT test_route_interrupt") }
            }

            val restarted = Ledger(budget)
            restarted.completeEvaluation(run, result, preview, rows)
            restarted.completeEvaluation(run, result, preview, rows)
            shouldThrow<IllegalStateException> {
                restarted.completeEvaluation(run, result, preview, rows + ("hold" to keys.reversed()))
            }
            restarted.closePreview(run, subject).status shouldBe RunStatus.CLOSED.wire
            transaction {
                Runs.selectAll().single()[Runs.routeHistory] shouldBe "available"
                RunRouteRows
                    .selectAll()
                    .toList()
                    .sortedBy { it[RunRouteRows.ordinal] }
                    .map { it[RunRouteRows.payload] } shouldBe
                    keys.map { it.toString() }
            }
        }

        "deleting a parent cascades to its stored keys" {
            val ledger = Ledger(Duration.ofMinutes(30))
            val run = ledger.claimRun(RunOpen("release_order")).runId
            val result = EvaluationResult(VerdictSummary(mapOf("hold" to RouteSummary(1, "ref")), 0), emptyList())
            val preview = PreviewPlan(UUID.randomUUID().toString(), run.toString(), emptyList(), emptyList())
            ledger.completeEvaluation(
                run,
                result,
                preview,
                mapOf("hold" to listOf(buildJsonObject { put("order_number", "fixture") })),
            )
            transaction {
                RunRouteRows.selectAll().count() shouldBe 1L
                exec("SET LOCAL automation.retention = 'on'")
                exec("DELETE FROM automation.run_protocol WHERE run = '$run'")
                exec("UPDATE automation.runs SET batch_id = NULL WHERE id = '$run'")
                exec("DELETE FROM automation.batches WHERE run = '$run'")
                exec("DELETE FROM automation.runs WHERE id = '$run'")
                RunRouteRows.selectAll().count() shouldBe 0L
            }
        }
    })
