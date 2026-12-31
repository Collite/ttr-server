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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.installAutomationErrors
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
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.StandIns
import org.tatrman.automation.workflow.Step
import org.tatrman.automation.workflow.StepAnswer
import org.tatrman.automation.workflow.VerdictRow
import org.tatrman.automation.workflow.Verdicts
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.text
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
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

        beforeEach {
            LedgerTestDb.reset()
            execute("DELETE FROM automation.protocol_retention")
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

        fun List<JsonObject>.without(vararg names: String) = map { JsonObject(it - names.toSet()) }

        "at its time the protocol goes with what a step answered and met; every other column stays as it was" {
            WorkflowRig.rig(StandIns(STEPS)) { rig ->
                val run = rig.request("r")
                rig.sealed(run).text("status") shouldBe "failed"
                rig.end(run)
                execute(
                    "UPDATE automation.effects SET sends = '{\"neverLeft\": 0, \"told\": {\"1\": \"no_answer\"}}' " +
                        "WHERE run_id = ? AND write",
                    run,
                )
                execute(CALLBACK, run, "delivered")
                val before = KEPT.associateWith { stored(it, run) }
                before.values.forEach { it.shouldNotBeEmpty() }
                for (column in EMPTIED) {
                    withClue("$column has something to lose") {
                        before.getValue("effects").any { it.getValue(column) != JsonNull } shouldBe true
                    }
                }
                val protocol = entries(run)
                val retention = standing()

                clock.now = over.minus(1, ChronoUnit.MICROS)
                retention.pass() shouldBe 0
                entries(run) shouldBe protocol
                KEPT.associateWith { stored(it, run) } shouldBe before

                clock.now = over
                retention.pass() shouldBe 1
                entries(run) shouldBe 0
                marked(run) shouldBe true
                val after = KEPT.associateWith { stored(it, run) }
                after.getValue("runs").without(*MARKS) shouldBe before.getValue("runs").without(*MARKS)
                after.getValue("effects").without(*EMPTIED) shouldBe before.getValue("effects").without(*EMPTIED)
                after.getValue("effects").forEach { row -> EMPTIED.forEach { row.getValue(it) shouldBe JsonNull } }
                (KEPT - "runs" - "effects").forEach { after.getValue(it) shouldBe before.getValue(it) }
                withClue("a second pass finds nothing") { retention.pass() shouldBe 0 }
            }
        }

        "a run that has not ended keeps its protocol, however old it is" {
            val open = listOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED).map { run(null, it) }
            val closed = run()
            val retention = standing()
            clock.now = ended.plus(Duration.ofDays(1_000))
            retention.pass() shouldBe 1
            open.map(::entries) shouldBe listOf(1, 1, 1)
            entries(closed) shouldBe 0
        }

        "a callback that is still to be sent keeps the protocol, for its attempts are written there" {
            val pending = run().also { execute(CALLBACK, it, "pending") }
            val sent = listOf("delivered", "undelivered").map { state -> run().also { execute(CALLBACK, it, state) } }
            val retention = standing()
            clock.now = over
            retention.pass() shouldBe 2
            entries(pending) shouldBe 1
            sent.map(::entries) shouldBe listOf(0, 0)
            execute("UPDATE automation.outbox SET state = 'undelivered' WHERE run_id = ?", pending)
            retention.pass() shouldBe 1
            entries(pending) shouldBe 0
        }

        "a pass goes on until nothing is due, and when its time is over it ends after the portion in hand" {
            // The older one goes first.
            val runs = List(45) { run(ended.plusSeconds(it.toLong())) }
            val retention = standing()
            clock.now = over.plusSeconds(60)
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
            clock.now = over
            both.map { CompletableFuture.supplyAsync { it.pass() } }.sumOf { it.get() } shouldBe 45
            runs.sumOf(::entries) shouldBe 0
        }

        "a run whose row somebody holds is passed over without a wait, and is taken the next time" {
            val runs = List(3) { run() }
            val retention = standing()
            clock.now = over
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { holder ->
                holder.autoCommit = false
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
            clock.now = over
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
            clock.now = over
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
                clock.now = over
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
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(StatusPages) { installAutomationErrors() }
                        install(Authentication) {
                            val keys = HttpJwksKeySource(realm.jwksUrl)
                            AutomationBearerProvider.register(
                                this,
                                CallerVerifier(JwksBearerVerifier(keys, issuer = TestRealm.ISSUER)),
                            )
                        }
                        val read = ProtocolRecorder(Ledger(Duration.ofMinutes(30), clock, Duration.ofDays(days)))
                        routing { authenticate(AUTOMATION_AUTH) { protocolRoutes(read, setOf("ops")) } }
                    }
                    val response = client.get("/automation/runs/$run/protocol") { bearerAuth(operator) }
                    answer = response.status to response.bodyAsText()
                }
                return checkNotNull(answer)
            }

            // The number stands wrong for a while: the way is closed, and it opens again whole.
            ask(4, ended.plus(Duration.ofDays(5))).first shouldBe HttpStatusCode.Gone
            ask(DAYS, ended.plus(Duration.ofDays(5))).let { (status, text) ->
                status shouldBe HttpStatusCode.OK
                Json.decodeFromString<ProtocolDocument>(text) shouldBe whole
            }

            clock.now = over
            retention.pass() shouldBe 1
            for ((what, days, now) in listOf(
                Triple("as it is", DAYS, over),
                Triple("a replica whose clock is behind", DAYS, over.minusSeconds(5)),
                Triple("a number that was raised later", 400L, over),
            )) {
                withClue(what) {
                    val (status, text) = ask(days, now)
                    status shouldBe HttpStatusCode.Gone
                    text shouldContain "protocol-expired"
                    text shouldContain "deleted on ${over.toString().substringBefore('T')}"
                }
            }
            withClue("whoever asked for the time just before the deletion does not get empty sections either") {
                clock.now = over.minusSeconds(5)
                runCatching { ledger.readProtocol(run) }.exceptionOrNull() shouldNotBe null
            }
        }

        "the first start with this version counts as a new number: nothing goes for seven days" {
            val run = run()
            val first = ended.plus(Duration.ofDays(1_000))
            clock.now = first
            val retention = ProtocolRetention(db, clock, DAYS)
            retention.begin()
            for (day in listOf(0L, 6L)) {
                clock.now = first.plus(Duration.ofDays(day))
                withClue("day $day") { retention.pass() shouldBe 0 }
            }
            clock.now = first.plus(ProtocolRetention.STANDS).minus(1, ChronoUnit.MICROS)
            retention.pass() shouldBe 0
            // A replica that starts meanwhile with the same number does not begin the week anew.
            ProtocolRetention(db, clock, DAYS).begin()
            entries(run) shouldBe 1
            clock.now = first.plus(ProtocolRetention.STANDS)
            retention.pass() shouldBe 1
            entries(run) shouldBe 0
        }

        "a wrong number that is put right within the week deletes nothing, and the right one stands for a week again" {
            val old = run()
            val young = run(over)
            standing()
            val wrong = over.plus(Duration.ofDays(5))
            clock.now = wrong
            val four = ProtocolRetention(db, clock, 4).also { it.begin() }
            four.pass() shouldBe 0
            clock.now = wrong.plus(Duration.ofDays(6))
            four.pass() shouldBe 0
            val right = ProtocolRetention(db, clock, DAYS).also { it.begin() }
            right.pass() shouldBe 0
            withClue("the wrong number's week is over, and the right one's is not") {
                clock.now = wrong.plus(Duration.ofDays(8))
                four.pass() shouldBe 0
                right.pass() shouldBe 0
            }
            listOf(old, young).map(::entries) shouldBe listOf(1, 1)
            clock.now = wrong.plus(Duration.ofDays(13))
            right.pass() shouldBe 1
            listOf(old, young).map(::entries) shouldBe listOf(0, 1)
        }

        "while a roll has two numbers no replica deletes by the one that is not the ledger's" {
            val run = run()
            val before = standing()
            clock.now = over
            val after = ProtocolRetention(db, clock, 60).also { it.begin() }
            before.pass() shouldBe 0
            after.pass() shouldBe 0
            clock.now = over.plus(Duration.ofDays(10))
            withClue("a replica of the old number that stayed") { before.pass() shouldBe 0 }
            withClue("60 days are not over") { after.pass() shouldBe 0 }
            entries(run) shouldBe 1
        }

        "the start says how many protocols are due and from which day they go, and so does each day until then" {
            repeat(3) { run() }
            clock.now = ended.plus(Duration.ofDays(1_000))
            val goes = clock.now.plus(ProtocolRetention.STANDS).toString().substringBefore('T')
            val retention = ProtocolRetention(db, clock, DAYS)
            logged { retention.begin() }.single().let {
                it shouldContain "3 protocols"
                it shouldContain goes
            }
            logged { repeat(3) { retention.pass() } }.shouldBeEmpty()
            clock.now = clock.now.plus(Duration.ofDays(1))
            logged { repeat(3) { retention.pass() } }.single() shouldContain goes
            clock.now = clock.now.plus(Duration.ofDays(6))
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
            clock.now = over
            val began = System.nanoTime()
            retention.pass(Duration.ZERO) shouldBe ProtocolRetention.PORTION
            println("a portion of 20 runs with 10,000 entries: ${(System.nanoTime() - began) / 1_000_000} ms")
            runs.sumOf(::entries) shouldBe 0
        }
    }) {
    private companion object {
        const val DAYS = 30L

        /** Whose rows stay. */
        val KEPT = listOf("runs", "effects", "verdict_rows", "outbox")

        /** The columns of `effects` that go with the protocol. */
        val EMPTIED = arrayOf("output", "error", "sends")

        /** The columns of `runs` that say it. */
        val MARKS = arrayOf("protocol_deleted_at", "route_history")

        const val CALLBACK =
            "INSERT INTO automation.outbox (run_id, client, address, state, next_at) " +
                "VALUES (?, 'demo-client', 'https://client.example', ?, clock_timestamp())"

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

/** A pool of one connection, which goes back to it as it is. */
private class OneConnection(
    private val c: Connection,
) : DataSource by LedgerTestDb.ready().getDataSource() {
    override fun getConnection(): Connection = object : Connection by c {
        override fun close() = Unit
    }
}
