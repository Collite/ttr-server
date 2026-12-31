// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLPathPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.DecisionReaders
import org.tatrman.automation.api.whyRoutes
import org.tatrman.automation.MutableClock
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.BoundedStagingStore
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A recipe that is asked for by itself, from the request to its result, and why a candidate was decided as it was. */
class SingleRecipeSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val caller = checkNotNull(Caller.of(realm.service("process-engine", listOf("hartland-order-desk"))))
        val operator = realm.person("olga", listOf("hartland-ops"))

        lateinit var dir: Path
        lateinit var staging: StagingStore
        beforeEach {
            WorkflowRig.reset()
            staging = LocalStagingStore(Files.createTempDirectory("single-recipe"))
            dir = WorkflowBundles.compiledNow()
            dir.resolve("model/worlds/hero.ttrm").let {
                it.writeText(it.readText().trimEnd().removeSuffix("}") + WORLD + "\n}\n")
            }
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun decisions(
            door: PartsDoor,
            keep: Long = 1_000_000,
        ) = Decisions(door, 1_000, keep, Long.MAX_VALUE)

        fun replica(
            door: PartsDoor,
            name: String = "r0",
            keep: Long = 1_000_000,
            /** Runs before each `let`. */
            held: () -> Unit = {},
        ): BundleReplica {
            val decide = DecideStep(decisions(door, keep), staging, Duration.ofSeconds(60))
            val performers =
                Holding(ServicePerformers(QueryCall(door, emptySet(), staging, 100), CallDefaults(), decide), held)
            return BundleReplica(name, { WorkflowBundles.checkout(dir) }, performers) { bundles ->
                ServedAdmission(
                    { bundles.served },
                    performers,
                    ApprovalReader { _, _, _ -> true },
                    verifier,
                    bundles::previewAt,
                )
            }
        }

        fun served(
            door: PartsDoor,
            keep: Long = 1_000_000,
            block: (BundleReplica) -> Unit,
        ) = replica(door, keep = keep).use {
            it.refresh()
            it.rig.engine.start()
            block(it)
        }

        fun BundleReplica.ask(
            recipe: String,
            key: String,
            id: String = "one",
        ): UUID = rig.runs.request(caller, """{"recipe": "$recipe", "requestId": "$id", "key": $key}""").id

        fun BundleReplica.sealed(run: UUID): JsonObject =
            await("run $run is sealed") { rig.runs.read(caller, RunRef.ByRun("$run")).result }

        fun BundleReplica.decided(
            recipe: String,
            key: String,
            id: String = "one",
        ): Pair<UUID, JsonObject> = ask(recipe, key, id).let { it to sealed(it) }

        "a recipe decides for a key, and the result has its decision and nothing returned" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"), listOf(2L, 20L, "removed")))
            served(door) { b ->
                val (run, result) = b.decided("still_blocked", """{"block_id": 2}""")
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.text("recipe") shouldBe "still_blocked"
                    result.keys shouldNotContain "workflow"
                    result.keys shouldNotContain "returned"
                    result.getValue("key") shouldBe json("""{"block_id": 2}""")
                    result.getValue("decisions") shouldBe
                        json(
                            """[{"step": "decide", "recipe": "still_blocked", "candidate": {"block_id": 2},
                                "route": "not_active", "because": "the block is already removed", "values": {}}]""",
                        )
                    result.getValue("refused") shouldBe json("[]")
                    result.getValue("effects") shouldBe json("[]")
                    result.getValue("failure") shouldBe JsonNull
                }
                b.rig.journal(run) shouldContainExactly listOf("decide finished ok - 1")
                b.pinned(run) shouldBe b.bundles.served!!.id
                b.rig.rows("SELECT recipe, workflow_fp, deployment FROM automation.runs WHERE id = ?", run) { row ->
                    (1..3).map { row.getString(it) }
                } shouldBe
                    listOf(
                        listOf(
                            "still_blocked",
                            b.bundles.served!!
                                .pieces
                                .getValue("still_blocked")
                                .manifest.fingerprints.text,
                            "state",
                        ),
                    )
                val request = b.rig.protocol(run, "request").single()
                request.text("recipe") shouldBe "still_blocked"
                request.keys shouldNotContain "workflow"
                val grant =
                    b.rig
                        .protocol(run, "admission")
                        .single()
                        .getValue("grant")
                grant shouldBe json("""{"who": "role.order_desk", "recipe": "*", "as": "caller"}""")
                b.rig.engineIsEmpty()
            }
        }

        "a value of the verdict is in the result with every digit" {
            val door =
                PartsDoor(
                    listOf("block_id", "order_number", "state", "customer") to listOf(listOf(1L, 10L, "active", 7L)),
                    listOf("block_id", "customer", "invoice_id", "open_amount") to
                        listOf(listOf(1L, 7L, 100L, "90.10".toBigDecimal())),
                )
            served(door) { b ->
                val (_, result) = b.decided("release_payment_block", """{"block_id": 1}""")
                result
                    .getValue("decisions")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("values") shouldBe
                    json("""{"amount_owed": 90.10}""")
            }
        }

        "an empty key decides for every candidate, and one that is refused makes the run partial" {
            val door =
                PartsDoor(
                    LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L), listOf(3L, 5L, 3L)),
                    LIMITS to listOf(listOf(1L, 6L, 9L), listOf(3L, 1L, 2L)),
                )
            served(door) { b ->
                val (run, result) = b.decided("line_fits", "{}")
                withClue("$result") {
                    result.text("status") shouldBe "partial"
                    result.keys shouldNotContain "returned"
                    result.getValue("decisions").jsonArray.map { it.jsonObject.text("route") } shouldContainExactly
                        listOf("short", "over")
                    result.getValue("refused") shouldBe
                        json(
                            """[{"step": "decide", "candidate": {"line_id": 2}, "reason": "missing_input",
                                 "names": ["low", "high"]}]""",
                        )
                }
                b.rig.rows("SELECT count(*) FROM automation.verdict_rows WHERE run_id = ?", run) {
                    it.getInt(1)
                } shouldBe listOf(3)
            }
        }

        "nothing of it is staged, so its verdicts may be more than a staged set may have" {
            val rows = (1L..500L).map { listOf(it, it, "active") }
            // Every write to it would be refused.
            staging = BoundedStagingStore(LocalStagingStore(Files.createTempDirectory("single-recipe")), 1)
            served(PartsDoor(BLOCKS to rows)) { b ->
                val (run, result) = b.decided("still_blocked", "{}")
                result.text("status") shouldBe "done"
                b.rig.rows("SELECT count(*) FROM automation.verdict_rows WHERE run_id = ?", run) {
                    it.getInt(1)
                } shouldBe listOf(500)
            }
        }

        "an empty key with no candidate at all is done, with nothing decided" {
            served(PartsDoor(LINES to emptyList(), LIMITS to emptyList())) { b ->
                val (_, result) = b.decided("line_fits", "{}")
                result.text("status") to result.getValue("decisions") shouldBe ("done" to json("[]"))
            }
        }

        "a candidate that is refused, and one that is not there, fail the run, each by its own kind" {
            served(PartsDoor(LINES to listOf(listOf(2L, 5L, 2L)), LIMITS to emptyList())) { b ->
                for ((line, kind) in listOf(2 to "refused_candidate", 9 to "no_candidate")) {
                    val (_, result) = b.decided("line_fits", """{"line_id": $line}""", "$line")
                    withClue("$result") {
                        result.text("status") shouldBe "failed"
                        val failure = result.getValue("failure").jsonObject
                        failure.text("kind") to failure.text("step") shouldBe (kind to "decide")
                    }
                }
            }
        }

        "a table in which every matching row counts gives each of them, for a key and without one" {
            served(PartsDoor(BLOCKS to listOf(listOf(1L, 95000L, "active")))) { b ->
                for (key in listOf("""{"block_id": 1}""", "{}")) {
                    withClue(key) {
                        val (_, result) = b.decided("notify_block", key, "of ${key.length}")
                        result.text("status") shouldBe "done"
                        result.getValue("decisions").jsonArray.map { it.jsonObject.text("route") } shouldContainExactly
                            listOf("desk", "warehouse", "export")
                    }
                }
            }
        }

        "the same request id gives the same run, and another content is a conflict" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(door) { b ->
                val (run, result) = b.decided("still_blocked", """{"block_id": 1}""")
                val again =
                    b.rig.runs.request(
                        caller,
                        """{"recipe": "still_blocked", "requestId": "one", "key": {"block_id": 1.0}}""",
                    )
                again.id to again.result shouldBe (run to result)
                for (other in listOf(
                    """"recipe": "still_blocked", "key": {"block_id": 2}""",
                    """"workflow": "still_blocked", "key": {"block_id": 1}""",
                )) {
                    refusal { b.rig.runs.request(caller, """{$other, "requestId": "one"}""") } shouldBe
                        "request_id_conflict"
                }
                door.asked.size shouldBe 1
            }
        }

        "a decision interrupted on one instance is made on another that has not seen the bundle's commit" {
            val rows = BLOCKS to listOf(listOf(1L, 10L, "active"))
            val held = PartsDoor(rows)
            val reading = CountDownLatch(1)
            val go = CountDownLatch(1)
            replica(PartsDoor(rows), "r1").use { b ->
                held.onRead = {
                    reading.countDown()
                    b.rig.execute(
                        "UPDATE engine.act_ru_job SET lock_owner_ = NULL, lock_exp_time_ = NULL WHERE type_ <> 'timer'",
                    )
                    go.await(60, TimeUnit.SECONDS)
                }
                replica(held).use { a ->
                    a.refresh()
                    a.rig.engine.start()
                    try {
                        val run = a.ask("still_blocked", """{"block_id": 1}""")
                        reading.await(20, TimeUnit.SECONDS) shouldBe true
                        b.rig.engine.start()
                        val result =
                            await("the other instance ends the run", Duration.ofSeconds(40)) {
                                b.rig.runs
                                    .read(caller, RunRef.ByRun("$run"))
                                    .result
                            }
                        result.text("status") shouldBe "done"
                        result.getValue("decisions").jsonArray.size shouldBe 1
                        b.steps(run).single() shouldBe "decide r1 decide -"
                    } finally {
                        go.countDown()
                    }
                }
            }
        }

        val window = Duration.ofDays(30)
        val clock = MutableClock(Instant.now())
        beforeEach { clock.now = Instant.now() }

        var retryAfter: String? = null

        /** `status code` and the body of a `why`; its `Retry-After` is in [retryAfter]. */
        fun BundleReplica.why(
            door: PartsDoor,
            run: Any,
            key: String?,
            path: String = "decide",
            token: String = operator,
            rows: KeptRows = KeptRows { null },
        ): Pair<String, JsonObject> {
            lateinit var answer: Pair<String, JsonObject>
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    val protocol = ProtocolRecorder(Ledger(Duration.ofMinutes(30), clock, window))
                    val why = WhyNot(rig.db, bundles::bundle, decisions(door), Duration.ofSeconds(20), staging, rows)
                    routing {
                        authenticate(
                            AUTOMATION_AUTH,
                        ) { whyRoutes(why, protocol, DecisionReaders(setOf("hartland-ops"), ownRoles(verifier))) }
                    }
                }
                val got =
                    client.get("/automation/runs/$run/steps/${path.encodeURLPathPart()}/why") {
                        bearerAuth(token)
                        key?.let { parameter("key", it) }
                    }
                val body = json(got.bodyAsText()).jsonObject
                val code = (body["error"] as? JsonObject)?.text("code").orEmpty()
                retryAfter = got.headers["Retry-After"]
                answer = "${got.status.value} $code".trim() to body
            }
            return answer
        }

        "why: the verdict of the record, every row with the first cell that failed, and nothing is read" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"), listOf(2L, 20L, "removed")))
            served(door) { b ->
                val (run, _) = b.decided("still_blocked", """{"block_id": 2}""")
                val (status, why) = b.why(door, run, """{ "block_id" : 2.0 }""")
                withClue("$why") {
                    status shouldBe "200"
                    why.keys shouldBe setOf("run", "step", "key", "decisions", "refused", "explain")
                    why.text("run") to why.text("step") shouldBe ("$run" to "decide")
                    why.getValue("key") shouldBe json("""{"block_id": 2}""")
                    why.getValue("decisions") shouldBe
                        json(
                            """[{"recipe": "still_blocked", "candidate": {"block_id": 2}, "route": "not_active",
                                "because": "the block is already removed", "values": {}}]""",
                        )
                    why.getValue("refused") shouldBe json("[]")
                    val table =
                        why
                            .getValue("explain")
                            .jsonObject
                            .getValue("tables")
                            .jsonArray
                            .single()
                            .jsonObject
                    table.text("table") shouldBe "block_state"
                    val row =
                        table
                            .getValue(
                                "rows",
                            ).jsonArray
                            .map { it.jsonObject }
                            .first { it.text("fired") == "false" }
                    row.getValue("failed").jsonObject.text("actual") shouldContain "removed"
                    b.rig
                        .protocol(run)
                        .single()
                        .getValue("explain")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("explain") shouldBe why.getValue("explain")
                }
                door.asked.size shouldBe 1
            }
        }

        "why: a candidate that was refused has no route, and the step of a workflow answers as a recipe's own does" {
            val door = PartsDoor(LINES to listOf(listOf(2L, 5L, 2L)), LIMITS to emptyList())
            served(door) { b ->
                val (run, _) = b.decided("line_fits", """{"line_id": 2}""")
                val (status, why) = b.why(door, run, """{"line_id": 2}""")
                status to why.getValue("decisions") shouldBe ("200" to json("[]"))
                why.getValue("refused") shouldBe
                    json("""[{"candidate": {"line_id": 2}, "reason": "missing_input", "names": ["low", "high"]}]""")
                val ofWorkflow =
                    b.rig.runs
                        .request(caller, """{"workflow": "decide_line", "requestId": "two", "key": {"line": 2}}""")
                        .id
                b.sealed(ofWorkflow)
                val (_, there) = b.why(door, ofWorkflow, """{"line_id": 2}""", "verdict")
                there.getValue("explain") shouldBe why.getValue("explain")
                // One step deeper: the decision is in the workflow that the asked one runs.
                val inside =
                    b.rig.runs
                        .request(caller, """{"workflow": "line_inside", "requestId": "three", "key": {"line": 2}}""")
                        .id
                b.sealed(inside)
                b.why(door, inside, """{"line_id": 2}""", "seen/verdict").let { (status, deeper) ->
                    status to deeper["explain"] shouldBe ("200" to why.getValue("explain"))
                }
                b.why(door, inside, """{"line_id": 2}""", "seen").first shouldBe "404 step_unknown"
            }
        }

        "why: where every matching row counts, each of them has its verdict, and the explanation is one" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 95000L, "active")))
            served(door) { b ->
                val (run, result) = b.decided("notify_block", """{"block_id": 1}""")
                val (status, why) = b.why(door, run, """{"block_id": 1}""")
                status shouldBe "200"
                val verdicts = why.getValue("decisions").jsonArray.map { it.jsonObject }
                verdicts.map { it.text("route") } shouldContainExactly listOf("desk", "warehouse", "export")
                verdicts shouldBe result.getValue("decisions").jsonArray.map { JsonObject(it.jsonObject - "step") }
                why
                    .getValue("explain")
                    .jsonObject
                    .getValue("tables")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("rows")
                    .jsonArray
                    .count { it.jsonObject.text("fired") == "true" } shouldBe 3
            }
        }

        "why: a decimal keeps its last zero, as in the result" {
            val door =
                PartsDoor(
                    listOf("block_id", "order_number", "state", "customer") to listOf(listOf(1L, 10L, "active", 7L)),
                    listOf("block_id", "customer", "invoice_id", "open_amount") to
                        listOf(listOf(1L, 7L, 100L, "90.10".toBigDecimal())),
                )
            served(door) { b ->
                val (run, result) = b.decided("release_payment_block", """{"block_id": 1}""")
                val (status, why) = b.why(door, run, """{"block_id": 1}""")
                status shouldBe "200"
                val decisions = why.getValue("decisions").jsonArray
                "$decisions" shouldContain "\"amount_owed\":90.10"
                decisions shouldBe result.getValue("decisions").jsonArray.map { JsonObject(it.jsonObject - "step") }
            }
        }

        "why: a step, a candidate or inputs that are not there are each told by a code" {
            // The state of the order's other block is read too: this recipe reads a part whole.
            val door =
                PartsDoor(
                    listOf("block_id", "order_number", "block_type", "state") to
                        listOf(listOf(1L, 10L, "t", "active"), listOf(2L, 10L, "t", "removed")),
                    listOf("run", "block_id", "order_number", "route") to emptyList(),
                )
            served(door) { b ->
                val (run, _) = b.decided("block_before", """{"block_id": 1}""")
                b.why(door, run, """{"block_id": 1}""").first shouldBe "200"
                b.why(door, run, """{"block_id": 1}""", "verdict").first shouldBe "404 step_unknown"
                // The record holds a row of the other block; the step was not asked about it.
                for (key in listOf("""{"block_id": 2}""", """{"block_id": 9}""", """{"block": 1}""", "{}")) {
                    withClue(key) { b.why(door, run, key).first shouldBe "404 candidate_unknown" }
                }
                for (key in listOf(null, "", "1", "{")) {
                    withClue("$key") { b.why(door, run, key).first shouldBe "400 bad-request" }
                }
                val (nobody, _) = b.decided("block_before", """{"block_id": 9}""", "nobody")
                b.why(door, nobody, """{"block_id": 9}""").first shouldBe "404 candidate_unknown"
            }
        }

        "why: inputs above the bound were not kept" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(door, keep = 20) { b ->
                val (run, _) = b.decided("still_blocked", """{"block_id": 1}""")
                b.why(door, run, """{"block_id": 1}""").first shouldBe "409 inputs_not_kept"
                // The run of a batch ends as it does with room for them.
                val (all, result) = b.decided("still_blocked", "{}", "all")
                result.text("status") shouldBe "done"
                b.why(door, all, """{"block_id": 1}""").first shouldBe "409 inputs_not_kept"
                val said =
                    b.rig
                        .protocol(all)
                        .single()
                        .getValue("inputsRef")
                        .jsonObject
                said.keys shouldBe setOf("notKept", "bytes", "why")
            }
        }

        /** One more entry of the run's only step in its protocol, which nobody can change: the first one with a [change]. */
        fun BundleReplica.entry(
            run: UUID,
            change: String,
        ) = rig.execute(
            "INSERT INTO automation.run_protocol (run, section, seq, payload) SELECT run, section, " +
                "(SELECT max(seq) + 1 FROM automation.run_protocol WHERE run = p.run AND section = 'step'), " +
                "$change FROM automation.run_protocol p WHERE run = ? AND section = 'step' ORDER BY seq LIMIT 1",
            run,
        )

        /** A block that is active and one that is removed, decided without a key. */
        fun batch(block: (BundleReplica, PartsDoor, UUID, JsonObject) -> Unit) {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"), listOf(2L, 20L, "removed")))
            served(door) { b ->
                val (run, result) = b.decided("still_blocked", "{}")
                block(b, door, run, result)
            }
        }

        "why: of a batch, each candidate has the verdict the run gave it, and nothing is read" {
            batch { b, door, run, result ->
                for (id in 1..2) {
                    val key = """{"block_id": $id}"""
                    val (status, why) = b.why(door, run, """{"block_id": $id.0}""")
                    withClue("$why") {
                        status shouldBe "200"
                        why.getValue("key") shouldBe json(key)
                        why.getValue("refused") shouldBe json("[]")
                        why.getValue("decisions").jsonArray shouldBe
                            result
                                .getValue("decisions")
                                .jsonArray
                                .map { JsonObject(it.jsonObject - "step") }
                                .filter { it.getValue("candidate") == json(key) }
                        // Every row of the table, and not those alone that fired.
                        val rows =
                            why
                                .getValue("explain")
                                .jsonObject
                                .getValue("tables")
                                .jsonArray
                                .single()
                                .jsonObject
                                .getValue("rows")
                                .jsonArray
                        rows.map { it.jsonObject.text("fired") }.toSet() shouldBe setOf("true", "false")
                    }
                }
                for (key in listOf("""{"block_id": 3}""", """{"block": 1}""", "{}", """{"block_id": null}""")) {
                    withClue(key) { b.why(door, run, key).first shouldBe "404 candidate_unknown" }
                }
                door.asked.size shouldBe 1
            }
        }

        "why: of a batch whose every candidate was refused" {
            val door = PartsDoor(LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)), LIMITS to emptyList())
            served(door) { b ->
                val (run, result) = b.decided("line_fits", "{}")
                result.getValue("failure").jsonObject.text("kind") shouldBe "refused_candidate"
                val (status, why) = b.why(door, run, """{"line_id": 2}""")
                status shouldBe "200"
                why.getValue("refused") shouldBe
                    json("""[{"candidate": {"line_id": 2}, "reason": "missing_input", "names": ["low", "high"]}]""")
            }
        }

        "why: of a batch, as long as its rows are there, and a store that is away is not a store without them" {
            val key = """{"block_id": 1}"""
            batch { b, door, run, _ ->
                val store = staging
                staging =
                    object : StagingStore by store {
                        override fun get(path: String): ByteArray = error("$HOST is away")
                    }
                val (status, said) = b.why(door, run, key)
                status to retryAfter shouldBe ("503 connector-unavailable" to "1")
                "$said" shouldNotContain HOST
                staging = store
                b.why(door, run, key).first shouldBe "200"
                // The object is gone by itself, as with a store that has a time of its own.
                store.deleteRun(run)
                b.why(door, run, key).first shouldBe "410 staging-released"
            }
        }

        "why: of a batch whose run is released, also while its rows are still being deleted" {
            batch { b, door, run, _ ->
                b.rig.execute("UPDATE automation.runs SET staging_released_at = clock_timestamp() WHERE id = ?", run)
                b.why(door, run, """{"block_id": 1}""").first shouldBe "410 staging-released"
            }
        }

        "why: a batch of a version that kept no rows" {
            batch { b, door, run, _ ->
                b.entry(run, "payload - 'inputsRef'")
                b.why(door, run, """{"block_id": 1}""").first shouldBe "409 inputs_not_kept"
            }
        }

        "why: of two entries of one step that have its outcome, the later one counts, and one without it never" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(door) { b ->
                val (run, _) = b.decided("still_blocked", """{"block_id": 1}""")

                fun state() =
                    b
                        .why(door, run, """{"block_id": 1}""")
                        .second
                        .getValue("decisions")
                        .jsonArray
                        .single()
                        .jsonObject
                        .text("route")
                state() shouldBe "active"
                val removed = "replace(payload::text, '\"active\"', '\"removed\"')::jsonb"
                // What another entry met has no outcome of the step.
                b.entry(run, "$removed - 'outcome'")
                state() shouldBe "active"
                b.entry(run, removed)
                state() shouldBe "not_active"
                // The step's end by the run's seal says nothing of a recipe.
                b.entry(run, "payload - 'recipe' - 'inputs' - 'key'")
                state() shouldBe "not_active"
            }
        }

        "why: rows of more than one MiB need the place of a large evaluation, in the protocol and in the store" {
            val long = "x".repeat(700_000)
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, long + long), listOf(2L, 20L, "active")))
            served(door, keep = 4_000_000) { b ->
                val asked = mutableListOf<String>()
                for ((id, key) in listOf("one" to """{"block_id": 1}""", "all" to "{}")) {
                    val (run, _) = b.decided("still_blocked", key, id)
                    val busy = KeptRows { null }
                    b.why(door, run, """{"block_id": 1}""", rows = busy).first shouldBe "503 why_busy"
                    retryAfter shouldBe "1"
                    var closed = 0
                    val free =
                        KeptRows {
                            asked += it
                            AutoCloseable { closed++ }
                        }
                    b.why(door, run, """{"block_id": 1}""", rows = free).first shouldBe "200"
                    asked.last() shouldContain "$run"
                    closed shouldBe 1
                }
                val (few, _) = b.decided("still_blocked", """{"block_id": 2}""", "few")
                b.why(door, few, """{"block_id": 2}""").first shouldBe "200"
            }
        }

        "why: as long as the protocol may be read, counted from the end of the run" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(door) { b ->
                val (run, _) = b.decided("still_blocked", """{"block_id": 1}""")
                val ended =
                    b.rig
                        .rows("SELECT ended_at FROM automation.runs WHERE id = ?", run) {
                            it.getObject(1, OffsetDateTime::class.java).toInstant()
                        }.single()
                clock.now = ended.plus(window).minus(1, ChronoUnit.MICROS)
                b.why(door, run, """{"block_id": 1}""").first shouldBe "200"
                clock.now = ended.plus(window)
                b.why(door, run, """{"block_id": 1}""").first shouldBe "410 protocol-expired"
                b.why(door, run, """{"block_id": 1}""", token = caller.token).first shouldBe "403 identity"
            }
        }

        "why: a run that has not ended has no end to count from" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            val go = CountDownLatch(1)
            val at = CountDownLatch(1)
            replica(door, held = { at.countDown().also { go.await(60, TimeUnit.SECONDS) } }).use { b ->
                b.refresh()
                b.rig.engine.start()
                try {
                    val body = """{"workflow": "decide_state", "requestId": "held", "key": {"block": 1}}"""
                    val run =
                        b.rig.runs
                            .request(caller, body)
                            .id
                    at.await(20, TimeUnit.SECONDS) shouldBe true
                    clock.now = Instant.now().plus(window.multipliedBy(3))
                    b.why(door, run, """{"block_id": 1}""", "verdict").first shouldBe "200"
                } finally {
                    go.countDown()
                }
            }
        }

        "why is for an operator, and its refusal does not tell whether the run is there" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(door) { b ->
                val (run, _) = b.decided("still_blocked", """{"block_id": 1}""")
                val key = """{"block_id": 1}"""
                val answers =
                    listOf(
                        b.why(door, run, key, token = realm.person("maya", listOf("hartland-order-desk"))),
                        b.why(door, run, key, token = caller.token),
                        b.why(door, UUID.randomUUID(), key, token = caller.token),
                        b.why(door, UUID.randomUUID(), key),
                    )
                answers.distinct().size shouldBe 1
                answers.first().first shouldBe "403 identity"
            }
        }
    })

