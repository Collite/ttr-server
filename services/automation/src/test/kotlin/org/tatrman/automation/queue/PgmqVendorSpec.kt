// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.queue

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.security.MessageDigest

/**
 * D-130: pgmq is vendored UNCHANGED as a Flyway migration. The header records the upstream file's sha256; the
 * body below the header must still hash to it, so a hand edit — or a half-applied upgrade — fails here. Since D-142
 * (S3.2) V12 drops what V2/V3 installed; the files stay as applied history, so their checksums must not move.
 */
class PgmqVendorSpec :
    StringSpec({
        val migrations = File("src/main/resources/db/migration")
        val vendored = migrations.listFiles { f -> f.name.startsWith("V2__pgmq_") }!!.single()

        "the body below the header hashes to the sha256 the header records" {
            val text = vendored.readText()
            val recorded =
                Regex("""--\s+sha256:\s+([0-9a-f]{64})""")
                    .find(text)
                    ?.groupValues
                    ?.get(1)
                    .shouldNotBeNull()
            val body = text.substring(text.indexOf("\n\n") + 2)
            MessageDigest
                .getInstance("SHA-256")
                .digest(body.toByteArray())
                .joinToString("") { "%02x".format(it) } shouldBe recorded
        }

        "the version in the file name is the one the header names" {
            val version =
                vendored.name
                    .removePrefix("V2__pgmq_")
                    .removeSuffix(".sql")
                    .replace('_', '.')
            vendored.readText() shouldContain "pgmq $version — the SQL-only install"
            vendored.readText() shouldContain "/blob/v$version/"
        }

        "the license travels with it" {
            File("src/main/resources/db/LICENSE-pgmq").readText() shouldContain "The PostgreSQL License"
        }

        "the migrations are ordered through V37, the withdrawal of an approval" {
            migrations.list()!!.sortedBy { it.substringAfter("V").substringBefore("__").toInt() } shouldContainExactly
                listOf(
                    "V1__ledger.sql",
                    vendored.name,
                    "V3__queues.sql",
                    "V4__tasks_one_open_nulls.sql",
                    "V5__run_evaluations.sql",
                    "V6__verified_run_subject.sql",
                    "V7__staging_retention.sql",
                    "V8__batch_current_delete.sql",
                    "V9__approvals_toolchain.sql",
                    "V10__runs_mode.sql",
                    "V11__windows_engine_runs.sql",
                    "V12__d142_removals.sql",
                    "V13__batches_run.sql",
                    "V14__answer_runs.sql",
                    "V15__run_refusal_island.sql",
                    "V16__run_route_history.sql",
                    "V17__offline_run_imports.sql",
                    "V18__workflow_runs.sql",
                    "V19__workflow_engine.sql",
                    "V20__shared_bundles.sql",
                    "V21__admission.sql",
                    "V22__late_answers.sql",
                    "V23__switches.sql",
                    "V24__cancel_and_admission.sql",
                    "V25__failure_code.sql",
                    "V26__verdicts.sql",
                    "V27__run_user_groups.sql",
                    "V28__direct_calls.sql",
                    "V29__trial_runs.sql",
                    "V30__llm_call_approvals.sql",
                    "V31__outbox.sql",
                    "V32__instances.sql",
                    "V33__operators_views.sql",
                    "V34__review_items.sql",
                    "V35__checks.sql",
                    "V36__protocol_retention.sql",
                    "V37__approvals.sql",
                )
        }
    })
