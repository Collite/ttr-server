// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.protocol

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.api.protocolRoutes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.RunOpen
import org.tatrman.automation.ledger.RunStatus
import org.tatrman.automation.ledger.Runs
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.workflow.AdmissionRefusals
import org.tatrman.automation.workflow.Decisions
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.Instances
import org.tatrman.automation.workflow.KeptRows
import org.tatrman.automation.workflow.RunCases
import org.tatrman.automation.workflow.StandIns
import org.tatrman.automation.workflow.Step
import org.tatrman.automation.workflow.StepAnswer
import org.tatrman.automation.workflow.VerdictRow
import org.tatrman.automation.workflow.Verdicts
import org.tatrman.automation.workflow.WhyNot
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.text
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** What is deleted of a run when its protocol's time is over, and what stays, on the real ledger. */
class ProtocolRetentionSpec :
    StringSpec({
        val db: DataSource = LedgerTestDb.ready().getDataSource()
        val ended = Instant.parse("2026-03-10T12:34:56.123456Z")
        val over = ended.plus(Duration.ofDays(DAYS))
        val clock = MutableClock(ended)
        val ledger = Ledger(Duration.ofMinutes(30), clock, Duration.ofDays(DAYS))
        val realm = TestRealm()
        afterSpec { realm.close() }

        fun execute(
            sql: String,
            vararg args: Any?,
        ): Int = db.readCommitted { it.exec(sql, *args) }

        /** A number that has stood long enough when the first run is due. */
        fun standing(days: Long = DAYS): ProtocolRetention {
            val now = clock.now
            clock.now = ended.minus(Duration.ofDays(100))
            return ProtocolRetention(db, clock, days).also {
                it.begin()
                clock.now = now
            }
        }

        /** The clock goes to [now], and the service ran all the time until then. */
        fun ran(now: Instant) {
            clock.now = now
            LedgerTestDb.ranUntil(now)
        }

        beforeEach {
            LedgerTestDb.reset()
            clock.now = ended
        }

        /** A run of the first generation with one entry in its protocol. */
        fun run(
            end: Instant? = ended,
            status: RunStatus = RunStatus.CLOSED,
        ): UUID {
            val open =
                RunOpen(
                    "release_order",
                    callerSubject = "sub-maya",
                    openingProtocol = buildJsonObject { put("event", "opened") },
                )
            val id = ledger.claimRun(open).runId
            transaction {
                Runs.update({ Runs.id eq id }) {
                    it[Runs.status] = status.wire
                    it[endedAt] = end?.atOffset(ZoneOffset.UTC)
                }
            }
            return id
        }

        fun WorkflowRig.end(
            run: UUID,
            at: Instant = ended,
        ) = execute("UPDATE automation.runs SET ended_at = ? WHERE id = ?", at.atOffset(ZoneOffset.UTC), run)

        /** Every column of the run's rows in [table], as PostgreSQL writes them. */
        fun stored(
            table: String,
            run: UUID,
        ): List<JsonObject> {
            val column = mapOf("runs" to "id", "run_protocol" to "run", "run_route_rows" to "run")[table] ?: "run_id"
            return db.readCommitted { c ->
                c.query("SELECT to_jsonb(t)::text FROM automation.$table t WHERE $column = ? ORDER BY 1", run) {
                    Json.parseToJsonElement(it.getString(1)).jsonObject
                }
            }
        }

        fun entries(run: UUID) = stored("run_protocol", run).size

        fun marked(run: UUID): Boolean = stored("runs", run).single().getValue("protocol_deleted_at") != JsonNull

        /** Until so many [sessions] wait for a lock of the database. */
        fun waiting(sessions: Int) =
            await("$sessions sessions wait for a lock") {
                db
                    .readCommitted { c ->
                        c.query("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") { it.getInt(1) }
                    }.single()
                    .takeIf { it >= sessions }
            }

        /** Another session of the service's user, in a transaction that ends as [block] ends it. */
        fun <T> holding(block: (Connection) -> T): T =
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { holder ->
                holder.autoCommit = false
                block(holder)
            }

        "at its time the protocol goes with what a step answered and met, and nothing else of any run" {
            WorkflowRig.rig(StandIns(STEPS)) { rig ->
                val run = rig.request("r")
                val other = rig.request("s", order = 2)
                for (id in listOf(run, other)) {
                    rig.sealed(id).text("status") shouldBe "failed"
                    execute(
                        "UPDATE automation.effects " +
                            "SET sends = '{\"neverLeft\": 0, \"told\": {\"1\": \"no_answer\"}}' " +
                            "WHERE run_id = ? AND write",
                        id,
                    )
                    execute(CALLBACK, id, "delivered")
                }
                rig.end(run)
                rig.end(other, ended.plusSeconds(1))
                val before = LedgerTestDb.everything()
                for (id in listOf(run, other)) {
                    withClue("what the run $id has to lose") {
                        for (table in listOf("verdict_rows", "outbox")) stored(table, id).shouldNotBeEmpty()
                        val effects = stored("effects", id)
                        for (column in EMPTIED) effects.any { it.getValue(column) != JsonNull } shouldBe true
                        entries(id) shouldNotBe 0
                    }
                }
                val retention = standing()

                ran(over.minus(1, ChronoUnit.MICROS))
                retention.pass() shouldBe 0
                LedgerTestDb.everything().compared() shouldBe before.compared()

                ran(over)
                retention.pass() shouldBe 1
                marked(run) shouldBe true
                marked(other) shouldBe false
                LedgerTestDb.everything().compared(run) shouldBe before.withoutProtocolOf(run).compared(run)
                withClue("a second pass finds nothing") { retention.pass() shouldBe 0 }
            }
        }

        "the operators' views and the view of one run stay, but for the sentence of a step that failed" {
            WorkflowRig.rig(StandIns(STEPS)) { rig ->
                val run = rig.request("r")
                rig.sealed(run)
                execute(CALLBACK, run, "delivered")
                execute(DRAWN, run)
                rig.end(run)

                fun views() =
                    db.readCommitted { c ->
                        c
                            .query(
                                "SELECT table_name FROM information_schema.views WHERE table_schema = 'automation'",
                            ) { it.getString(1) }
                            .associateWith { view ->
                                c
                                    .query("SELECT to_jsonb(v)::text FROM automation.\"$view\" v") { it.getString(1) }
                                    .sorted()
                            }
                    }
                val offered = views()
                withClue("a view without a row would say nothing") {
                    offered.filterValues { it.isEmpty() }.keys shouldBe setOf("ops_admission_refusals")
                }
                val instances = Instances(db)
                val shown = checkNotNull(instances.of(run))
                val retention = standing()
                ran(over)
                retention.pass() shouldBe 1

                views() shouldBe offered

                fun JsonObject.steps(): Map<String, JsonObject> =
                    getValue("steps").jsonArray.map { it.jsonObject }.associateBy { it.text("path") }

                fun JsonObject.others() = steps().mapValues { it.value - "failure" }
                val after = checkNotNull(instances.of(run))
                after - "steps" shouldBe shown - "steps"
                shown.steps().getValue("tell")["failure"] shouldBe
                    Json.parseToJsonElement("""{"kind": "step", "message": "it broke"}""")
                after.steps().getValue("tell")["failure"] shouldBe Json.parseToJsonElement("""{"kind": "step"}""")
                after.others() shouldBe shown.others()
                (after.steps() - "tell").values.none { "failure" in it } shouldBe true
            }
        }

        "a run that has not ended keeps its protocol, however old it is" {
            val states = listOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED, RunStatus.WAITING)
            val open = states.map { run(null, it) }
            val closed = run()
            val retention = standing()
            ran(ended.plus(Duration.ofDays(1_000)))
            retention.pass() shouldBe 1
            open.map(::entries) shouldBe listOf(1, 1, 1, 1)
            entries(closed) shouldBe 0
        }

        "a callback that is still to be sent keeps the protocol, for its attempts are written there" {
            val pending = run().also { execute(CALLBACK, it, "pending") }
            val sent = listOf("delivered", "undelivered").map { state -> run().also { execute(CALLBACK, it, state) } }
            val retention = standing()
            ran(over)
            retention.pass() shouldBe 2
            entries(pending) shouldBe 1
            withClue("it is not due, or the number would never come back to 0") { retention.due() shouldBe 0 }
            sent.map(::entries) shouldBe listOf(0, 0)
            execute("UPDATE automation.outbox SET state = 'undelivered' WHERE run_id = ?", pending)
            retention.pass() shouldBe 1
            entries(pending) shouldBe 0
        }

        "a pass goes on until nothing is due, and when its time is over it ends after the portion in hand" {
            // The older one goes first.
            val runs = List(45) { run(ended.plusSeconds(it.toLong())) }
            val retention = standing()
            ran(over.plusSeconds(60))
            retention.due() shouldBe 45
            retention.pass(Duration.ZERO) shouldBe ProtocolRetention.PORTION
            runs.filter(::marked) shouldBe runs.take(ProtocolRetention.PORTION)
            retention.due() shouldBe 25
            retention.pass() shouldBe 25
            runs.sumOf(::entries) shouldBe 0
            retention.due() shouldBe 0
        }

        "two replicas in the same moment share the runs, and each run is taken once" {
            val runs = List(45) { run() }
            val both = List(2) { standing() }
            ran(over)
            both.map { CompletableFuture.supplyAsync { it.pass() } }.sumOf { it.get() } shouldBe 45
            runs.sumOf(::entries) shouldBe 0
        }

        "a run whose row somebody holds is passed over without a wait, and is taken the next time" {
            val runs = List(3) { run() }
            val retention = standing()
            ran(over)
            holding { holder ->
                holder.query("SELECT 1 FROM automation.runs WHERE id = ? FOR UPDATE", runs[1]) {}
                CompletableFuture.supplyAsync { retention.pass() }.get(20, TimeUnit.SECONDS) shouldBe 2
                runs.map(::entries) shouldBe listOf(0, 1, 0)
                holder.rollback()
            }
            retention.pass() shouldBe 1
            entries(runs[1]) shouldBe 0
        }

        "when the last statement of a portion fails, nothing of the portion is gone" {
            val runs = List(3) { run() }
            val retention = standing()
            ran(over)
            execute(
                "CREATE FUNCTION automation.no_mark() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN IF NEW.protocol_deleted_at IS NOT NULL THEN RAISE EXCEPTION ''no mark''; END IF; " +
                    "RETURN NEW; END'",
            )
            try {
                execute(
                    "CREATE TRIGGER no_mark BEFORE UPDATE ON automation.runs FOR EACH ROW " +
                        "EXECUTE FUNCTION automation.no_mark()",
                )
                shouldThrow<SQLException> { retention.pass() }
                runs.map(::entries) shouldBe listOf(1, 1, 1)
                runs.none(::marked) shouldBe true
            } finally {
                execute("DROP FUNCTION automation.no_mark() CASCADE")
            }
            retention.pass() shouldBe 3
        }

        "the connection that deleted cannot delete anything else" {
            val run = run()
            val young = run(ended.plus(Duration.ofDays(10)))
            standing()
            ran(over)
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { c ->
                ProtocolRetention(OneConnection(c), clock, DAYS).pass() shouldBe 1
                entries(run) shouldBe 0
                c.autoCommit = true
                shouldThrow<SQLException> { c.exec("DELETE FROM automation.run_protocol WHERE run = ?", young) }
                    .message shouldContain "INSERT-only"
            }
            entries(young) shouldBe 1
        }

        "a cancel and a late answer after the deletion write nothing, and are answered as before it" {
            WorkflowRig.rig(StandIns(STEPS)) { rig ->
                val run = rig.request("r")
                rig.sealed(run)
                rig.end(run)
                val before = rig.cancel(run)
                val journal = Journal(db, "replica-0", rig.pause)
                val late = { journal.finish(run, "release", STEPS.getValue("release"), 1, StepAnswer.Done()) }
                val answered = late()
                rig.protocol(run, "addendum") shouldHaveSize 2
                val retention = standing()
                ran(over)
                retention.pass() shouldBe 1

                rig.cancel(run) shouldBe before
                late() shouldBe answered
                entries(run) shouldBe 0
                withClue("a request that is repeated gets its run and its result as ever") {
                    rig.request("r") shouldBe run
                    rig.result(run) shouldBe before.result
                }
            }
        }

        "the way to a deleted protocol answers 410 and the day, by the mark and not by the clock or the setting" {
            val run = run()
            val whole = ledger.readProtocol(run)
            val retention = standing()
            val operator = realm.person(username = "operator", roles = listOf("ops"))

            suspend fun ask(
                days: Long,
                now: Instant,
            ): Pair<HttpStatusCode, String> {
                var answer: Pair<HttpStatusCode, String>? = null
                clock.now = now
                val keys = HttpJwksKeySource(realm.jwksUrl)
                val verifier = CallerVerifier(JwksBearerVerifier(keys, issuer = TestRealm.ISSUER))
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(StatusPages) { installAutomationErrors() }
                        install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                        val read = ProtocolRecorder(Ledger(Duration.ofMinutes(30), clock, Duration.ofDays(days)))
                        routing {
                            authenticate(AUTOMATION_AUTH) { protocolRoutes(read, setOf("ops"), ownRoles(verifier)) }
                        }
                    }
                    val response = client.get("/automation/runs/$run/protocol") { bearerAuth(operator) }
                    answer = response.status to response.bodyAsText()
                }
                return checkNotNull(answer)
            }

            // The number stands wrong for a while: the way is closed, and it opens again whole.
            ask(4, ended.plus(Duration.ofDays(5))).let { (status, text) ->
                status shouldBe HttpStatusCode.Gone
                text shouldContain "protocol-expired"
                withClue("it is all there, and an operator can still put the number right") {
                    text shouldNotContain "deleted"
                }
            }
            ask(DAYS, ended.plus(Duration.ofDays(5))).let { (status, text) ->
                status shouldBe HttpStatusCode.OK
                Json.decodeFromString<ProtocolDocument>(text) shouldBe whole
            }

            // Some days after its time was over.
            val gone = over.plus(Duration.ofDays(3))
            ran(gone)
            retention.pass() shouldBe 1
            for ((what, days, now) in listOf(
                Triple("as it is", DAYS, gone),
                Triple("a replica whose clock is behind", DAYS, over.minusSeconds(5)),
                Triple("a number that was raised later", 400L, gone),
            )) {
                withClue(what) {
                    val (status, text) = ask(days, now)
                    status shouldBe HttpStatusCode.Gone
                    text shouldContain "protocol-expired"
                    text shouldContain "deleted on ${gone.toString().substringBefore('T')}"
                }
            }
            withClue("whoever asked for the time just before the deletion does not get empty sections either") {
                clock.now = over.minusSeconds(5)
                shouldThrow<AutomationException> { ledger.readProtocol(run) }.code shouldBe ErrorCode.PROTOCOL_EXPIRED
            }
        }

        "a golden case and a why of a deleted run are expired too, also for one who asked for the time just before" {
            WorkflowRig.rig(StandIns(STEPS)) { rig ->
                val run = rig.request("r")
                rig.sealed(run)
                rig.end(run)
                val retention = standing()
                ran(over)
                retention.pass() shouldBe 1
                val rows = KeptRows { null }
                val door = PartsDoor(listOf("block_id") to emptyList())
                val decisions = Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE)
                LocalStagingStore(Files.createTempDirectory("protocol-retention")).use { staging ->
                    val cases = RunCases(db, staging, 1_000_000, rows)
                    val why = WhyNot(db, { null }, decisions, Duration.ofSeconds(20), staging, rows)
                    for ((what, read) in listOf<Pair<String, () -> Any?>>(
                        "case" to { cases.of(run) },
                        "why" to { why.of(run, "verdict", """{"block_id": 1}""") },
                    )) {
                        withClue(what) {
                            shouldThrow<AutomationException> { read() }.code shouldBe ErrorCode.PROTOCOL_EXPIRED
                        }
                    }
                }
            }
        }

        "the first start with this version counts as a new number: nothing goes for seven days" {
            val run = run()
            val first = ended.plus(Duration.ofDays(1_000))
            clock.now = first
            val retention = ProtocolRetention(db, clock, DAYS)
            retention.begin()
            for (day in listOf(0L, 6L)) {
                ran(first.plus(Duration.ofDays(day)))
                withClue("day $day") { retention.pass() shouldBe 0 }
            }
            ran(first.plus(ProtocolRetention.STANDS).minus(1, ChronoUnit.MICROS))
            retention.pass() shouldBe 0
            // A replica that starts meanwhile with the same number does not begin the week anew.
            ProtocolRetention(db, clock, DAYS).begin()
            entries(run) shouldBe 1
            ran(first.plus(ProtocolRetention.STANDS))
            retention.pass() shouldBe 1
            entries(run) shouldBe 0
        }

        "a wrong number that is put right within the week deletes nothing, and the right one stands for a week again" {
            val old = run()
            val young = run(over)
            standing()
            val wrong = over.plus(Duration.ofDays(5))
            ran(wrong)
            val four = ProtocolRetention(db, clock, 4).also { it.begin() }
            four.pass() shouldBe 0
            ran(wrong.plus(Duration.ofDays(6)))
            four.pass() shouldBe 0
            val right = ProtocolRetention(db, clock, DAYS).also { it.begin() }
            right.pass() shouldBe 0
            withClue("the wrong number's week is over, and the right one's is not") {
                ran(wrong.plus(Duration.ofDays(8)))
                four.pass() shouldBe 0
                right.pass() shouldBe 0
            }
            listOf(old, young).map(::entries) shouldBe listOf(1, 1)
            ran(wrong.plus(Duration.ofDays(13)))
            right.pass() shouldBe 1
            listOf(old, young).map(::entries) shouldBe listOf(0, 1)
        }

        "a number stands on the days on which a replica ran: a longer gap than a day moves its week by the gap" {
            val first = ended.plus(Duration.ofDays(1_000))
            val hour = Duration.ofHours(1)
            val day = Duration.ofDays(1)
            for ((off, long, moved) in listOf(
                Triple(day.multipliedBy(3), hour, false),
                Triple(day.multipliedBy(3), day, false),
                Triple(day.multipliedBy(3), day.plusSeconds(1), true),
                Triple(day, day.multipliedBy(14), true),
                Triple(day.multipliedBy(6), day.multipliedBy(2), true),
            )) {
                // Whichever comes first after the gap, the protocols or what is kept as long as one.
                for ((again, other) in listOf(true to true, true to false, false to true, false to false)) {
                    val how = if (again) "a new start" else "the same replica goes on"
                    val looks = if (other) "the other rows" else "the protocols"
                    withClue("off after $off for $long, $how, $looks first") {
                        execute("DELETE FROM automation.protocol_retention")
                        val run = run()
                        clock.now = first
                        var retention = ProtocolRetention(db, clock, DAYS).also { it.begin() }
                        ran(first.plus(off))
                        retention.pass() shouldBe 0

                        clock.now = first.plus(off).plus(long)
                        val goes = first.plus(ProtocolRetention.STANDS).plus(if (moved) long else Duration.ZERO)
                        if (again) {
                            retention = ProtocolRetention(db, clock, DAYS)
                            logged { retention.begin() }.single() shouldContain "$goes".substringBefore('T')
                        }

                        fun others() = retention.whenItStands { _, _ -> 1 }
                        if (other) others() shouldBe 0
                        retention.pass() shouldBe 0
                        others() shouldBe 0
                        ran(goes.minus(1, ChronoUnit.MICROS))
                        retention.pass() shouldBe 0
                        others() shouldBe 0
                        entries(run) shouldBe 1
                        ran(goes)
                        others() shouldBe 1
                        retention.pass() shouldBe 1
                    }
                }
            }
        }

        "the ledger keeps once an hour that a replica ran, and one that was off moves nothing while another one ran" {
            val run = run()
            val first = ended.plus(Duration.ofDays(1_000))
            clock.now = first
            val stays = ProtocolRetention(db, clock, DAYS).also { it.begin() }
            ProtocolRetention(db, clock, DAYS).begin()

            fun row() = LedgerTestDb.everything().getValue("protocol_retention").single()
            val begun = row()
            clock.now = first.plus(Duration.ofMinutes(59))
            stays.pass() shouldBe 0
            row() shouldBe begun
            clock.now = first.plus(Duration.ofMinutes(60))
            stays.pass() shouldBe 0
            row().getValue("seen") shouldNotBe begun.getValue("seen")
            row() - "seen" shouldBe begun - "seen"

            // No help of the test's here: what the replica itself writes carries the number through the week.
            for (day in 1L..6L) {
                clock.now = first.plus(Duration.ofDays(day))
                withClue("day $day") { stays.pass() shouldBe 0 }
            }
            clock.now = first.plus(ProtocolRetention.STANDS)
            val back = ProtocolRetention(db, clock, DAYS).also { it.begin() }
            back.pass() shouldBe 1
            entries(run) shouldBe 0
        }

        "a replica whose number is not the ledger's says so each day, with both numbers, and carries no other's week" {
            repeat(2) { run() }
            val before = standing()
            val roll = ended.plus(Duration.ofDays(1_000))
            ran(roll)
            val after = ProtocolRetention(db, clock, 60)
            logged { after.begin() }.single().let {
                for (word in listOf("$DAYS days", "60 days")) it shouldContain word
            }
            for (day in 1L..14L) {
                clock.now = roll.plus(Duration.ofDays(day))
                withClue("day $day") {
                    logged { repeat(3) { before.pass() shouldBe 0 } }.single().let {
                        for (word in listOf("$DAYS days", "60 days", "deletes nothing")) it shouldContain word
                    }
                }
            }
            withClue("nobody ran with 60 days since the first of these days, so its week begins now") {
                val goes = day(clock.now.plus(ProtocolRetention.STANDS))
                logged { after.pass() shouldBe 0 }.single() shouldContain goes
            }
        }

        "two replicas that start in the same moment on a ledger without a number both start, and one number is there" {
            for (other in listOf(DAYS, 60L)) {
                withClue("$DAYS and $other days") {
                    execute("DELETE FROM automation.protocol_retention")
                    holding { holder ->
                        // Both can look, and neither can write before the other one has looked.
                        holder.exec("LOCK TABLE automation.protocol_retention IN SHARE MODE")
                        val starts =
                            listOf(DAYS, other).map { days ->
                                CompletableFuture.supplyAsync { ProtocolRetention(db, clock, days).begin() }
                            }
                        waiting(2)
                        holder.commit()
                        starts.forEach { it.get(20, TimeUnit.SECONDS) }
                    }
                    LedgerTestDb.everything().getValue("protocol_retention") shouldHaveSize 1
                }
            }
        }

        "while a number is put right the next portion waits, and then nothing goes by the wrong one" {
            val run = run()
            val retention = standing()
            ran(over)
            holding { holder ->
                val now = over.atOffset(ZoneOffset.UTC)
                holder.exec("UPDATE automation.protocol_retention SET days = 400, since = ?", now) shouldBe 1
                val pass = CompletableFuture.supplyAsync { retention.pass() }
                waiting(1)
                holder.commit()
                pass.get(20, TimeUnit.SECONDS) shouldBe 0
            }
            entries(run) shouldBe 1
        }

        "a refused request goes by the same number, and by none that does not stand" {
            fun refused(at: Instant) =
                execute(
                    "INSERT INTO automation.admission_refusals (principal, code, at) VALUES ('maya', 'bad-request', ?)",
                    at.atOffset(ZoneOffset.UTC),
                )
            refused(ended)
            refused(ended.plus(1, ChronoUnit.MICROS))

            fun ProtocolRetention.refusals(): Int = whenItStands(AdmissionRefusals(db)::purge)
            standing()
            ran(ended.plus(Duration.ofDays(5)))
            val four = ProtocolRetention(db, clock, 4).also { it.begin() }
            withClue("a wrong number, from its first moment") { four.refusals() shouldBe 0 }
            val right = ProtocolRetention(db, clock, DAYS).also { it.begin() }
            ran(over.minus(1, ChronoUnit.MICROS))
            withClue("a replica with the wrong one that stayed") { four.refusals() shouldBe 0 }
            right.refusals() shouldBe 0
            ran(over)
            right.refusals() shouldBe 1
            right.refusals() shouldBe 0
        }

        "while a roll has two numbers no replica deletes by the one that is not the ledger's" {
            val run = run()
            val before = standing()
            ran(over)
            val after = ProtocolRetention(db, clock, 60).also { it.begin() }
            before.pass() shouldBe 0
            after.pass() shouldBe 0
            ran(over.plus(Duration.ofDays(10)))
            withClue("a replica of the old number that stayed") { before.pass() shouldBe 0 }
            withClue("60 days are not over") { after.pass() shouldBe 0 }
            entries(run) shouldBe 1
        }

        "the start says how many protocols are due and from which day they go, and so does each day until then" {
            repeat(3) { run() }
            clock.now = ended.plus(Duration.ofDays(1_000))
            val goes = day(clock.now.plus(ProtocolRetention.STANDS))
            val retention = ProtocolRetention(db, clock, DAYS)
            logged { retention.begin() }.single().let {
                it shouldContain "3 protocols"
                it shouldContain goes
            }
            logged { repeat(3) { retention.pass() } }.shouldBeEmpty()
            ran(clock.now.plus(Duration.ofDays(1)))
            logged { repeat(3) { retention.pass() } }.single() shouldContain goes
            ran(clock.now.plus(Duration.ofDays(6)))
            logged { retention.pass() }.single() shouldContain "3 protocols"
        }

        "20 runs with 500 entries of 8 kB each are deleted in one portion; the time it takes is printed" {
            val runs = List(ProtocolRetention.PORTION) { run() }
            for (id in runs) {
                execute(
                    "INSERT INTO automation.run_protocol (run, section, seq, payload) " +
                        "SELECT ?, 'automation', 1 + g, jsonb_build_object('rows', (SELECT string_agg(" +
                        "md5(random()::text || g || i), '') FROM generate_series(1, 256) i)) " +
                        "FROM generate_series(1, 500) g",
                    id,
                )
            }
            val retention = standing()
            ran(over)
            val began = System.nanoTime()
            retention.pass(Duration.ZERO) shouldBe ProtocolRetention.PORTION
            println("a portion of 20 runs with 10,000 entries: ${(System.nanoTime() - began) / 1_000_000} ms")
            runs.sumOf(::entries) shouldBe 0
        }
    }) {
    private companion object {
        const val DAYS = 30L

        const val CALLBACK =
            "INSERT INTO automation.outbox (run_id, client, address, state, next_at) " +
                "VALUES (?, 'demo-client', 'https://client.example', ?, clock_timestamp())"

        /** A decision of the run that a person is to look at, long after its protocol is gone. */
        const val DRAWN =
            "INSERT INTO automation.review_items " +
                "(run_id, step_path, candidate_hash, candidate, route, rate, drawn_at, kept_until) " +
                "SELECT run_id, step_path, candidate_hash, candidate, route, 1, now(), now() + interval '1 day' " +
                "FROM automation.verdict_rows WHERE run_id = ?"

        /** A read with an output, a decision with a verdict, a write that is done, and a step that fails. */
        val STEPS =
            linkedMapOf(
                "look" to Step("query", write = false) { StepAnswer.Done(buildJsonObject { put("total", 3) }) },
                "verdict" to
                    Step("decide", write = false) {
                        val row =
                            VerdictRow(
                                JsonObject(mapOf("block_id" to JsonPrimitive(1))),
                                0,
                                "active",
                                "the block is active",
                                JsonObject(emptyMap()),
                            )
                        StepAnswer.Done(verdicts = Verdicts("still_blocked", listOf(row)))
                    },
                "release" to
                    Step("call", write = true, retryable = true, operation = "demo.orders.release") {
                        StepAnswer.Done(buildJsonObject { put("rows", 1) })
                    },
                "tell" to Step("query", write = false) { StepAnswer.Failed("it broke", FailureCode.OWN) },
            )

        fun logged(block: () -> Unit): List<String> {
            val logger = LoggerFactory.getLogger(ProtocolRetention::class.java) as Logger
            val seen = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(seen)
            try {
                block()
            } finally {
                logger.detachAppender(seen)
            }
            return seen.list.map { it.formattedMessage }
        }
    }
}