/** [all], and before each `let` it runs [first]. */
private class Holding(
    private val all: Performers,
    private val first: () -> Unit,
) : Performers by all {
    override fun within(bundle: Bundle): Performers = Holding(all.within(bundle), first)

    override fun of(kind: String): Performer {
        val performer = all.of(kind)
        if (kind != WorkflowStep.LET) return performer
        return Performer { piece, step, call ->
            first()
            performer.perform(piece, step, call)
        }
    }
}

private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

private fun refusal(block: () -> Unit): String =
    try {
        block()
        "no refusal"
    } catch (e: org.tatrman.automation.api.RequestRefused) {
        e.code.code
    }

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "store.internal"

private val BLOCKS = listOf("block_id", "order_number", "state")
private val LINES = listOf("line_id", "quantity", "item")
private val LIMITS = listOf("line_id", "low", "high")

private val WORLD =
    """
    def grant { who: role.order_desk, recipe: *, as: caller }
    def grant { who: role.order_desk, workflow: decide_line, as: caller }
    def grant { who: role.order_desk, workflow: line_inside, as: caller }
    def grant { who: role.order_desk, workflow: decide_state, as: caller }
    def deployment states { workflow: decide_state, run_as: caller }
    def deployment state { recipe: still_blocked, run_as: caller }
    def deployment payment { recipe: release_payment_block, run_as: caller }
    def deployment lines { recipe: line_fits, run_as: caller }
    def deployment notices { recipe: notify_block, run_as: caller }
    def deployment before { recipe: block_before, run_as: caller }
    def deployment line { workflow: decide_line, run_as: caller }
    def deployment inside { workflow: line_inside, run_as: caller }
    """
