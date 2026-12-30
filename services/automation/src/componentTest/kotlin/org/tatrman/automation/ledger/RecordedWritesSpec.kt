// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.apply.*
import org.tatrman.automation.bundle.ManifestVerdictSchema
import org.tatrman.automation.runner.DryRunAction
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.RouteSummary
import org.tatrman.automation.runner.RunBatchPlan
import org.tatrman.automation.runner.VerdictSummary
import org.tatrman.automation.writer.ApplyRow
import org.tatrman.automation.writer.RowIdentity
import org.tatrman.automation.writer.RowOutcome
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * What the ledger makes of the rows a recipe run wrote, on a real Postgres: which rows a re-read of the same window finds
 * settled, and the writes entry of a run that was abandoned. The rows are planned by [ApplyPlanner]; [write] records the
 * outcomes a writer would have reported, and nothing is sent.
 */
class RecordedWritesSpec :
    StringSpec({
        LedgerTestDb.ready()
        val ds = LedgerTestDb.db.getDataSource()
        val clock = MutableClock(Instant.parse("2026-11-11T10:00:00Z"))
        val ledger = Ledger(Duration.ofMinutes(30), clock)
        val planner = ApplyPlanner(clock)
        val log = LedgerLog()
        afterSpec { log.close() }
        val subject = "subject-wet"
        val principal = "svc-hartland-automation"
        val schema =
            ManifestVerdictSchema(
                "release_order_verdict",
                detail = "release_order_verdict_detail",
                current = "release_order_verdict_current",
            )
        // Mirrors the fixture world's `writable:` (bundles/hartland/model/worlds/demo.ttrm, after ttr-demo#170).
        val writable =
            mapOf(
                "erp_db" to
                    listOf("order.state", "order.held_for", "return_request_line.state", "return_request_line.way"),
                "automation_db" to
                    listOf(
                        "obligation",
                        "state_history",
                        "*_verdict",
                        "*_verdict_detail",
                        "*_verdict_current",
                        "approvals",
                    ),
            )
        val source =
            PlanSource(
                schema,
                mapOf("er.entity.order" to "erp_db", "er.entity.return_request_line" to "erp_db"),
                "automation_db",
                obligationStorage = "automation_db",
                historyStorage = "automation_db",
                writable = writable,
            )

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

        /** The planner's verdict row: `run`, `as_of` and `written_at` are the run's own. */
        fun verdict(
            run: UUID,
            order: String,
            route: String,
            fp: JsonElement = JsonPrimitive("sha256:values"),
            reason: String = "because",
        ): ApplyRow {
            val now =
                clock
                    .instant()
                    .atOffset(ZoneOffset.UTC)
                    .toLocalDateTime()
                    .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            return ApplyRow(
                1,
                "er.entity.release_order_verdict",
                "insert",
                key(order),
                row =
                    buildJsonObject {
                        put("run", run.toString())
                        put("as_of", now)
                        put("order_number", order)
                        put("route", route)
                        put("verdict_reason", reason)
                        put("parameters_fp", fp)
                        put("run_as", principal)
                        put("written_at", now)
                    },
            )
        }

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

        /** Numbers rows in order; [actions] name 0-based row indices per action (an action's set + transition = one CAS). */
        class Planned(
            val rows: List<ApplyRow>,
            val actions: List<List<Int>>,
            val keys: List<String>,
        )

        fun planned(
            rows: List<ApplyRow>,
            actions: List<List<Int>> = emptyList(),
            keys: List<String> =
                rows
                    .mapNotNull {
                        (
                            it.key?.get(
                                "order_number",
                            ) as? JsonPrimitive
                        )?.content
                    }.distinct(),
        ) = Planned(rows.mapIndexed { i, r -> r.copy(seq = i + 1) }, actions, keys)

        /** Claim a wet run and journal plan() at evaluate; answers the run, ready for its close. */
        fun prepare(
            build: (UUID) -> Planned,
            deployment: String? = null,
            dryRun: Boolean = false,
            program: String? = null,
            port: JsonElement = JsonObject(emptyMap()),
            idempotencyKey: String? = null,
            protocol: String? = null,
            routeRows: Long = 1,
            claim: (RunOpen) -> Claim = ledger::claimRun,
        ): UUID {
            val id =
                claim(
                    RunOpen(
                        "release_order",
                        program = program,
                        port = port,
                        deployment = deployment,
                        runAs = principal,
                        dryRun = dryRun,
                        callerSubject = subject,
                        idempotencyKey = idempotencyKey,
                        openingProtocol =
                            buildJsonObject {
                                put("event", "opened")
                                protocol?.let { put("protocol", it) }
                            },
                    ),
                ).runId
            val p = build(id)
            val preview =
                planner.plan(
                    PreviewPlan(
                        UUID.randomUUID().toString(),
                        id.toString(),
                        p.rows,
                        p.actions.map { seqs ->
                            DryRunAction(
                                p.rows[seqs.first()].key!!,
                                "hold_sales",
                                "hold",
                                "transition",
                                JsonObject(emptyMap()),
                                seqs.map {
                                    it +
                                        1
                                },
                                dryRun = false,
                            )
                        },
                        source = source,
                        candidateKeys = p.keys.map(::key),
                    ),
                )
            ledger.completeEvaluation(
                id,
                EvaluationResult(
                    VerdictSummary(mapOf("hold_sales" to RouteSummary(routeRows, "arrow:x")), 0),
                    emptyList(),
                ),
                preview,
            )
            return id
        }

        /**
         * Records what a writer reports: a row the ledger holds as settled is skipped, a row of an undecided group waits,
         * [answer] gives another outcome than applied.
         */
        fun write(
            id: UUID,
            answer: (ApplyRow) -> RowOutcome? = { null },
        ) {
            val state = ledger.applyState(id, subject)
            ledger.recordApply(
                state.batch,
                state.plan.rows.filter { it.seq !in state.recorded }.mapNotNull { row ->
                    val earlier = RowIdentity.of(row)?.let { state.settled[it] }
                    when {
                        earlier != null -> RowOutcome(row.seq, "skipped", RowOutcome.SETTLED, settledBy = earlier)
                        row.group != null -> null
                        else ->
                            answer(row)
                                ?: RowOutcome(row.seq, "applied", history = "applied".takeIf { row.history == true })
                    }
                },
            )
        }

        fun closeRun(
            id: UUID,
            answer: (ApplyRow) -> RowOutcome? = { null },
        ) {
            write(id, answer)
            ledger.closeCommitted(id, subject)
        }

        fun RunBatchPlan.status(seq: Int) = statuses.single { it.seq == seq }

        fun writesEntry(id: UUID): JsonObject =
            ledger
                .readProtocol(id, subject)
                .sections
                .getValue("writes")
                .last()
                .payload
                .jsonObject

        fun order(row: ApplyRow) = (row.key!!["order_number"] as JsonPrimitive).content

        fun window(to: Instant) = Watermark.port(Watermark.EPOCH, to, listOf("day"), watermark = true)

        /** (entity, order_number, op) → (status, error), in `seq` order. */
        fun outcomes(id: UUID): Map<Triple<String, String, String>, Pair<String, String?>> {
            val batch = ledger.readRunBatch(id, subject)
            return batch.rows.associate {
                Triple(it.entity, (it.key!!["order_number"] as JsonPrimitive).content, it.op) to
                    batch.status(it.seq).let { s -> s.status to s.error }
            }
        }

        /** Puts P's watermark back, as if its last run had held it: the next run reads the same window again. */
        fun heldBack() = sql("DELETE FROM automation.program_windows WHERE program = 'P'")

        // ---- the close and its deadline ----

        "applyState refuses an expired retry with close-deadline-exceeded rather than budget" {
            val id = prepare({ _ -> planned(hold("4711"), listOf(listOf(0, 1)), keys = emptyList()) })
            val deadline = ledger.applyState(id, subject).deadline
            write(id)
            clock.now = deadline
            shouldThrow<AutomationException> { ledger.applyState(id, subject) }.code shouldBe
                ErrorCode.CLOSE_DEADLINE_EXCEEDED
            ledger.readRunBatch(id, subject).mode shouldBe "preview"
        }

        "expiry during wet sealing rolls back the writes entry, batch commit and seal" {
            val id = prepare({ _ -> planned(hold("4711"), listOf(listOf(0, 1)), keys = emptyList()) })
            write(id)
            val deadline = ledger.applyState(id, subject).deadline
            val before = ledger.readProtocol(id, subject)
            val calls = AtomicInteger()
            val ticking =
                object : Clock() {
                    override fun getZone(): ZoneId = ZoneOffset.UTC

                    override fun withZone(zone: ZoneId): Clock = this

                    override fun instant(): Instant = if (calls.incrementAndGet() >= 3) deadline else clock.now
                }
            shouldThrow<AutomationException> {
                Ledger(Duration.ofMinutes(30), ticking).closeCommitted(id, subject)
            }.code shouldBe ErrorCode.CLOSE_DEADLINE_EXCEEDED
            calls.get() shouldBe 3
            ledger.readProtocol(id, subject) shouldBe before
            ledger.readRunBatch(id, subject).mode shouldBe "preview"
            ledger.findRun(id)?.status shouldBe RunStatus.EVALUATED
            ledger.readRunProgress(id, subject).endedAt shouldBe null
            ledger.closeCommitted(id, subject).status shouldBe "closed"
        }

        "an apply that finished just inside the deadline still cannot commit after it" {
            val id = prepare({ _ -> planned(hold("4711"), listOf(listOf(0, 1)), keys = emptyList()) })
            write(id)
            clock.now = ledger.applyState(id, subject).deadline
            shouldThrow<AutomationException> { ledger.closeCommitted(id, subject) }.code shouldBe
                ErrorCode.CLOSE_DEADLINE_EXCEEDED
            ledger.readRunBatch(id, subject).mode shouldBe "preview"
        }

        // ---- a re-read of a window settles per row ----

        "a re-read settles what an earlier run of the program applied, not what failed; per program" {
            val t0 = clock.instant()
            val first =
                prepare(
                    { run -> planned(listOf(verdict(run, "4711", "release"), release("4712"))) },
                    program = "P",
                    port = window(t0),
                )
            closeRun(first) { row ->
                RowOutcome(row.seq, "failed", "worker_engine_unavailable").takeIf { row.entity == "er.entity.order" }
            }
            Watermark.lastTo("P", listOf("day")) shouldBe Watermark.EPOCH
            val other =
                prepare({ run -> planned(listOf(verdict(run, "4713", "release"))) }, program = "Q", port = window(t0))
            closeRun(other)

            clock.now = t0.plus(Duration.ofHours(1))
            val again =
                prepare(
                    { run ->
                        planned(
                            listOf(verdict(run, "4711", "release"), release("4712"), verdict(run, "4713", "release")),
                        )
                    },
                    program = "P",
                    port = window(clock.instant()),
                )
            closeRun(again)
            val batch = ledger.readRunBatch(again, subject)
            val byOrder = batch.rows.groupBy(::order) { row -> batch.status(row.seq).let { it.status to it.error } }
            byOrder.getValue("4711").toSet() shouldBe setOf("skipped" to RowOutcome.SETTLED)
            // The other program's run settles nothing here; the transition that failed is not settled either.
            byOrder.getValue("4713").toSet() shouldBe setOf("applied" to null)
            outcomes(again)[Triple("er.entity.order", "4712", "transition")] shouldBe ("applied" to null)
            val settled = batch.statuses.count { it.error == RowOutcome.SETTLED }
            writesEntry(again)["skipped"] shouldBe JsonPrimitive(settled)
            writesEntry(again)["settled"] shouldBe JsonPrimitive(settled)
            Watermark.lastTo("P", listOf("day")) shouldBe clock.instant()
        }

        "a request the worker rolled back holds; the re-read settles only the row that was refused" {
            val t0 = clock.instant()
            val plan = { _: UUID ->
                planned(listOf(release("4711"), release("4712"), release("4713")), keys = emptyList())
            }
            val first = prepare(plan, program = "P", port = window(t0))
            closeRun(first) { row ->
                if (order(row) == "4712") {
                    RowOutcome(row.seq, "failed", "row_writes_shape")
                } else {
                    RowOutcome(row.seq, "skipped", RowOutcome.ROLLED_BACK)
                }
            }
            Watermark.lastTo("P", listOf("day")) shouldBe Watermark.EPOCH

            clock.now = t0.plus(Duration.ofHours(1))
            val again = prepare(plan, program = "P", port = window(clock.instant()))
            closeRun(again)
            outcomes(again).values.toList() shouldBe
                listOf("applied" to null, "skipped" to RowOutcome.SETTLED, "applied" to null)
            Watermark.lastTo("P", listOf("day")) shouldBe clock.instant()
        }

        "a reverted batch's rows and the revert's inverse rows settle nothing" {
            val plan = { _: UUID -> planned(hold("4711"), listOf(listOf(0, 1)), keys = emptyList()) }
            val first = prepare(plan, program = "P", port = window(clock.instant()))
            closeRun(first)
            heldBack()
            val undone = ledger.readRunBatch(first, subject)
            // As an older version left a reverted run: the inverse rows in a batch of their own.
            transaction {
                val original = Runs.selectAll().where { Runs.id eq first }.single()[Runs.batchId]!!
                val inverse = UUID.randomUUID()
                Batches.insert {
                    it[id] = inverse
                    it[run] = first
                    it[state] = "committed"
                    it[rows] = undone.rows.size
                    it[revOf] = original
                }
                for (item in undone.rows) {
                    BatchRows.insert {
                        it[batch] = inverse
                        it[seq] = item.seq
                        it[entity] = item.entity
                        it[op] = item.op
                        it[key] = item.key
                        it[row] = item.storedRow()
                        it[status] = "applied"
                    }
                }
                Batches.update({ Batches.id eq original }) { it[state] = "reverted" }
            }
            clock.now = clock.now.plusSeconds(3600)
            val again = prepare(plan, program = "P", port = window(clock.instant()))
            ledger.applyState(again, subject).settled shouldBe emptyMap()
        }

        "an earlier run's unknown insert is reported as unknown to the re-read, never as settled" {
            val t0 = clock.instant()
            val first =
                prepare({ run -> planned(listOf(verdict(run, "4711", "release"))) }, program = "P", port = window(t0))
            closeRun(first) { RowOutcome(it.seq, "staged", RowOutcome.UNKNOWN) }
            Watermark.lastTo("P", listOf("day")) shouldBe Watermark.EPOCH

            clock.now = t0.plus(Duration.ofHours(1))
            val again =
                prepare(
                    { run -> planned(listOf(verdict(run, "4711", "release"))) },
                    program = "P",
                    port = window(clock.instant()),
                )
            val state = ledger.applyState(again, subject)
            state.settled shouldBe emptyMap()
            val mine = state.plan.rows.single { it.entity == "er.entity.release_order_verdict" }
            state.unknown
                .getValue(RowIdentity.of(mine)!!)
                .single()
                .row!!["run"] shouldBe JsonPrimitive(first.toString())
        }

        fun heldFor(department: String) =
            ApplyRow(1, "er.entity.order", "update", key("4711"), set = buildJsonObject { put("held_for", department) })

        /** A held row of run A decided after a debug replay B wrote the same order: A's value is the later write. */
        fun lateCommit() {
            val t0 = clock.instant()
            val first =
                prepare(
                    { planned(listOf(heldFor("Sales").copy(group = key("4711"))), keys = emptyList()) },
                    program = "P",
                    port = window(t0),
                )
            closeRun(first)
            ledger.findRun(first)?.status shouldBe RunStatus.WAITING
            clock.now = t0.plus(Duration.ofHours(1))
            val replay =
                prepare(
                    { planned(listOf(heldFor("AR")), keys = emptyList()) },
                    program = "P",
                    port = Watermark.port(Watermark.EPOCH, clock.instant(), listOf("day"), watermark = false),
                )
            closeRun(replay)
            clock.now = t0.plus(Duration.ofHours(2))
            ledger.recordApply(ledger.applyState(first, subject).batch, listOf(RowOutcome(1, "applied")))
            ledger.decideHeld(first, key("4711"), "commit", "olga")
            ledger.findRun(first)?.status shouldBe RunStatus.CLOSED
            heldBack()
            clock.now = t0.plus(Duration.ofHours(3))
        }

        "a changed value is re-applied, an unchanged one settles; what the run seeds does not count" {
            fun heldFor(
                order: String,
                department: String,
            ) = ApplyRow(
                1,
                "er.entity.order",
                "update",
                key(order),
                set = buildJsonObject { put("held_for", department) },
            )
            val t0 = clock.instant()
            val first =
                prepare(
                    { run ->
                        planned(
                            listOf(
                                verdict(run, "4711", "hold_sales"),
                                heldFor("4711", "Sales"),
                                heldFor("4712", "Sales"),
                            ),
                            keys = listOf("4711"),
                        )
                    },
                    program = "P",
                    port = window(t0),
                )
            closeRun(first)
            outcomes(first).values.toSet() shouldBe setOf("applied" to null)
            heldBack()

            // The re-read: 4711's department changed in the source (a new identity, sent); 4712's did not (settled).
            // The verdict and its current pair differ from run 1's only in run, as_of and written_at: settled.
            clock.now = t0.plus(Duration.ofHours(1))
            val again =
                prepare(
                    { run ->
                        planned(
                            listOf(verdict(run, "4711", "hold_sales"), heldFor("4711", "AR"), heldFor("4712", "Sales")),
                            keys = listOf("4711"),
                        )
                    },
                    program = "P",
                    port = window(clock.instant()),
                )
            closeRun(again)
            val settled = "skipped" to RowOutcome.SETTLED
            outcomes(again) shouldBe
                mapOf(
                    Triple("er.entity.release_order_verdict", "4711", "insert") to settled,
                    Triple("er.entity.order", "4711", "update") to ("applied" to null),
                    Triple("er.entity.order", "4712", "update") to settled,
                    Triple("er.entity.release_order_verdict_current", "4711", "delete") to settled,
                    Triple("er.entity.release_order_verdict_current", "4711", "insert") to settled,
                )

            // A changed verdict is a new identity, and so is the current delete before it: the pair is resent whole.
            heldBack()
            clock.now = clock.now.plus(Duration.ofHours(1))
            val third =
                prepare(
                    { run -> planned(listOf(verdict(run, "4711", "release"))) },
                    program = "P",
                    port = window(clock.instant()),
                )
            closeRun(third)
            outcomes(third).values.toSet() shouldBe setOf("applied" to null)
        }

        "a held group an operator rejected is not held, nor asked, again on the re-read" {
            val t0 = clock.instant()
            val plan = { _: UUID ->
                planned(
                    hold("4711").map { it.copy(group = key("4711")) } + release("4712"),
                    listOf(listOf(0, 1)),
                    keys = emptyList(),
                )
            }
            val first = prepare(plan, program = "P", port = window(t0))
            closeRun(first)
            ledger.findRun(first)?.status shouldBe RunStatus.WAITING
            ledger.decideHeld(first, key("4711"), "reject", "olga")
            ledger.findRun(first)?.status shouldBe RunStatus.CLOSED
            heldBack()

            clock.now = t0.plus(Duration.ofHours(1))
            val again =
                prepare(plan, program = "P", port = window(clock.instant()))
            closeRun(again)
            // The rejected rows settle at the close (no group waits); 4712's release was applied by run 1.
            ledger.findRun(again)?.status shouldBe RunStatus.CLOSED
            outcomes(again).values.toSet() shouldBe setOf("skipped" to RowOutcome.SETTLED)
            writesEntry(again).let {
                it["held"] shouldBe null
                it["settled"] shouldBe JsonPrimitive(3)
            }
        }

        "a value that went A → B → A is re-applied — only the latest write of a key settles" {
            fun heldFor(department: String) =
                ApplyRow(
                    1,
                    "er.entity.order",
                    "update",
                    key("4711"),
                    set = buildJsonObject { put("held_for", department) },
                )
            for ((i, department) in listOf("Sales", "AR", "Sales").withIndex()) {
                clock.now = clock.now.plus(Duration.ofHours(1))
                val id =
                    prepare(
                        { planned(listOf(heldFor(department)), keys = emptyList()) },
                        program = "P",
                        port = window(clock.instant()),
                    )
                closeRun(id)
                withClue("run ${i + 1}: $department") {
                    outcomes(id).values.single() shouldBe ("applied" to null)
                }
                heldBack()
            }
        }

        "a current key whose verdict went A → B → A is rewritten — the pair is not settled on the first run's" {
            for (reason in listOf("A", "B", "A")) {
                clock.now = clock.now.plus(Duration.ofHours(1))
                val id =
                    prepare(
                        { run -> planned(listOf(verdict(run, "4711", "release", reason = reason))) },
                        program = "P",
                        port = window(clock.instant()),
                    )
                closeRun(id)
                withClue("reason $reason") { outcomes(id).values.toSet() shouldBe setOf("applied" to null) }
                heldBack()
            }
        }

        "a two-route current key where one route changes keeps both rows — the pair is resent whole" {
            fun plan(holdReason: String) =
                { run: UUID ->
                    planned(
                        listOf(
                            verdict(run, "4711", "hold_sales", reason = holdReason),
                            verdict(run, "4711", "release", reason = "R"),
                        ),
                    )
                }
            val first = prepare(plan("A"), program = "P", port = window(clock.instant()))
            write(first)
            ledger.closeCommitted(first, subject)
            heldBack()
            clock.now = clock.now.plus(Duration.ofHours(1))
            // Only hold_sales's row changes; release's is as run 1 wrote it.
            val again = prepare(plan("A2"), program = "P", port = window(clock.instant()))
            write(again)
            ledger.closeCommitted(again, subject)
            val current = "er.entity.release_order_verdict_current"
            ledger
                .readRunBatch(again, subject)
                .let { b -> b.rows.filter { it.entity == current }.map { b.status(it.seq).status } } shouldBe
                listOf("applied", "applied", "applied")
        }

        "a settlement carries on — a run overlapping only the settling one asks no rejection again" {
            val t0 = clock.instant()
            val plan = { _: UUID ->
                planned(
                    hold("4711").map { it.copy(group = key("4711")) } + release("4712"),
                    listOf(listOf(0, 1)),
                    keys = emptyList(),
                )
            }
            val first = prepare(plan, program = "P", port = window(t0))
            closeRun(first)
            ledger.decideHeld(first, key("4711"), "reject", "olga")
            heldBack()
            // Run 2 overlaps run 1 and settles all three rows (the group's by run 1's rejection).
            val t1 = t0.plus(Duration.ofHours(1))
            clock.now = t1
            val second = prepare(plan, program = "P", port = window(t1))
            closeRun(second)
            outcomes(second).values.toSet() shouldBe setOf("skipped" to RowOutcome.SETTLED)
            // Run 3 reads [t0, t2): it overlaps run 2's [epoch, t1) but not run 1's [epoch, t0).
            sql("UPDATE automation.program_windows SET last_to = '$t0' WHERE program = 'P'")
            clock.now = t1.plus(Duration.ofHours(1))
            val third =
                prepare(
                    plan,
                    program = "P",
                    port = Watermark.port(t0, clock.instant(), listOf("day"), watermark = true),
                )
            closeRun(third)
            ledger.findRun(third)?.status shouldBe RunStatus.CLOSED
            outcomes(third).values.toSet() shouldBe setOf("skipped" to RowOutcome.SETTLED)
            // The original decision is carried, not just "settled": the group's rows name run 1's rejection.
            rows(
                "SELECT br.op, br.row -> 'settled_by' ->> 'run', br.row -> 'settled_by' ->> 'status', " +
                    "br.row -> 'settled_by' ->> 'error' FROM automation.batch_rows br " +
                    "JOIN automation.batches b ON b.id = br.batch WHERE b.run = '$third' ORDER BY br.seq",
            ) shouldBe
                listOf(
                    listOf("update", "$first", "skipped", RowOutcome.REJECTED),
                    listOf("transition", "$first", "skipped", RowOutcome.REJECTED),
                    listOf("transition", "$first", "applied", null),
                )
        }

        "a held row committed after a debug replay is the later write — the replay's value is resent" {
            lateCommit()
            val again =
                prepare(
                    { planned(listOf(heldFor("AR")), keys = emptyList()) },
                    program = "P",
                    port = window(clock.instant()),
                )
            closeRun(again)
            outcomes(again).values.single() shouldBe ("applied" to null)
        }

        "the mirror case, the late-committed held value is the one that settles the re-read" {
            lateCommit()
            val again =
                prepare(
                    { planned(listOf(heldFor("Sales")), keys = emptyList()) },
                    program = "P",
                    port = window(clock.instant()),
                )
            closeRun(again)
            outcomes(again).values.single() shouldBe ("skipped" to RowOutcome.SETTLED)
        }

        "rows a run applied before it failed close-deadline-exceeded settle the re-read" {
            val t0 = clock.instant()
            val first =
                prepare(
                    { run -> planned(listOf(verdict(run, "4711", "release"))) },
                    program = "P",
                    port = Watermark.port(Watermark.EPOCH, t0, listOf("day"), watermark = true),
                )
            write(first)
            // The close comes too late: the run applied its rows, never sealed, and the sweep abandons it.
            clock.now = ledger.applyState(first, subject).deadline
            shouldThrow<AutomationException> { ledger.closeCommitted(first, subject) }.code shouldBe
                ErrorCode.CLOSE_DEADLINE_EXCEEDED
            clock.now = clock.now.plus(Duration.ofHours(1))
            ledger.abandonExpiredRuns() shouldContain first
            Watermark.lastTo("P", listOf("day")) shouldBe Watermark.EPOCH

            val again =
                prepare(
                    { run -> planned(listOf(verdict(run, "4711", "release"), release("4712"))) },
                    program = "P",
                    port = Watermark.port(Watermark.EPOCH, clock.instant(), listOf("day"), watermark = true),
                )
            closeRun(again)
            val batch = ledger.readRunBatch(again, subject)
            val outcome = batch.statuses.associate { it.seq to (it.status to it.error) }
            batch.rows
                .filter { (it.key!!["order_number"] as JsonPrimitive).content == "4711" }
                .map { outcome.getValue(it.seq) }
                .toSet() shouldBe setOf("skipped" to RowOutcome.SETTLED)
            Watermark.lastTo("P", listOf("day")) shouldBe clock.instant()
        }

        // ---- a run abandoned after it wrote ----

        fun held4711() = planned(hold("4711"), listOf(listOf(0, 1)), keys = emptyList())

        /** Past the run's budget and its grace: the next sweep, or a claim of its key, abandons it. */
        fun expire() {
            clock.now = clock.now.plus(Duration.ofHours(1))
        }

        /** A wet run whose rows went out in time and whose close came too late: `evaluated`, the batch `preview`. */
        fun stranded(idempotencyKey: String? = null): UUID {
            val id = prepare({ held4711() }, idempotencyKey = idempotencyKey)
            write(id)
            clock.now = ledger.applyState(id, subject).deadline
            shouldThrow<AutomationException> { ledger.closeCommitted(id, subject) }.code shouldBe
                ErrorCode.CLOSE_DEADLINE_EXCEEDED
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

        fun batchOf(id: UUID) =
            transaction {
                Runs
                    .selectAll()
                    .where { Runs.id eq id }
                    .single()[Runs.batchId]
                    .toString()
            }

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
            val run = transaction { Runs.selectAll().where { Runs.id eq id }.single() }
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
            val unsent = prepare({ held4711() })
            val id = stranded()
            ledger.abandonExpiredRuns() shouldContain id
            ledger.findRun(id)?.status shouldBe RunStatus.ABANDONED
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
                prepare({
                    planned(
                        (1..5).map(::line) +
                            (1..6).map { release("T$it") } +
                            (1..3).map { release("H$it").copy(group = group) },
                        keys = emptyList(),
                    )
                })
            val batch = ledger.applyState(id, subject).batch
            // Row 4 is in flight, row 5 never left, rows 12 and 13 wait for a decision; row 14 of their group did leave.
            ledger.beginApply(batch, listOf(4))
            ledger.recordApply(
                batch,
                listOf(
                    RowOutcome(1, "applied"),
                    RowOutcome(2, "failed", "no-row"),
                    RowOutcome(3, "skipped", RowOutcome.SETTLED),
                    RowOutcome(6, "applied", history = "applied"),
                    RowOutcome(7, "applied", "history-failed: door-transport", history = "failed"),
                    RowOutcome(8, "applied", "history-unknown-outcome: door-transport", history = "unknown"),
                    RowOutcome(9, "applied", history = RowOutcome.HISTORY_PENDING),
                    RowOutcome(10, "staged", RowOutcome.UNKNOWN),
                    RowOutcome(11, "failed", RowOutcome.STALE_STATE),
                    RowOutcome(14, "applied"),
                ),
            )
            expire()
            ledger.abandonExpiredRuns() shouldContain id
            val entry = writesEntry(id)
            entry shouldBe
                Json.parseToJsonElement(
                    """
                    {"event": "abandoned", "batch": "$batch", "state": "deadline-exceeded",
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
            ledger.readRunBatch(id, subject).status(9).history shouldBe RowOutcome.HISTORY_PENDING
        }

        "a run with one row in flight and none applied is sealed too: that row may have been written" {
            val id = prepare({ held4711() })
            ledger.beginApply(ledger.applyState(id, subject).batch, listOf(1, 2))
            expire()
            ledger.abandonExpiredRuns() shouldContain id
            sealedOnce(id)
            writesEntry(id)["unknown"] shouldBe JsonPrimitive(2)
            writesEntry(id)["applied"] shouldBe JsonPrimitive(0)
        }

        "an abandoned run that sent nothing, or only planned, keeps its protocol as it was" {
            val unsent = prepare({ held4711() })
            val dry = prepare({ held4711() }, dryRun = true)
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
            ledger.findRun(old)?.status shouldBe RunStatus.ABANDONED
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
            val old = prepare({ held4711() }, idempotencyKey = "engine:waited")
            val batch = ledger.applyState(old, subject).batch
            ledger.beginApply(batch, listOf(1, 2))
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
                        ledger.recordApply(batch, listOf(RowOutcome(1, "applied"), RowOutcome(2, "applied")))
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

        "the caller of a sealed abandoned run still hears run-abandoned, and a late close appends nothing" {
            val id = stranded()
            ledger.abandonExpiredRuns() shouldContain id
            shouldThrow<AutomationException> { ledger.checkRunExecution(id, subject) }.code shouldBe
                ErrorCode.RUN_ABANDONED
            val sealed = ledger.readProtocol(id, subject).sections
            shouldThrow<IllegalRunTransition> { ledger.closeCommitted(id, subject) }
            // A writer that stalled past the sweep keeps its outcome in the batch; the sealed entry is a snapshot.
            ledger.recordApply(UUID.fromString(batchOf(id)), listOf(RowOutcome(1, "failed", "door-transport")))
            ledger.readRunBatch(id, subject).status(1).status shouldBe "failed"
            ledger.readProtocol(id, subject).sections shouldBe sealed
        }

        "one batch with unreadable row evidence does not hold up the other runs of a sweep" {
            val odd = prepare({ held4711() })
            val good = prepare({ held4711() })
            for (id in listOf(odd, good)) {
                ledger.recordApply(
                    ledger.applyState(id, subject).batch,
                    listOf(RowOutcome(1, "applied"), RowOutcome(2, "applied", history = "applied")),
                )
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

        "an abandoned run leaves the watermark where it was, and the next window reads the range again" {
            val port = Watermark.port(Watermark.EPOCH, clock.instant(), listOf("day"), watermark = true)
            val id = prepare({ held4711() }, program = "P", port = port)
            write(id)
            expire()
            ledger.abandonExpiredRuns() shouldContain id
            sealedOnce(id)
            Watermark.lastTo("P", listOf("day")) shouldBe Watermark.EPOCH
            val next = Watermark.port(Watermark.EPOCH, clock.instant(), listOf("day"), watermark = true)
            ledger.findRun(prepare({ held4711() }, program = "P", port = next))?.status shouldBe RunStatus.EVALUATED
        }

        "an on_route protocol is dropped at a close without a route, and kept when the run was abandoned" {
            val closed = prepare({ held4711() }, protocol = "on_route", routeRows = 0)
            write(closed)
            ledger.closeCommitted(closed, subject).status shouldBe "closed"
            section(closed, "writes") shouldBe emptyList()

            val abandoned = prepare({ held4711() }, protocol = "on_route", routeRows = 0)
            write(abandoned)
            expire()
            ledger.abandonExpiredRuns() shouldContain abandoned
            sealedOnce(abandoned)
            section(abandoned, "decision").size shouldBe 1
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
                ledger.findRun(old)?.status shouldBe RunStatus.ABANDONED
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
            val plan = { _: UUID ->
                planned(
                    group("4711", hold("4711")) + group("4713", hold("4713")) + group("4714", hold("4714")) +
                        release("4712") + release("4715"),
                    listOf(listOf(0, 1), listOf(2, 3), listOf(4, 5)),
                    keys = emptyList(),
                )
            }
            val port = Watermark.port(Watermark.EPOCH, t0, listOf("day"), watermark = true)
            val id = prepare(plan, program = "P", port = port)
            // 4715 holds the watermark, so the waiting run holds the window.
            closeRun(id) { if (order(it) == "4715") RowOutcome(it.seq, "failed", "door-transport") else null }
            ledger.findRun(id)?.status shouldBe RunStatus.WAITING
            Watermark.lastTo("P", listOf("day")) shouldBe Watermark.EPOCH
            ledger.decideHeld(id, key("4713"), "reject", "olga")
            // A commit of 4714 was interrupted: its first row may have been written, its second never left.
            val batch = UUID.fromString(batchOf(id))
            ledger.beginApply(batch, listOf(5))
            val seals = seals(id)
            val decided = ledger.readRunBatch(id, subject).statuses.filter { it.seq in 3..4 }

            fun next(): UUID {
                val port = Watermark.port(Watermark.EPOCH, clock.instant(), listOf("day"), watermark = true)
                return prepare(plan, program = "P", port = port)
            }
            clock.now = t0.plus(Duration.ofSeconds(1))
            shouldThrow<AutomationException> { next() }.code shouldBe ErrorCode.WINDOW_OPEN

            // No clock of its own: the run is one second old.
            ledger.failWaitingRuns() shouldBe listOf(id)
            transaction {
                val run = Runs.selectAll().where { Runs.id eq id }.single()
                run[Runs.status] shouldBe "failed"
                run[Runs.endedAt]!!.toInstant() shouldBe clock.now
                run[Runs.error].toString() shouldBe """{"code":"held-undecided"}"""
            }
            val rejected = "skipped" to RowOutcome.REJECTED
            val statuses = ledger.readRunBatch(id, subject).statuses
            statuses.sortedBy { it.seq }.map { it.status to it.error } shouldBe
                listOf(
                    rejected,
                    rejected,
                    rejected,
                    rejected,
                    "staged" to RowOutcome.IN_FLIGHT,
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

            // Neither a watermark nor a second pass.
            Watermark.lastTo("P", listOf("day")) shouldBe Watermark.EPOCH
            ledger.failWaitingRuns() shouldBe emptyList()
            ledger.findRun(next())?.status shouldBe RunStatus.EVALUATED
        }

        "a waiting run that cannot be failed is passed over, and the ones after it are failed" {
            fun waiting(order: String): UUID =
                prepare({ planned(group(order, hold(order)), listOf(listOf(0, 1)), keys = emptyList()) }).also {
                    closeRun(it)
                    ledger.findRun(it)?.status shouldBe RunStatus.WAITING
                    clock.now = clock.now.plus(Duration.ofSeconds(1))
                }

            fun sql(text: String) =
                ds.connection.use { c ->
                    c.autoCommit = true
                    c.createStatement().use { it.execute(text) }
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
                ledger.findRun(stuck)?.status shouldBe RunStatus.WAITING
            } finally {
                sql("DROP FUNCTION automation.refuse_update() CASCADE")
            }
            ledger.failWaitingRuns() shouldBe listOf(stuck)
        }

        "an interrupted hold of a verified expiry is abandoned, and none of its rows counts as applied" {
            val plan = { _: UUID -> planned(group("4711", hold("4711")), listOf(listOf(0, 1)), keys = emptyList()) }
            val original = prepare(plan)
            closeRun(original)

            fun expiry(task: String) =
                prepare(
                    { planned(hold("4711"), listOf(listOf(0, 1)), keys = emptyList()) },
                    claim = {
                        ledger.claimExpiredHold(
                            original,
                            key("4711"),
                            buildJsonObject { put("task", task) },
                            active = true,
                            taskStartedAt = clock.instant(),
                            hold =
                                it.copy(
                                    kind = RUN_KIND_PERFORM,
                                    engine = EngineColumns("instance", "4711", "deployment", task, null, null),
                                ),
                        )
                    },
                )
            val id = expiry("task-1")
            ledger.findRun(original)?.status shouldBe RunStatus.CLOSED
            // The request left, its answer never came.
            ledger.beginApply(UUID.fromString(batchOf(id)), listOf(1, 2))
            ledger.abandonExpiredRuns() shouldBe emptyList()

            expire()
            ledger.abandonExpiredRuns() shouldBe listOf(id)
            ledger.findRun(id)?.status shouldBe RunStatus.ABANDONED
            sealedOnce(id)
            writesEntry(id).let {
                it["applied"] shouldBe JsonPrimitive(0)
                it["unknown"] shouldBe JsonPrimitive(2)
            }
            outcomes(id).values.toSet() shouldBe setOf("staged" to RowOutcome.IN_FLIGHT)
            logged(id) shouldBe lineOf(id, "deadline")
            ledger.failWaitingRuns() shouldBe emptyList()
        }
    })
