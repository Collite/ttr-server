// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.apply.PreviewPlan
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.VerdictSummary
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val COMMIT_FAULT_LOCK = 42095

class TerminalCommitSpec :
    StringSpec({
        val startedAt = Instant.parse("2026-12-16T17:00:00Z")
        val clock = MutableClock(startedAt)
        val endings = ConcurrentLinkedQueue<TerminalRun>()
        val ledger = Ledger(Duration.ofMinutes(30), clock, terminalRun = { endings.add(it) })
        beforeEach {
            LedgerTestDb.reset()
            endings.clear()
            clock.now = startedAt
        }

        "a deferred constraint can reject a recipe close after DML without producing an observation" {
            val id = ledger.evaluatedDryRun()
            val before = ledger.readProtocol(id, "owner")
            clock.now = startedAt.plusMillis(1250)
            rejectedCommit({ ledger.closePreview(id, "owner") }) {
                ledger.readRunProgress(id, "owner").let {
                    it.status shouldBe "evaluated"
                    it.endedAt shouldBe null
                }
                ledger.readProtocol(id, "owner") shouldBe before
                endings.size shouldBe 0
            }
            ledger.closePreview(id, "owner").status shouldBe "closed"
            endings.toList() shouldBe
                listOf(TerminalRun("release_order", RUN_KIND_RECIPE, RunStatus.CLOSED, startedAt, clock.now))
            ledger.closePreview(id, "owner").status shouldBe "closed"
            endings.size shouldBe 1
        }

        "a deferred constraint rolls back ad hoc completion and an eligible retry observes the durable seal once" {
            val id = ledger.claimRun(RunOpen("statement", kind = RUN_KIND_QUERY, callerSubject = "owner")).runId
            val before = ledger.readProtocol(id, "owner")
            val entries = listOf(ProtocolSection.ISLANDS to buildJsonObject { put("answer", true) })
            clock.now = startedAt.plusMillis(250)
            rejectedCommit({ ledger.finishAdHocRun(id, entries) }) {
                ledger.readRunProgress(id, "owner").let {
                    it.status shouldBe "open"
                    it.endedAt shouldBe null
                }
                ledger.readProtocol(id, "owner") shouldBe before
                endings.size shouldBe 0
            }
            ledger.finishAdHocRun(id, entries)
            ledger.readRunProgress(id, "owner").status shouldBe "closed"
            ledger
                .readProtocol(id, "owner")
                .sections
                .getValue("automation")
                .single()
                .payload shouldBe
                buildJsonObject { put("sealed", true) }
            endings.toList() shouldBe
                listOf(TerminalRun("statement", RUN_KIND_QUERY, RunStatus.CLOSED, startedAt, clock.now))
            shouldThrow<IllegalRunTransition> { ledger.finishAdHocRun(id, entries) }
            endings.size shouldBe 1
        }

        "the observation uses the stored end timestamp at a database precision boundary" {
            val id = ledger.evaluatedDryRun()
            clock.now = startedAt.plusNanos(999_999)
            ledger.closePreview(id, "owner")
            val persisted = Instant.parse(ledger.readRunProgress(id, "owner").endedAt!!)
            endings.single().endedAt shouldBe persisted
        }

        "an observer failure after commit leaves the close result and replay intact" {
            val id = ledger.evaluatedDryRun()
            val seen = mutableListOf<String>()
            val throwing =
                Ledger(Duration.ofMinutes(30), clock, terminalRun = {
                    seen += ledger.readRunProgress(id, "owner").status
                    error("injected observation failure")
                })
            val result = throwing.closePreview(id, "owner")
            result.status shouldBe "closed"
            throwing.closePreview(id, "owner") shouldBe result
            seen shouldBe listOf("closed")
        }
    })

private fun Ledger.evaluatedDryRun(): UUID {
    val id = claimRun(RunOpen("release_order", callerSubject = "owner", dryRun = true)).runId
    completeEvaluation(
        id,
        EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()),
        PreviewPlan(UUID.randomUUID().toString(), id.toString(), emptyList(), emptyList()),
    )
    return id
}

/** At the deferred check the DML has run, but the row and its protocol remain invisible to another connection. */
private fun rejectedCommit(
    terminalWrite: () -> Unit,
    assertUnchanged: () -> Unit,
) {
    transaction {
        exec(
            """
            CREATE FUNCTION automation.test_reject_terminal_commit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM pg_advisory_xact_lock($COMMIT_FAULT_LOCK);
                RAISE EXCEPTION 'injected terminal commit refusal';
            END;
            $$
            """.trimIndent(),
        )
        exec(
            """
            CREATE CONSTRAINT TRIGGER test_reject_terminal_commit
            AFTER UPDATE ON automation.runs DEFERRABLE INITIALLY DEFERRED
            FOR EACH ROW WHEN (NEW.status IN ('closed', 'failed') AND OLD.status IS DISTINCT FROM NEW.status)
            EXECUTE FUNCTION automation.test_reject_terminal_commit()
            """.trimIndent(),
        )
    }

    val pool = Executors.newSingleThreadExecutor()
    try {
        LedgerTestDb.db.getDataSource().connection.use { control ->
            control.createStatement().use { it.execute("SELECT pg_advisory_lock($COMMIT_FAULT_LOCK)") }
            val write = pool.submit(terminalWrite)
            try {
                control.waitForDeferredCheck()
                assertUnchanged()
            } finally {
                control.createStatement().use { it.execute("SELECT pg_advisory_unlock($COMMIT_FAULT_LOCK)") }
            }
            val failure = shouldThrow<ExecutionException> { write.get(15, TimeUnit.SECONDS) }
            generateSequence(failure.cause) { it.cause }
                .filterIsInstance<SQLException>()
                .any { it.message.orEmpty().contains("injected terminal commit refusal") } shouldBe true
            assertUnchanged()
        }
    } finally {
        pool.shutdownNow()
        pool.awaitTermination(15, TimeUnit.SECONDS)
        transaction {
            exec("DROP TRIGGER test_reject_terminal_commit ON automation.runs")
            exec("DROP FUNCTION automation.test_reject_terminal_commit()")
        }
    }
}

private fun Connection.waitForDeferredCheck() {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    createStatement().use { statement ->
        while (System.nanoTime() < deadline) {
            val waiting =
                statement
                    .executeQuery(
                        "SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND objid = $COMMIT_FAULT_LOCK AND NOT granted",
                    ).use { it.next() }
            if (waiting) return
            Thread.sleep(10)
        }
    }
    error("the terminal write never entered the deferred constraint")
}
