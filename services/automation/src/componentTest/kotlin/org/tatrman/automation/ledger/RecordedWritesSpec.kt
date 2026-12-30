// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.runner.DryRunAction
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.RouteSummary
import org.tatrman.automation.runner.RunBatchPlan
import org.tatrman.automation.runner.VerdictSummary
import org.tatrman.automation.writer.ApplyRow
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * What the upkeep makes of the runs that older versions left: the writes entry of a run that was abandoned after it
 * wrote, and the end of a run that waits for a decision nobody can make any more. On a real Postgres; nothing is sent.
 */
class RecordedWritesSpec :
    StringSpec({
        LedgerTestDb.ready()
        val ds = LedgerTestDb.db.getDataSource()
        val clock = MutableClock(Instant.parse("2026-11-11T10:00:00Z"))
        val ledger = Ledger(Duration.ofMinutes(30), clock)
        val log = LedgerLog()
        afterSpec { log.close() }
        val subject = "subject-wet"
        val principal = "svc-hartland-automation"

        fun sql(text: String) =
            ds.connection.use { c ->
                c.autoCommit = true
                c.createStatement().use { it.execute(text) }
            }

        fun rows(query: String): List<List<String?>> =
            ds.connection.use { c ->
                c.createStatement().use { s ->
                    s.executeQuery(query).use { rs ->
                        buildList {
                            while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getString(it) })
                        }
                    }
                }
            }

        beforeEach {
            LedgerTestDb.reset()
            clock.now = Instant.parse("2026-11-11T10:00:00Z")
        }

        fun key(order: String) = buildJsonObject { put("order_number", order) }

        fun hold(
            order: String,
            department: String = "Sales",
        ) = listOf(
            ApplyRow(1, "er.entity.order", "update", key(order), set = buildJsonObject { put("held_for", department) }),
            ApplyRow(
                1,
                "er.entity.order",
                "transition",
                key(order),
                attribute = "state",
                from = listOf("placed"),
                to = JsonPrimitive("held"),
                history = true,
            ),
        )

        fun release(order: String) =
            ApplyRow(
                1,
                "er.entity.order",
                "transition",
                key(order),
                attribute = "state",
                from = listOf("placed", "held"),
                to = JsonPrimitive("released"),
                history = true,
            )

        /** Numbers rows in order; [actions] name 0-based row indices per action. */
        fun planned(
            rows: List<ApplyRow>,
            actions: List<List<Int>> = emptyList(),
        ): OldBatch {
            val numbered = rows.mapIndexed { i, r -> r.copy(seq = i + 1) }
            return OldBatch(
                numbered,
                actions.map { indices ->
                    DryRunAction(
                        numbered[indices.first()].key!!,
                        "hold_sales",
                        "hold",
                        "transition",
                        JsonObject(emptyMap()),
                        indices.map { it + 1 },
                        dryRun = false,
                    )
                },
            )
        }

        /** An evaluated run of an older version, whose [batch] was not sent yet. */
        fun prepare(
            batch: OldBatch,
            dryRun: Boolean = false,
            idempotencyKey: String? = null,
            protocol: String? = null,
            routeRows: Long = 1,
            kind: String = RUN_KIND_RECIPE,
        ): UUID {
            val id =
                ledger
                    .claimRun(
                        RunOpen(
                            "release_order",
                            runAs = principal,
                            dryRun = dryRun,
                            callerSubject = subject,
                            idempotencyKey = idempotencyKey,
                            kind = kind,
                            openingProtocol =
                                buildJsonObject {
                                    put("event", "opened")
                                    protocol?.let { put("protocol", it) }
                                },
                        ),
                    ).runId
            OldRuns.evaluated(
                id,
                EvaluationResult(
                    VerdictSummary(mapOf("hold_sales" to RouteSummary(routeRows, "arrow:x")), 0),
                    emptyList(),
                ),
                clock.now,
                batch,
            )
            return id
        }

        fun batchOf(id: UUID): UUID = requireNotNull(storedRun(id)[Runs.batchId])

        fun record(
            id: UUID,
            seq: Int,
            status: String,
            error: String? = null,
            history: String? = null,
        ) = OldRuns.outcome(
            batchOf(id),
            seq,
            status,
            error,
            history?.let { mapOf("history_outcome" to JsonPrimitive(it)) }.orEmpty(),
        )

        /** The requests of these rows left; their answers are not known. */
        fun sent(
            id: UUID,
            vararg seqs: Int,
        ) = seqs.forEach { record(id, it, "staged", "in-flight") }

        fun RunBatchPlan.status(seq: Int) = statuses.single { it.seq == seq }

        fun writesEntry(id: UUID): JsonObject =
            ledger
                .readProtocol(id, subject)
                .sections
                .getValue("writes")
                .last()
                .payload
                .jsonObject

        // ---- a run abandoned after it wrote ----

        fun held4711() = planned(hold("4711"), listOf(listOf(0, 1)))

        /** Past the run's budget and its grace: the next sweep, or a claim of its key, abandons it. */
        fun expire() {
            clock.now = clock.now.plus(Duration.ofHours(1))
        }

        /** A run whose two rows were applied in time and whose close never came. */
        fun stranded(idempotencyKey: String? = null): UUID {
            val id = prepare(held4711(), idempotencyKey = idempotencyKey)
            record(id, 1, "applied")
            record(id, 2, "applied", history = "applied")
            expire()
            return id
        }

        fun section(
            id: UUID,
            name: String,
        ) = ledger
            .readProtocol(id, subject)
            .sections[name]
            .orEmpty()
            .map { it.payload }

        fun closures(id: UUID) =
            section(id, "automation").filter { it.jsonObject["event"] == JsonPrimitive("abandoned") }

        fun seals(id: UUID) = section(id, "automation").count { it.jsonObject["sealed"] == JsonPrimitive(true) }

        fun lateWrites(id: UUID) =
            section(id, "writes").filter { it.jsonObject["state"] == JsonPrimitive("deadline-exceeded") }

        /** The log's one line for this run. */
        fun logged(id: UUID) = log.abandoned().single { "run=$id " in it }

        /** The line [id] gets when its writes are sealed: the totals of the stored protocol entry. */
        fun lineOf(
            id: UUID,
            reason: String,
        ): String {
            val run = storedRun(id)
            val counts =
                listOf("rows", "applied", "failed", "skipped", "unknown", "unsent", "held")
                    .joinToString(" ") { "$it=${writesEntry(id)[it] ?: 0}" }
            return "run abandoned: run=$id recipe=release_order reason=$reason dryRun=false " +
                "started=${run[Runs.startedAt].toInstant()} $counts"
        }

        /** Exactly one final entry, one closure and one seal. */
        fun sealedOnce(id: UUID) {
            lateWrites(id).size shouldBe 1
            closures(id).size shouldBe 1
            seals(id) shouldBe 1
            section(id, "automation").last() shouldBe Json.parseToJsonElement("""{"sealed": true}""")
        }

        "a run the clock abandons after its rows were applied seals a writes entry that counts them" {
            val unsent = prepare(held4711())
            val id = stranded()
            ledger.abandonExpiredRuns() shouldContain id
            runStatus(id) shouldBe RunStatus.ABANDONED
            writesEntry(id) shouldBe
                Json.parseToJsonElement(
                    """
                    {"event": "abandoned", "batch": "${batchOf(id)}", "state": "deadline-exceeded",
                     "rows": 2, "applied": 2, "failed": 0, "skipped": 0, "unknown": 0, "unsent": 0,
                     "staleState": 0, "settled": 0, "reconciled": 0,
                     "history": {"applied": 1, "failed": 0, "unknown": 0},
                     "entities": {"er.entity.order": {"applied": 2, "failed": 0, "skipped": 0, "unknown": 0,
                       "unsent": 0, "history": {"applied": 1, "failed": 0, "unknown": 0}}}}
                    """.trimIndent(),
                )
            section(id, "automation").takeLast(2) shouldBe
                listOf(
                    Json.parseToJsonElement(
                        """{"event": "abandoned", "status": "abandoned", "dryRun": false, "batch": "${batchOf(id)}"}""",
                    ),
                    Json.parseToJsonElement("""{"sealed": true}"""),
                )
            ledger.readRunBatch(id, subject).mode shouldBe "preview"
            logged(id) shouldBe lineOf(id, "deadline")
            // Swept together: the other run's counts are not its own.
            logged(unsent).substringAfterLast(" ") shouldBe "writes=none"
        }

        "an abandoned run's writes entry counts every outcome once, and the counts add up to the batch" {
            val group = buildJsonObject { put("customer", "C1") }

            fun line(id: Int) =
                ApplyRow(
                    1,
                    "er.entity.return_request_line",
                    "update",
                    buildJsonObject { put("line_id", id) },
                    set = buildJsonObject { put("way", "credit") },
                )
            val id =
                prepare(
                    planned(
                        (1..5).map(::line) +
                            (1..6).map { release("T$it") } +
                            (1..3).map { release("H$it").copy(group = group) },
                    ),
                )
            // Row 4 is in flight, row 5 never left, rows 12 and 13 wait for a decision; row 14 of their group did leave.
            sent(id, 4)
            record(id, 1, "applied")
            record(id, 2, "failed", "no-row")
            record(id, 3, "skipped", "settled")
            record(id, 6, "applied", history = "applied")
            record(id, 7, "applied", "history-failed: door-transport", history = "failed")
            record(id, 8, "applied", "history-unknown-outcome: door-transport", history = "unknown")
            record(id, 9, "applied", history = "pending")
            record(id, 10, "staged", "unknown-outcome")
            record(id, 11, "failed", "stale-state")
            record(id, 14, "applied")
            expire()
            ledger.abandonExpiredRuns() shouldContain id
            val entry = writesEntry(id)
            entry shouldBe
                Json.parseToJsonElement(
                    """
                    {"event": "abandoned", "batch": "${batchOf(id)}", "state": "deadline-exceeded",
                     "rows": 14, "applied": 6, "failed": 2, "skipped": 1, "unknown": 2, "unsent": 1,
                     "held": 2, "groups": 1, "staleState": 1, "settled": 1, "reconciled": 0,
                     "history": {"applied": 1, "failed": 1, "unknown": 2},
                     "entities": {
                       "er.entity.order": {"applied": 5, "failed": 1, "skipped": 0, "unknown": 1, "unsent": 0,
                         "history": {"applied": 1, "failed": 1, "unknown": 2}},
                       "er.entity.return_request_line": {"applied": 1, "failed": 1, "skipped": 1, "unknown": 1,
                         "unsent": 1, "history": {"applied": 0, "failed": 0, "unknown": 0}}}}
                    """.trimIndent(),
                )
            listOf("applied", "failed", "skipped", "unknown", "unsent", "held")
                .sumOf { entry.getValue(it).jsonPrimitive.int } shouldBe 14
            logged(id) shouldBe lineOf(id, "deadline")
            logged(id).substringAfter("started=").substringAfter(" ") shouldBe
                "rows=14 applied=6 failed=2 skipped=1 unknown=2 unsent=1 held=2"
            // The rows themselves are not touched: the unanswered history request still reads as pending.
            ledger.readRunBatch(id, subject).status(9).history shouldBe "pending"
        }

        "a run with one row in flight and none applied is sealed too: that row may have been written" {
            val id = prepare(held4711())
            sent(id, 1, 2)
            expire()
            ledger.abandonExpiredRuns() shouldContain id
            sealedOnce(id)
            writesEntry(id)["unknown"] shouldBe JsonPrimitive(2)
            writesEntry(id)["applied"] shouldBe JsonPrimitive(0)
        }

        "an abandoned run that sent nothing, or only planned, keeps its protocol as it was" {
            val unsent = prepare(held4711())
            val dry = prepare(held4711(), dryRun = true)
            val before = listOf(unsent, dry).map { ledger.readProtocol(it, subject).sections }
            expire()
            ledger.abandonExpiredRuns().toSet() shouldBe setOf(unsent, dry)
            listOf(unsent, dry).map { ledger.readProtocol(it, subject).sections } shouldBe before
            logged(unsent).substringAfter("reason=").substringBefore(" started") shouldBe "deadline dryRun=false"
            logged(dry).substringAfter("reason=").substringBefore(" started") shouldBe "deadline dryRun=true"
            listOf(unsent, dry).forEach { logged(it).substringAfterLast(" ") shouldBe "writes=none" }
        }

        "a reopened idempotency key seals the writes of the run it abandons" {
            val old = stranded(idempotencyKey = "engine:late")
            val claim =
                ledger.claimRun(
                    RunOpen(
                        "release_order",
                        runAs = principal,
                        callerSubject = subject,
                        idempotencyKey = "engine:late",
                    ),
                ) as Claim.Claimed
            claim.abandoned shouldBe old
            runStatus(old) shouldBe RunStatus.ABANDONED
            sealedOnce(old)
            writesEntry(old)["applied"] shouldBe JsonPrimitive(2)
            ledger.abandonExpiredRuns() shouldBe emptyList()
            sealedOnce(old)
            logged(old) shouldBe lineOf(old, "key-reclaimed")
            log.abandoned().none { claim.runId.toString() in it } shouldBe true
            section(claim.runId, "writes") shouldBe emptyList()
            seals(claim.runId) shouldBe 0
        }

        "a claim that waited for the old run's lock counts what was recorded meanwhile" {
            val old = prepare(held4711(), idempotencyKey = "engine:waited")
            sent(old, 1, 2)
            expire()
            val pool = Executors.newSingleThreadExecutor()
            try {
                val claim =
                    ds.connection.use { c ->
                        c.autoCommit = false
                        c.createStatement().use {
                            it.execute(
                                "SELECT id FROM automation.runs WHERE id = '$old' FOR UPDATE",
                            )
                        }
                        val waiting =
                            pool.submit<Claim> {
                                ledger.claimRun(
                                    RunOpen(
                                        "release_order",
                                        runAs = principal,
                                        callerSubject = subject,
                                        idempotencyKey = "engine:waited",
                                    ),
                                )
                            }
                        eventually(10.seconds) {
                            rows("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") shouldBe
                                listOf(listOf("1"))
                        }
                        listOf(1, 2).forEach { record(old, it, "applied") }
                        c.rollback()
                        waiting
                    }
                (claim.get(10, TimeUnit.SECONDS) as Claim.Claimed).abandoned shouldBe old
                writesEntry(old)["applied"] shouldBe JsonPrimitive(2)
                writesEntry(old)["unknown"] shouldBe JsonPrimitive(0)
            } finally {
                pool.shutdownNow()
            }
        }

        "one batch with unreadable row evidence does not hold up the other runs of a sweep" {
            val odd = prepare(held4711())
            val good = prepare(held4711())
            for (id in listOf(odd, good)) {
                record(id, 1, "applied")
                record(id, 2, "applied", history = "applied")
            }
            sql("UPDATE automation.batch_rows SET row = '\"text\"' WHERE batch = '${batchOf(odd)}' AND seq = 1")
            sql(
                "UPDATE automation.batch_rows SET row = '{\"history_outcome\": [7]}' " +
                    "WHERE batch = '${batchOf(odd)}' AND seq = 2",
            )
            expire()
            ledger.abandonExpiredRuns().toSet() shouldBe setOf(odd, good)
            listOf(odd, good).forEach(::sealedOnce)
            writesEntry(odd)["applied"] shouldBe JsonPrimitive(2)
            writesEntry(good).getValue("history").jsonObject["applied"] shouldBe JsonPrimitive(1)
        }

        "an abandoned run that fired no route keeps its on_route protocol" {
            val id = prepare(held4711(), protocol = "on_route", routeRows = 0)
            listOf(1, 2).forEach { record(id, it, "applied") }
            expire()
            ledger.abandonExpiredRuns() shouldContain id
            sealedOnce(id)
            section(id, "decision").size shouldBe 1
        }

        "a sweep passes over a run whose row another transaction holds, and seals it on the next pass" {
            val id = stranded()
            ds.connection.use { c ->
                c.autoCommit = false
                c.createStatement().use { it.execute("SELECT id FROM automation.runs WHERE id = '$id' FOR UPDATE") }
                ledger.abandonExpiredRuns() shouldBe emptyList()
                c.rollback()
            }
            lateWrites(id) shouldBe emptyList()
            ledger.abandonExpiredRuns() shouldBe listOf(id)
            sealedOnce(id)
        }

        "sweeps and a reopened key that race over one run leave one entry, one closure and one seal" {
            repeat(5) { round ->
                val old = stranded(idempotencyKey = "engine:race-$round")
                val start = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(3)
                try {
                    val racers =
                        List(2) {
                            pool.submit<Any> {
                                start.await()
                                ledger.abandonExpiredRuns()
                            }
                        } +
                            pool.submit<Any> {
                                start.await()
                                ledger.claimRun(
                                    RunOpen(
                                        "release_order",
                                        runAs = principal,
                                        callerSubject = subject,
                                        idempotencyKey = "engine:race-$round",
                                    ),
                                )
                            }
                    start.countDown()
                    racers.forEach { it.get(20, TimeUnit.SECONDS) }
                } finally {
                    pool.shutdownNow()
                }
                runStatus(old) shouldBe RunStatus.ABANDONED
                sealedOnce(old)
            }
        }

        // ---- what an older version left behind, and nothing can decide any more ----

        fun group(
            order: String,
            rows: List<ApplyRow>,
        ) = rows.map { it.copy(group = key(order)) }

        "a run waiting on held groups fails at the first sweep: its undecided rows are rejected" {
            val t0 = clock.instant()
            val id =
                prepare(
                    planned(
                        group("4711", hold("4711")) + group("4713", hold("4713")) + group("4714", hold("4714")) +
                            release("4712") + release("4715"),
                        listOf(listOf(0, 1), listOf(2, 3), listOf(4, 5)),
                    ),
                )
            record(id, 7, "applied")
            record(id, 8, "failed", "door-transport")
            OldRuns.close(id, "held", t0)
            val batch = batchOf(id)
            // 4713 was decided; a commit of 4714 was interrupted: its first row may have been written, its second never left.
            val decision = Json.parseToJsonElement("""{"decision":"reject","at":"$t0","by":"olga"}""")
            for (seq in 3..4) OldRuns.outcome(batch, seq, "skipped", "rejected", mapOf("decided" to decision))
            sent(id, 5)
            val seals = seals(id)
            val decided = ledger.readRunBatch(id, subject).statuses.filter { it.seq in 3..4 }

            // No clock of its own: the run is one second old.
            clock.now = t0.plus(Duration.ofSeconds(1))
            ledger.failWaitingRuns() shouldBe listOf(id)
            transaction {
                val run = Runs.selectAll().where { Runs.id eq id }.single()
                run[Runs.status] shouldBe "failed"
                run[Runs.endedAt]!!.toInstant() shouldBe clock.now
                run[Runs.error].toString() shouldBe """{"code":"held-undecided"}"""
            }
            val rejected = "skipped" to "rejected"
            val statuses = ledger.readRunBatch(id, subject).statuses
            statuses.sortedBy { it.seq }.map { it.status to it.error } shouldBe
                listOf(
                    rejected,
                    rejected,
                    rejected,
                    rejected,
                    "staged" to "in-flight",
                    rejected,
                    "applied" to null,
                    "failed" to "door-transport",
                )
            statuses.filter { it.seq in 3..4 } shouldBe decided
            section(id, "writes").takeLast(2).map { it.jsonObject } shouldBe
                listOf("4711" to 0, "4714" to 1).map { (order, unknown) ->
                    buildJsonObject {
                        put("event", "held-reject")
                        put("batch", "$batch")
                        put("group", key(order))
                        put("by", "automation")
                        put("reason", "held-undecided")
                        put("rows", 2)
                        put("applied", 0)
                        put("failed", 0)
                        put("skipped", 2 - unknown)
                        put("unknown", unknown)
                        put("last", order == "4714")
                        put("after_seal", true)
                    }
                }
            seals(id) shouldBe seals
            ledger.readRunProgress(id, subject).let {
                it.status shouldBe "failed"
                it.batch?.held shouldBe 0
            }
            log.failed().single { "run=$id " in it } shouldBe
                "waiting run failed: run=$id recipe=release_order groups=2 started=$t0"

            ledger.failWaitingRuns() shouldBe emptyList()
        }

        "a waiting run that cannot be failed is passed over, and the ones after it are failed" {
            fun waiting(order: String): UUID =
                prepare(planned(group(order, hold(order)), listOf(listOf(0, 1)))).also {
                    OldRuns.close(it, "held", clock.now)
                    runStatus(it) shouldBe RunStatus.WAITING
                    clock.now = clock.now.plus(Duration.ofSeconds(1))
                }

            val stuck = waiting("4711")
            val next = waiting("4713")
            sql(
                "CREATE FUNCTION automation.refuse_update() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN RAISE EXCEPTION ''not this one''; END'",
            )
            try {
                sql(
                    "CREATE TRIGGER refuse_update BEFORE UPDATE ON automation.runs FOR EACH ROW " +
                        "WHEN (OLD.id = '$stuck') EXECUTE FUNCTION automation.refuse_update()",
                )
                ledger.failWaitingRuns() shouldBe listOf(next)
                runStatus(stuck) shouldBe RunStatus.WAITING
            } finally {
                sql("DROP FUNCTION automation.refuse_update() CASCADE")
            }
            ledger.failWaitingRuns() shouldBe listOf(stuck)
        }

        "an interrupted hold of an expired task is abandoned, and none of its rows counts as applied" {
            val id = prepare(held4711(), kind = RUN_KIND_PERFORM)
            // The request left, its answer never came.
            sent(id, 1, 2)
            ledger.abandonExpiredRuns() shouldBe emptyList()

            expire()
            ledger.abandonExpiredRuns() shouldBe listOf(id)
            runStatus(id) shouldBe RunStatus.ABANDONED
            sealedOnce(id)
            writesEntry(id).let {
                it["applied"] shouldBe JsonPrimitive(0)
                it["unknown"] shouldBe JsonPrimitive(2)
            }
            ledger
                .readRunBatch(id, subject)
                .statuses
                .map { it.status to it.error }
                .toSet() shouldBe
                setOf("staged" to "in-flight")
            logged(id) shouldBe lineOf(id, "deadline")
            ledger.failWaitingRuns() shouldBe emptyList()
        }
    })
