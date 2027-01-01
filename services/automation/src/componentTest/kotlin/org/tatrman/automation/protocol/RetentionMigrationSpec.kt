// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.protocol

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.flywaydb.core.Flyway
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.text
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** A ledger with the runs of both generations, when a version that deletes protocols comes to it. */
class RetentionMigrationSpec :
    StringSpec({
        "from V35 every row stays as it was, and a week later the protocols that are over their time go" {
            LedgerTestDb.asSuperuser { it.execute("CREATE DATABASE retention_upgrade") }
            val source = LedgerTestDb.dataSource("retention_upgrade", "automation", "automation")

            fun migrateTo(version: String): Int =
                Flyway
                    .configure()
                    .dataSource(source)
                    .schemas("automation")
                    .target(version)
                    .load()
                    .migrate()
                    .migrationsExecuted
            migrateTo("35")

            fun execute(
                sql: String,
                vararg args: Any?,
            ) = source.readCommitted { it.exec(sql, *args) }

            val ended = Instant.parse("2026-03-10T12:34:56Z")
            val update = ended.plus(Duration.ofDays(100))

            /** Its protocol, and a row of a route as an earlier version kept them. */
            fun recipe(
                status: String,
                end: Instant?,
                history: String? = "available",
            ): UUID {
                val id = UUID.randomUUID()
                execute(
                    "INSERT INTO automation.runs (id, recipe, caller, status, kind, ended_at, route_history) " +
                        "VALUES (?, 'release_order', 'maya', ?, 'recipe', ?, ?)",
                    id,
                    status,
                    end?.atOffset(ZoneOffset.UTC),
                    history,
                )
                if (history == "available") {
                    execute("INSERT INTO automation.run_route_rows VALUES (?, 'hold_sales', 0, '{}')", id)
                }
                execute(ENTRY, id, "automation")
                return id
            }

            fun workflow(end: Instant?): UUID {
                val id = UUID.randomUUID()
                execute(
                    "INSERT INTO automation.runs (id, recipe, caller_principal, status, kind, client, request_id, " +
                        "content_hash, key, workflow, deadline, ended_at, sealed_at, result) " +
                        "SELECT ?, 'release', 'maya', CASE WHEN e.at IS NULL THEN 'running' ELSE 'closed' END, " +
                        "'workflow', 'shop', ?, 'h', '{\"order\": 1}', 'release', now(), e.at, e.at, " +
                        "CASE WHEN e.at IS NOT NULL THEN '{\"status\": \"done\"}'::jsonb END " +
                        "FROM (SELECT ?::timestamptz AS at) e",
                    id,
                    "$id",
                    end?.atOffset(ZoneOffset.UTC),
                )
                execute(
                    "INSERT INTO automation.effects (run_id, step_path, kind, write, retryable, state, outcome, " +
                        "effect, output, error, sends, replica) VALUES (?, 'release', 'call', true, true, " +
                        "'finished', 'ok', 'done_confirmed', '{\"rows\": 1}', 'the line was cut', " +
                        "'{\"neverLeft\": 1}', 'r0')",
                    id,
                )
                execute(ENTRY, id, "step")
                return id
            }

            /** The run of a golden case. */
            fun check(end: Instant): UUID {
                val id = UUID.randomUUID()
                execute(
                    "INSERT INTO automation.runs (id, recipe, caller_principal, status, kind, key, workflow, " +
                        "deadline, as_of, world, dry_run, ended_at, sealed_at, result) " +
                        "SELECT ?, 'release', 'maya', 'closed', 'check', '{\"order\": 1}'::jsonb, 'release', now(), " +
                        "e.at, 'check', true, e.at, e.at, '{\"status\": \"done\"}'::jsonb " +
                        "FROM (SELECT ?::timestamptz AS at) e",
                    id,
                    end.atOffset(ZoneOffset.UTC),
                )
                execute(ENTRY, id, "step")
                return id
            }

            val over =
                listOf(
                    recipe("closed", ended),
                    // An earlier version took the rows of its routes, and never its protocol.
                    recipe("failed", ended, "expired"),
                    recipe("abandoned", ended, null),
                    workflow(ended),
                    check(ended),
                )
            val stay =
                listOf(
                    recipe("waiting", null),
                    recipe("closed", update),
                    workflow(null),
                    workflow(update),
                    check(update),
                )

            fun ledger() = LedgerTestDb.everything(source) - "flyway_schema_history"
            val before =
                ledger().mapValues { (table, rows) ->
                    if (table == "runs") rows.map { JsonObject(it + ("protocol_deleted_at" to JsonNull)) } else rows
                }

            withClue("V36 alone") { migrateTo("36") shouldBe 1 }
            val updated = ledger()
            updated.getValue("protocol_retention").shouldBeEmpty()
            updated.compared() shouldBe before.compared()
            val indexes =
                source.readCommitted { c ->
                    c.query("SELECT indexname FROM pg_indexes WHERE schemaname = 'automation' AND tablename = 'runs'") {
                        it.getString(1)
                    }
                }
            ("runs_protocol_due" in indexes) shouldBe true
            withClue("nothing asks it any more") { ("runs_route_history_expiry" in indexes) shouldBe false }

            val clock = MutableClock(update)
            val retention = ProtocolRetention(source, clock, 30).also { it.begin() }
            retention.pass() shouldBe 0
            ledger().compared() shouldBe before.compared()

            clock.now = update.plus(ProtocolRetention.STANDS)
            LedgerTestDb.ranUntil(clock.now, source)
            retention.pass() shouldBe over.size
            val gone = over.toTypedArray()
            val rest = over.fold(before) { rows, run -> rows.withoutProtocolOf(run) }
            ledger().compared(*gone) shouldBe rest.compared(*gone)

            val runs = ledger().getValue("runs").associateBy { it.text("id") }

            fun histories(of: List<UUID>) = of.map { "${runs.getValue("$it").getValue("route_history")}" }
            withClue("a run that had no routes says nothing of them") {
                histories(over) shouldBe listOf("\"expired\"", "\"expired\"", "null", "null", "null")
            }
            histories(stay) shouldBe listOf("\"available\"", "\"available\"", "null", "null", "null")
        }
    }) {
    private companion object {
        const val ENTRY =
            "INSERT INTO automation.run_protocol (run, section, seq, payload) " +
                "VALUES (?, ?, 1, '{\"event\": \"opened\"}')"
    }
}
