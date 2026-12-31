// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.ledger.*
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.tatrman.automation.writer.ApplyRow

class DryRunLedgerSpec :
    StringSpec({
        LedgerTestDb.ready()
        val now = Instant.parse("2026-10-23T12:00:00Z")
        val clock = MutableClock(now)
        val ledger = Ledger(Duration.ofMinutes(30), clock)
        val result = EvaluationResult(VerdictSummary(mapOf("hold" to RouteSummary(1, "arrow:held")), 0), emptyList())
        beforeEach {
            LedgerTestDb.reset()
            clock.now = now
        }

        fun open(subject: String? = "subject-1") =
            ledger
                .claimRun(
                    RunOpen(
                        "release_order",
                        dryRun = true,
                        callerSubject = subject,
                        openingProtocol = buildJsonObject { put("event", "opened") },
                    ),
                ).runId

        fun plan(id: UUID): OldBatch {
            val key = buildJsonObject { put("order_number", 4711) }
            return OldBatch(
                listOf(
                    ApplyRow(
                        1,
                        "er.entity.release_order_verdict",
                        "insert",
                        key,
                        row =
                            buildJsonObject {
                                put("run", id.toString())
                                put("order_number", 4711)
                                put("reason", "from SQL")
                                put("optional", JsonNull)
                                put(
                                    "amount",
                                    Json.parseToJsonElement("12345678901234567890.123456789"),
                                )
                            },
                    ),
                    ApplyRow(2, "er.entity.order", "update", key, set = buildJsonObject { put("held_for", "Sales") }),
                    ApplyRow(
                        3,
                        "er.entity.order",
                        "transition",
                        key,
                        attribute = "state",
                        from = listOf("placed"),
                        to = JsonPrimitive("held"),
                        history = true,
                    ),
                ),
                listOf(
                    DryRunAction(
                        key,
                        "hold",
                        "hold",
                        "transition",
                        buildJsonObject {
                            put("department", "Sales")
                        },
                        listOf(2, 3),
                        "would hold order 4711 for Sales",
                    ),
                    DryRunAction(
                        key,
                        "hold",
                        "notify",
                        "deliver",
                        buildJsonObject {
                            put("who", "role.sales")
                        },
                        emptyList(),
                        "would notify Sales",
                    ),
                ),
            )
        }

        "a stored batch reads back with its actions and write evidence, also long after the run" {
            val id = open()
            val preview = plan(id)
            OldRuns.evaluated(id, result, now, preview)
            val batch = ledger.readRunBatch(id, "subject-1")
            batch.copy(statuses = emptyList()) shouldBe
                RunBatchPlan(preview.id.toString(), id.toString(), preview.rows, "preview")
            batch.statuses.map { it.status }.toSet() shouldBe setOf("staged")
            Json.encodeToString(batch).contains("\"amount\":12345678901234567890.123456789") shouldBe true
            transaction {
                exec("SELECT row->>'amount' FROM automation.batch_rows WHERE seq = 1") { rs ->
                    rs.next()
                    rs.getString(1)
                } shouldBe "12345678901234567890.123456789"
            }
            val progress = ledger.readRunProgress(id, "subject-1")
            progress.status shouldBe "evaluated"
            progress.batch shouldBe RunBatch(preview.id.toString(), "preview", 3)
            progress.actions shouldBe preview.actions
            val document = ledger.readProtocol(id, "subject-1")
            document.sections.getValue("actions").map { it.seq } shouldBe listOf(1, 2)
            document.sections
                .getValue("writes")
                .single()
                .payload shouldBe
                buildJsonObject {
                    put("batch", preview.id.toString())
                    put("rows", 3)
                    putJsonObject("entities") {
                        put("er.entity.release_order_verdict", 1)
                        put("er.entity.order", 2)
                    }
                    put("state", "preview")
                }
            transaction { BatchRows.selectAll().forEach { it[BatchRows.status] shouldBe "staged" } }
            OldRuns.seal(id, now)
            clock.now = now.plusSeconds(90000)
            Ledger(Duration.ofSeconds(1), clock).readRunBatch(id, "subject-1") shouldBe batch
            ledger.readRunProgress(id, "subject-1").actions shouldBe preview.actions
        }

        "deferred calls and relative durations survive JSONB, sealing and a new ledger reader" {
            val id = open()
            val intent =
                buildJsonObject {
                    put("action", "start")
                    put(
                        "arguments",
                        buildJsonObject {
                            put("process", "purchasing")
                            put("revision", 9007199254740993L)
                        },
                    )
                    put("deferred", true)
                }
            val duration =
                buildJsonObject {
                    put("amount", 9007199254740993L)
                    put("unit", "working_days")
                }
            val preview =
                plan(id).let { base ->
                    OldBatch(
                        base.rows,
                        actions =
                            listOf(
                                base.actions.first().copy(
                                    action = "ask",
                                    sink = "task",
                                    batchRows = emptyList(),
                                    arguments =
                                        buildJsonObject {
                                            put("action", intent)
                                            put("due", duration)
                                        },
                                    would = "would ask for purchasing",
                                ),
                            ),
                    )
                }
            OldRuns.evaluated(id, result, now, preview)
            ledger.readRunProgress(id, "subject-1").actions shouldBe preview.actions
            OldRuns.seal(id, now)
            clock.now = now.plusSeconds(90000)
            val reloaded = Ledger(Duration.ofSeconds(1), clock).readRunProgress(id, "subject-1").actions.single()
            reloaded.arguments["action"] shouldBe intent
            reloaded.arguments["due"] shouldBe duration
            reloaded.arguments
                .getValue("due")
                .jsonObject
                .getValue("amount")
                .jsonPrimitive.long shouldBe
                9007199254740993L
        }

        "JSONB exponent normalization preserves exact values in batch and action HTTP JSON" {
            val id = open()
            val original = plan(id)
            val amount = Json.parseToJsonElement("1.2345678901234567890123456789e20")
            val preview =
                OldBatch(
                    rows =
                        original.rows.map {
                            if (it.seq ==
                                1
                            ) {
                                it.copy(row = JsonObject(it.row!! + ("amount" to amount)))
                            } else {
                                it
                            }
                        },
                    actions =
                        original.actions.map {
                            it.copy(
                                arguments = JsonObject(it.arguments + ("amount" to amount)),
                            )
                        },
                )
            OldRuns.evaluated(id, result, now, preview)
            val batchJson = Json.encodeToString(ledger.readRunBatch(id, "subject-1"))
            val statusJson = Json.encodeToString(ledger.readRunProgress(id, "subject-1"))
            batchJson.contains("123456789012345678901.23456789") shouldBe true
            statusJson.contains("123456789012345678901.23456789") shouldBe true
        }

        "an empty reads-only preview is a real batch with no action or model rows" {
            val id = open()
            val preview = OldBatch(emptyList())
            OldRuns.evaluated(id, EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()), now, preview)
            ledger.readRunBatch(id, "subject-1").rows shouldBe emptyList()
            ledger.readRunProgress(id, "subject-1").batch shouldBe RunBatch(preview.id.toString(), "preview", 0)
            ledger.readProtocol(id, "subject-1").sections.getValue("actions") shouldBe emptyList()
        }

        "batch ownership is checked before existence and legacy display labels never authorize reads" {
            val id = open()
            OldRuns.evaluated(id, result, now, plan(id))
            shouldThrow<NoSuchRun> { ledger.readRunBatch(id, "other") }
            shouldThrow<NoSuchRun> { ledger.readRunBatch(UUID.randomUUID(), "subject-1") }
            val legacy = open(subject = null)
            OldRuns.evaluated(legacy, result, now, plan(legacy))
            shouldThrow<NoSuchRun> { ledger.readRunBatch(legacy, "subject-1") }
            shouldThrow<NoRunBatch> { ledger.readRunBatch(open(), "subject-1") }
            shouldThrow<IllegalArgumentException> { ledger.readRunBatch(id, " ") }
            transaction { shouldThrow<IllegalStateException> { ledger.readRunBatch(id, "subject-1") } }
        }

        /** A row of the batch, held for [group] when that is set. */
        fun held(
            seq: Int,
            group: JsonObject?,
        ) = ApplyRow(
            seq,
            "er.entity.order",
            "insert",
            buildJsonObject { put("row_no", seq) },
            row = buildJsonObject { put("row_no", seq) },
            group = group,
        )

        "an unheld batch's status read finds no held rows through the held-row index" {
            val id = open()
            val batch = OldBatch((1..5_000).map { held(it, null) })
            OldRuns.evaluated(id, result, now, batch)
            ledger.readRunProgress(id, "subject-1").batch!!.let {
                it.rows shouldBe 5_000
                it.held shouldBe null
            }
            val plan =
                transaction {
                    exec("ANALYZE automation.batch_rows")
                    exec(
                        "EXPLAIN " + Ledger.HELD_ROWS_SQL.replace("?", "'${batch.id}'"),
                        explicitStatementType = org.jetbrains.exposed.v1.core.statements.StatementType.SELECT,
                    ) { rs ->
                        buildList { while (rs.next()) add(rs.getString(1)) }
                    }!!.joinToString("\n")
                }
            plan shouldContain "batch_rows_held"
        }

        "an action's decision comes from its own key's group, not from a row it shares with another key" {
            val id = open()
            val first = buildJsonObject { put("order_number", "4711") }
            val second = buildJsonObject { put("order_number", "4712") }

            fun confirm(
                key: JsonObject,
                rows: List<Int>,
            ) = DryRunAction(key, "release", "release_confirmed", "transition", JsonObject(emptyMap()), rows)
            // Row 2 belongs to both actions; it carries the first key's group.
            val batch =
                OldBatch(
                    listOf(held(1, first), held(2, first), held(3, second)),
                    listOf(confirm(first, listOf(1, 2)), confirm(second, listOf(3, 2))),
                )
            OldRuns.evaluated(id, result, now, batch)
            val decided =
                buildJsonObject {
                    put("decision", "commit")
                    put("by", "alice")
                }
            for (seq in 1..2) OldRuns.outcome(batch.id, seq, "applied", evidence = mapOf("decided" to decided))
            val progress = ledger.readRunProgress(id, "subject-1")
            progress.actions.single { it.key == first }.decided!!["by"] shouldBe JsonPrimitive("alice")
            progress.actions.single { it.key == second }.decided shouldBe null
            progress.batch!!.held shouldBe 1
        }
    })
