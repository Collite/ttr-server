// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.automation.LedgerTestDb
import java.sql.SQLException

/** What the views of the ledger offer an operator. A column more is a decision, and is made here too. */
class OperatorsViewsSpec :
    StringSpec({
        LedgerTestDb.ready()
        val ds = LedgerTestDb.db.getDataSource()

        fun <T> connected(work: (java.sql.Statement) -> T): T =
            ds.connection.use { c ->
                c.autoCommit = true
                c.createStatement().use(work)
            }

        fun rows(query: String): List<List<String?>> =
            connected { s ->
                s.executeQuery(query).use { rs ->
                    buildList { while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getString(it) }) }
                }
            }

        val ofRun = "workflow dry_run slot"
        val offered =
            mapOf(
                "ops_runs" to
                    "id kind recipe program deployment status governance as_of started_at ended_at " +
                    "engine_instance_id business_key engine_task_id engine_deployment_id asserted_person " +
                    "person_verified client request_id content_hash request_key workflow_fp bundle_id " +
                    "service_version mode identity caller_principal caller_roles user_principal user_roles " +
                    "deadline origin callback_address callback_correlation cancel_requested_at cancel_by " +
                    "partial sealed_at failure_step failure_kind $ofRun",
                "ops_run_keys" to
                    "run_id field_name field_value kind status partial started_at sealed_at origin $ofRun",
                "ops_steps" to
                    "run_id step_path kind operation writes retryable state held_by attempt outcome effect why " +
                    "failure_kind failure_code started_at finished_at delivered_at run_kind origin request_key $ofRun",
                "ops_effects" to
                    "run_id step_path kind operation state held_by attempt effect why failure_kind failure_code " +
                    "started_at finished_at run_started_at run_kind origin request_key $ofRun",
                "ops_decisions" to
                    "run_id step_path candidate_hash ordinal candidate route because refused_reason run_kind " +
                    "started_at $ofRun",
                "ops_review_items" to
                    "id run_id step_path candidate_hash candidate route because rate drawn_at kept_until verdict " +
                    "reviewer reviewed_at recipe workflow",
                "ops_callbacks" to
                    "id run_id client format address correlation state attempts losses next_at last_error " +
                    "workflow sealed_at",
                "ops_admission_refusals" to "id refused_at client principal request_id workflow code request_key",
            ).mapValues { (_, columns) -> columns.split(' ').toSet() }

        "the views have the columns that are offered, and no other" {
            rows(
                "SELECT table_name, column_name FROM information_schema.columns " +
                    "WHERE table_schema = 'automation' AND table_name LIKE 'ops\\_%'",
            ).groupBy({ it[0]!! }, { it[1]!! }).mapValues { it.value.toSet() } shouldContainExactly offered
        }

        "nobody writes through a view, its owner included" {
            for (view in offered.keys) {
                withClue(view) {
                    shouldThrow<SQLException> { connected { it.execute("DELETE FROM automation.$view") } }
                        .sqlState shouldBe "55000"
                }
            }
        }

        "a login with the right to the views alone reads them, and none of the tables" {
            connected {
                it.execute(
                    "DO $$ BEGIN CREATE ROLE au_ops_reader; EXCEPTION WHEN duplicate_object THEN NULL; END $$",
                )
                it.execute("GRANT USAGE ON SCHEMA automation TO au_ops_reader")
                for (view in offered.keys) it.execute("GRANT SELECT ON automation.$view TO au_ops_reader")
            }

            fun asReader(relation: String) =
                connected {
                    it.execute("SET ROLE au_ops_reader")
                    try {
                        it.execute("SELECT * FROM automation.$relation LIMIT 1")
                    } finally {
                        it.execute("RESET ROLE")
                    }
                }
            for (view in offered.keys) withClue(view) { asReader(view) shouldBe true }
            for (table in listOf("runs", "effects", "verdict_rows", "review_items", "outbox", "admission_refusals")) {
                withClue(table) { shouldThrow<SQLException> { asReader(table) }.sqlState shouldBe "42501" }
            }
        }

        "a JSON text without the field gives a null, whatever its form, and a key that is no object has no fields" {
            fun run(
                id: String,
                key: String,
                result: String,
            ) = connected {
                it.execute(
                    "INSERT INTO automation.runs (id, recipe, status, kind, client, request_id, content_hash, key, " +
                        "workflow, deadline, sealed_at, result, callback_address) VALUES ('$id', 'w', 'failed', " +
                        "'workflow', 'views', '$id', 'h', '$key', 'views', now(), now(), '$result', " +
                        "'https://shop.example/done?token=secret')",
                )
            }

            fun step(
                run: String,
                path: String,
                detail: String?,
            ) = connected {
                it.execute(
                    "INSERT INTO automation.effects (run_id, step_path, kind, write, retryable, state, replica, " +
                        "effect, effect_detail) VALUES ('$run', '$path', 'call', true, false, 'not_confirmed', 'r', " +
                        "'done_not_confirmed', ${detail?.let { d -> "'$d'" }})",
                )
            }
            val (whole, bare, odd) =
                List(3) {
                    java.util.UUID
                        .randomUUID()
                        .toString()
                }
            val failed = """{"failure": {"step": "a", "kind": "step"}}"""
            run(whole, """{"order": "SO-1", "line": 2, "note": null}""", failed)
            run(bare, "{}", """{"failure": null}""")
            run(odd, "[1]", """["no object"]""")
            step(whole, "a", """{"why": "deadline", "more": 1}""")
            step(whole, "b", """{"more": 1}""")
            step(whole, "c", null)
            step(whole, "d", """"a text"""")

            val runs = "SELECT failure_step, failure_kind, callback_address FROM automation.ops_runs WHERE id = "
            val address = "https://shop.example/done"
            rows("$runs'$whole'") shouldBe listOf(listOf("a", "step", address))
            rows("$runs'$bare'") shouldBe listOf(listOf(null, null, address))
            rows("$runs'$odd'") shouldBe listOf(listOf(null, null, address))
            rows(
                "SELECT step_path, why FROM automation.ops_effects WHERE run_id = '$whole' ORDER BY step_path",
            ) shouldBe listOf(listOf("a", "deadline"), listOf("b", null), listOf("c", null), listOf("d", null))
            rows(
                "SELECT run_id, field_name, field_value FROM automation.ops_run_keys " +
                    "WHERE workflow = 'views' ORDER BY 2",
            ) shouldBe listOf(listOf(whole, "line", "2"), listOf(whole, "note", null), listOf(whole, "order", "SO-1"))
        }
    })
