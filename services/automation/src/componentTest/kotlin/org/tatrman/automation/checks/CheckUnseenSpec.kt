// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.tatrman.automation.api.DecisionReaders
import org.tatrman.automation.api.PieceReaders
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.api.RoleGate
import org.tatrman.automation.api.caseRoutes
import org.tatrman.automation.api.graphRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.instanceRoutes
import org.tatrman.automation.api.protocolRoutes
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.RetentionConfig
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.ledger.NoSuchRun
import org.tatrman.automation.ledger.StagingRetention
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.workflow.Instances
import org.tatrman.automation.workflow.KeptRows
import org.tatrman.automation.workflow.RunCases
import org.tatrman.automation.workflow.RunRef
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.asCaller
import org.tatrman.automation.workflow.text
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Path
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A check's run is a run of the engine, and nobody who looks at runs sees it. */
class CheckUnseenSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val operator = realm.service("operations", listOf(OPS))

        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
            dir.withCases(
                "workflow",
                "release_each",
                goldenCase(
                    "a credit block",
                    """{"workflow": "release_each", "requestId": "case-1", "origin": "case-origin", "key": {"order": 3}}""",
                    """{"blocks": {"rows": [{"block_id": 5, "block_type": "credit"}]}}""",
                    """{"status": "failed", "rounds": [{"step": "per_block", "round": 0, "outcome": "failed"}]}""",
                ),
            )
        }
        afterEach {
            dir.toFile().deleteRecursively()
            OwnStores.clear()
        }

        /** Holds the check in its first step, until [go]. */
        class Held(
            private val own: StagingStore = OwnStores.next(),
        ) : StagingStore by own {
            val at = CountDownLatch(1)
            val go = CountDownLatch(1)

            override fun putIfAbsent(
                path: String,
                bytes: ByteArray,
            ): Boolean {
                at.countDown()
                go.await(60, TimeUnit.SECONDS)
                return own.putIfAbsent(path, bytes)
            }
        }

        /** [block] with a check that is under way, and then with the same one after its end. */
        fun looked(block: (CheckRig, UUID, ended: Boolean) -> Unit) {
            val held = Held()
            CheckRig(dir, staging = held).use { rig ->
                val check = rig.checks.ask(WorkflowRig.CALLER, "main", listOf("workflow:release_each"))
                val run =
                    try {
                        held.at.await(60, TimeUnit.SECONDS) shouldBe true
                        rig.runs().single().also { block(rig, it, false) }
                    } finally {
                        held.go.countDown()
                    }
                rig.done(check).passed() shouldBe mapOf("a credit block" to JsonPrimitive(true))
                block(rig, run, true)
            }
        }

        "its row names no client, no request, no callback, no credential, and a world that nobody has" {
            looked { rig, run, ended ->
                val names =
                    listOf(
                        "client",
                        "request_id",
                        "origin",
                        "callback_address",
                        "credential",
                        "slot",
                        "slot_subject",
                        "deployment",
                        "caller_subject",
                    )
                val row =
                    rig.replica.rig
                        .rows("SELECT ${names.joinToString()} FROM automation.runs WHERE id = ?", run) { r ->
                            names.associateWith { r.getString(it) }
                        }.single()
                withClue("ended $ended") { row.filterValues { it != null } shouldBe emptyMap() }
                rig.replica.rig
                    .rows("SELECT kind, dry_run, world FROM automation.runs WHERE id = ?", run) {
                        Triple(it.getString(1), it.getBoolean(2), it.getString(3))
                    }.single()
                    .let { (kind, dry, world) ->
                        kind to dry shouldBe ("check" to true)
                        // A world of the model is a name of its language, and this is none.
                        Regex("[A-Za-z_][A-Za-z0-9_.]*").matches(world) shouldBe false
                    }
            }
        }

        "the ledger refuses a check with an address, a credential or a slot, and one that is not dry" {
            looked { rig, run, ended ->
                if (!ended) return@looked
                for (set in listOf(
                    "callback_address = 'https://shop.example/done'",
                    "credential = 'TTR_CONN_AUTOMATION'",
                    "slot = 'model/maya/1', slot_issuer = 'i', slot_subject = 's'",
                    "client = 'chat', request_id = 'one'",
                    "dry_run = false",
                )) {
                    withClue(set) {
                        val refused =
                            shouldThrow<SQLException> {
                                rig.replica.rig.execute("UPDATE automation.runs SET $set WHERE id = ?", run)
                            }
                        refused.sqlState shouldBe "23514"
                    }
                }
            }
        }

        "nobody reads it or cancels it as a request, by its id or by what its case was asked with" {
            looked { rig, run, _ ->
                val unknown = RequestErrorCode.REQUEST_UNKNOWN
                val runs = rig.replica.rig.runs
                for (ref in listOf(RunRef.ByRun("$run"), RunRef.ByRequest("case-1"))) {
                    shouldThrow<RequestRefused> { runs.read(WorkflowRig.CALLER, ref) }.code shouldBe unknown
                    shouldThrow<RequestRefused> { runs.cancel(WorkflowRig.CALLER, ref) }.code shouldBe unknown
                }
                rig.replica.rig
                    .rows("SELECT cancel_requested_at IS NULL FROM automation.runs WHERE id = ?", run) {
                        it.getBoolean(1)
                    }.single() shouldBe true
            }
        }

        "the request that its case was made from can be made anew: the check has not taken its id" {
            CheckRig(dir).use { rig ->
                rig.checked("workflow:release_each")
                val asked =
                    """{"workflow": "release_each", "requestId": "case-1", "key": {"order": 3}, "dryRun": true}"""
                val run =
                    rig.replica.rig.runs
                        .request(WorkflowRig.CALLER, asked)
                        .id
                (run in rig.runs()) shouldBe false
            }
        }

        "it is in no list of instances, in no list of runs, and is no case or protocol for an operator" {
            looked { rig, run, ended ->
                val db = rig.replica.rig.db
                val instances = Instances(db)
                withClue("ended $ended") {
                    instances.page(Instances.Filter(), null, 50).let {
                        it.getValue("instances").jsonArray.shouldBeEmpty()
                        "$it" shouldNotContain "$run"
                    }
                    for (state in Instances.State.entries) {
                        "${instances.page(Instances.Filter(state = state), null, 50)}" shouldNotContain "$run"
                    }
                    instances.of(run) shouldBe null
                    RunCases(db, rig.staging, 1_000_000, KeptRows { null }).of(run) shouldBe null
                    val ledger = Ledger(Duration.ofMinutes(30))
                    // The roles of an operator open every protocol, and this one has the rows of a case.
                    shouldThrow<NoSuchRun> { ledger.readProtocol(run) }
                    for (subject in listOf("check", checkNotNull(WorkflowRig.CALLER.sub))) {
                        ledger.listRuns(subject).shouldBeEmpty()
                        shouldThrow<NoSuchRun> { ledger.readProtocol(run, subject) }
                    }
                }
            }
        }

        /** What the operators' routes answer on [run] at the time of [clock]: the status and the code, by the route. */
        fun CheckRig.asked(
            run: UUID,
            clock: Clock,
        ): Map<String, String> {
            val answers = mutableMapOf<String, String>()
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    val db = replica.rig.db
                    val bundles = replica.bundles
                    val roles = setOf(OPS)
                    val gate = RoleGate({ bundles.served }, verifier)
                    val readers = DecisionReaders(roles, gate)
                    val protocol = ProtocolRecorder(Ledger(Duration.ofMinutes(30), clock, Duration.ofDays(400)))
                    routing {
                        authenticate(AUTOMATION_AUTH) {
                            protocolRoutes(protocol, roles, gate)
                            caseRoutes(RunCases(db, staging, 1_000_000, KeptRows { null }), protocol, readers)
                            instanceRoutes(Instances(db), roles, gate)
                            graphRoutes(PieceReaders(bundles, db, roles, gate, readers))
                        }
                    }
                }
                for ((route, path) in mapOf(
                    "protocol" to "runs/$run/protocol",
                    "case" to "requests/$run/case",
                    "instance" to "instances/$run",
                    "graph" to "workflows/release_each/graph?runId=$run",
                )) {
                    val got = client.get("/automation/$path") { bearerAuth(operator) }
                    val error = json(got.bodyAsText())["error"] as? JsonObject
                    answers[route] = "${got.status.value} ${error?.text("code")}"
                }
            }
            return answers
        }

        "by its id an operator hears of it what they hear of a run that nobody made, also long after its end" {
            val nobodys =
                mapOf(
                    "protocol" to "403 identity",
                    "case" to "403 identity",
                    "instance" to "404 request_unknown",
                    "graph" to "404 request_unknown",
                )
            looked { rig, run, ended ->
                // After the days that a protocol is shown for, it is not "expired": that would say that there was one.
                for (days in listOf(0L, 500L)) {
                    val clock = Clock.fixed(Instant.now().plus(Duration.ofDays(days)), ZoneOffset.UTC)
                    withClue("ended $ended, $days days later") {
                        rig.asked(UUID.randomUUID(), clock) shouldBe nobodys
                        rig.asked(run, clock) shouldBe nobodys
                    }
                }
            }
        }

        "the sweeps of old runs leave a check to the engine while it runs, and count none" {
            looked { rig, run, ended ->
                rig.replica.rig.execute(
                    "UPDATE automation.runs SET started_at = started_at - interval '1 day' WHERE id = ?",
                    run,
                )
                val ledger = Ledger(Duration.ofMinutes(30))
                withClue("ended $ended") {
                    ledger.abandonExpiredRuns().shouldBeEmpty()
                    ledger.countAbandoned() shouldBe 0
                }
                if (!ended) {
                    rig.replica.rig.execute("UPDATE automation.runs SET status = 'waiting' WHERE id = ?", run)
                    ledger.failWaitingRuns().shouldBeEmpty()
                    rig.replica.rig.execute("UPDATE automation.runs SET status = 'running' WHERE id = ?", run)
                }
            }
        }

        "a running check keeps its bundle's files and its staged rows; one that has ended keeps neither" {
            looked { rig, run, ended ->
                val later = Instant.now().plusSeconds(3600)
                val bundle = checkNotNull(rig.replica.pinned(run))
                // Another commit is served, and nothing but the check needs the first.
                if (!ended) rig.next()
                (bundle in LedgerBundles().deleteUnusedFiles(later)) shouldBe ended
                // A day later, but for the time that the case still has.
                val clock = Clock.fixed(Instant.now().plus(Duration.ofHours(24)).plusSeconds(1), ZoneOffset.UTC)
                val due = StagingRetention(RetentionConfig(24, 1, 400), clock).candidates()
                withClue("ended $ended") { due shouldBe if (ended) listOf(run) else emptyList() }
            }
        }

        "it takes no place that a live decision has, and teaches the service nothing of how large one is" {
            dir.withCases(
                "recipe",
                "line_fits",
                goldenCase(
                    "few",
                    """{"recipe": "line_fits", "key": {}}""",
                    """{"decide": {"reads": {"p_928e114d": [{"line_id": 1, "quantity": 5, "item": 1}],
                        "p_6a0e5d27": [{"line_id": 1, "low": 6, "high": 9}]}}}""",
                    """{"status": "done"}""",
                ),
            )
            CheckRig(dir).use { rig ->
                // While somebody holds the place of the large decisions, a check waits for it as every run does.
                val place =
                    checkNotNull(
                        rig.replica.rig.engine
                            .tryLargePlace("a spec"),
                    )
                val check = rig.checks.ask(WorkflowRig.CALLER, "main", listOf("recipe:line_fits"))
                Thread.sleep(1_500)
                rig.read(check).text("state") shouldBe "running"
                place.close()
                rig.done(check).passed() shouldBe mapOf("few" to JsonPrimitive(true))
                // The first live decision over all candidates is still one whose size nobody knows.
                rig.outside.open =
                    PartsDoor(
                        listOf("line_id", "quantity", "item") to listOf(listOf(1L, 5L, 1L)),
                        listOf("line_id", "low", "high") to listOf(listOf(1L, 6L, 9L)),
                    )
                val again =
                    checkNotNull(
                        rig.replica.rig.engine
                            .tryLargePlace("a spec"),
                    )
                asCaller {
                    val asked =
                        """{"workflow": "decide_lines", "requestId": "live", "key": {"order": 3}, "dryRun": true}"""
                    val live =
                        rig.replica.rig.runs
                            .request(WorkflowRig.CALLER, asked)
                            .id
                    Thread.sleep(1_500)
                    rig.replica.rig.result(live) shouldBe null
                    again.close()
                    rig.replica.rig
                        .sealed(live)
                        .text("status") shouldBe "done"
                }
            }
        }

        "the engine keeps nothing of a check that has ended" {
            CheckRig(dir).use { rig ->
                rig.checked("workflow:release_each")
                rig.replica.rig.engineIsEmpty()
                rig.runs() shouldHaveSize 1
            }
        }
    })

private const val OPS = "hartland-ops"
