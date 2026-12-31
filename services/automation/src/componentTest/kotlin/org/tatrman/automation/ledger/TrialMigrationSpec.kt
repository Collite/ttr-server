// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.withClue
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.flywaydb.core.Flyway
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.migrateLedger
import java.sql.Connection
import java.sql.SQLException

/** Runs that older versions left, of every kind and in every state, when the columns of a trial are added. */
class TrialMigrationSpec :
    StringSpec({
        fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

        fun Connection.runs(): Map<String, JsonObject> =
            createStatement().use { statement ->
                statement.executeQuery("SELECT recipe, to_jsonb(r)::text FROM automation.runs r").use {
                    buildMap {
                        while (it.next()) {
                            put(
                                it.getString(1),
                                Json.parseToJsonElement(it.getString(2)).jsonObject,
                            )
                        }
                    }
                }
            }

        val states = listOf("open", "running", "evaluated", "waiting", "closed", "failed", "abandoned")

        fun Connection.fill(engineKinds: List<String>) {
            for (kind in listOf("recipe", "query", "perform", "answer", "import")) {
                for (state in states) {
                    run(
                        "INSERT INTO automation.runs (id, recipe, caller, status, kind) " +
                            "VALUES (gen_random_uuid(), '$kind $state', 'maya', '$state', '$kind')",
                    )
                }
            }
            for (kind in engineKinds) {
                val ends =
                    mapOf(
                        "running" to "NULL, NULL, NULL",
                        "running cancelled" to "now(), NULL, NULL",
                        "closed" to "NULL, now(), '{}'",
                        "failed" to "now(), now(), '{}'",
                    )
                for ((state, end) in ends) {
                    val status = state.substringBefore(' ')
                    val raw = if (kind == "raw") ", raw_call" to ", '{}'" else "" to ""
                    run(
                        "INSERT INTO automation.runs (id, recipe, caller_principal, status, kind, client, " +
                            "request_id, content_hash, key, workflow, deadline, dry_run, callback_address, " +
                            "cancel_requested_at, sealed_at, result${raw.first}) " +
                            "VALUES (gen_random_uuid(), '$kind $state', 'maya', '$status', '$kind', 'shop', " +
                            "'$kind $state', 'h', '{}', 'w', now(), false, 'https://shop.example/done', $end${raw.second})",
                    )
                }
            }
        }

        for ((from, kinds) in listOf(20 to listOf("workflow"), 28 to listOf("workflow", "call", "raw"))) {
            "from V$from every run stays as it was, and none of them is a trial" {
                val name = "trial_upgrade_$from"
                LedgerTestDb.asSuperuser { it.execute("CREATE DATABASE $name") }
                val source = LedgerTestDb.dataSource(name, "automation", "automation")
                Flyway
                    .configure()
                    .dataSource(source)
                    .schemas("automation")
                    .target("$from")
                    .load()
                    .migrate()
                val before =
                    source.connection.use { c ->
                        c.fill(kinds)
                        c.runs()
                    }
                before.size shouldBe 35 + 4 * kinds.size
                migrateLedger(source) shouldBe 33 - from
                source.connection.use { c ->
                    val after = c.runs()
                    after.mapValues { (run, row) ->
                        JsonObject(row.filterKeys(before.getValue(run)::containsKey))
                    } shouldBe
                        before
                    // Nothing says as whom such a run calls: it is read from the run's bundle.
                    val added =
                        listOf(
                            "slot",
                            "slot_issuer",
                            "slot_subject",
                            "world",
                            "acts_as",
                            "credential",
                            "user_gates_writes",
                        )
                    after.values.flatMap { row -> added.map(row::get) }.toSet() shouldBe setOf(JsonNull)
                }
            }
        }

        "a trial is stored dry, without a callback, with its person and with where it calls, or not at all" {
            LedgerTestDb.asSuperuser { it.execute("CREATE DATABASE trial_rows") }
            val source = LedgerTestDb.dataSource("trial_rows", "automation", "automation")
            migrateLedger(source)
            source.connection.use { c ->
                c.fill(listOf("workflow"))
                val whole =
                    mapOf(
                        "slot" to "'model/maya/1'",
                        "slot_issuer" to "'https://realm.example'",
                        "slot_subject" to "'sub-maya'",
                        "world" to "'hero'",
                        "dry_run" to "true",
                        "callback_address" to "NULL",
                    )

                fun store(
                    columns: Map<String, String>,
                    run: String = "workflow running",
                ) = c.run(
                    "UPDATE automation.runs SET ${columns.entries.joinToString { "${it.key} = ${it.value}" }} " +
                        "WHERE recipe = '$run'",
                )
                for ((column, wrong) in listOf(
                    "slot" to "NULL",
                    "slot_issuer" to "NULL",
                    "slot_subject" to "NULL",
                    "world" to "NULL",
                    "dry_run" to "false",
                    "callback_address" to "'https://shop.example/done'",
                )) {
                    withClue(column) {
                        shouldThrow<SQLException> { store(whole + (column to wrong)) }.message shouldContain
                            if (column == "world") "runs_acts_as" else "runs_trial"
                    }
                }
                shouldThrow<SQLException> { store(whole, "query running") }.message shouldContain "runs_trial"
                store(whole)
                c.runs().getValue("workflow running")["slot"].toString() shouldBe "\"model/maya/1\""
            }
        }
    })
