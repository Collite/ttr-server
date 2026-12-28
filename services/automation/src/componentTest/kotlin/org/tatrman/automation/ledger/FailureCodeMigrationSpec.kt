// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.migrateLedger
import java.io.File
import java.sql.Connection

/** An error that an older version wrote has no code, and its text may name a host. */
class FailureCodeMigrationSpec :
    StringSpec({
        fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

        /** The code of each step, in the order of their names. */
        fun Connection.codes(): List<String?> =
            createStatement().use { statement ->
                statement.executeQuery("SELECT failure_code FROM automation.effects ORDER BY step_path").use {
                    buildList { while (it.next()) add(it.getString(1)) }
                }
            }

        "the errors of open runs get a general code; those of sealed runs, and a code that is there, stay" {
            LedgerTestDb.asSuperuser { it.execute("CREATE DATABASE failure_code_upgrade") }
            val source = LedgerTestDb.dataSource("failure_code_upgrade", "automation", "automation")
            Flyway
                .configure()
                .dataSource(source)
                .schemas("automation")
                .target("23")
                .load()
                .migrate()
            source.connection.use { c ->
                for ((run, sealed) in listOf("open" to "NULL, NULL", "sealed" to "now(), '{}'")) {
                    c.run(
                        """
                        INSERT INTO automation.runs (id, recipe, caller, status, kind, client, request_id,
                            content_hash, key, workflow, deadline, sealed_at, result)
                        VALUES (gen_random_uuid(), 'w', 'maya', 'running', 'workflow', 'shop', '$run',
                            'h', '{}', 'w', now(), $sealed)
                        """,
                    )
                    for ((step, error) in listOf("a" to "'db1.internal is away'", "b" to "NULL")) {
                        c.run(
                            """
                            INSERT INTO automation.effects (run_id, step_path, kind, write, retryable, state, replica,
                                error)
                            SELECT id, '$run-$step', 'call', false, true, 'started', 'r0', $error
                            FROM automation.runs WHERE request_id = '$run'
                            """,
                        )
                    }
                }
            }
            migrateLedger(source)
            source.connection.use { c ->
                c.codes() shouldBe listOf("step-broken", null, null, null)
                c.run("UPDATE automation.effects SET failure_code = 'UNAVAILABLE' WHERE step_path = 'open-a'")
                val migration = File("src/main/resources/db/migration/V25__failure_code.sql").readText()
                c.run(
                    "UPDATE automation.effects" +
                        migration.substringAfter("UPDATE automation.effects").substringBefore(";"),
                )
                c.codes() shouldBe listOf("UNAVAILABLE", null, null, null)
            }
        }
    })
