// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.RouteSummary
import org.tatrman.automation.runner.VerdictSummary
import java.time.Duration
import java.time.Instant

class RouteHistoryLedgerSpec :
    StringSpec({
        LedgerTestDb.ready()
        beforeEach { LedgerTestDb.reset() }

        "deleting a parent cascades to its stored keys" {
            val ledger = Ledger(Duration.ofMinutes(30))
            val run = ledger.claimRun(RunOpen("release_order")).runId
            val result = EvaluationResult(VerdictSummary(mapOf("hold" to RouteSummary(1, "ref")), 0), emptyList())
            OldRuns.evaluated(
                run,
                result,
                Instant.now(),
                OldBatch(emptyList()),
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