/** The columns of `effects` that go with the protocol. */
private val EMPTIED = setOf("output", "error", "sends")

/** What this ledger is without the protocol of [run]. */
internal fun Map<String, List<JsonObject>>.withoutProtocolOf(run: UUID): Map<String, List<JsonObject>> =
    mapValues { (table, rows) ->
        when (table) {
            "run_protocol", "run_route_rows" -> rows.filterNot { it.text("run") == "$run" }
            "effects" ->
                rows.map { row ->
                    if (row.text("run_id") == "$run") JsonObject(row + EMPTIED.associateWith { JsonNull }) else row
                }
            else -> rows
        }
    }

/** For a comparison: the rows in one order, without the columns that say it of the runs whose protocol is [deleted]. */
internal fun Map<String, List<JsonObject>>.compared(vararg deleted: UUID): Map<String, List<JsonObject>> {
    val marked = deleted.map { "$it" }
    return (this - "protocol_retention").mapValues { (table, rows) ->
        rows
            .map { row ->
                val without = table == "runs" && row.text("id") in marked
                if (without) JsonObject(row - setOf("protocol_deleted_at", "route_history")) else row
            }.sortedBy { "$it" }
    }
}

private fun day(at: Instant): String = at.toString().substringBefore('T')

/** A pool of one connection, which goes back to it as it is. */
private class OneConnection(
    private val c: Connection,
) : DataSource by LedgerTestDb.ready().getDataSource() {
    override fun getConnection(): Connection =
        object : Connection by c {
            override fun close() = Unit
        }
}
