// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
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
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.ON_BEHALF_OF
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.api.RoleGate
import org.tatrman.automation.api.checkRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.checks.GoldenCases.fits
import org.tatrman.automation.checks.GoldenCases.line
import org.tatrman.automation.checks.GoldenCases.released
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.protocol.ProtocolRetention
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.workflow.Changes
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.text
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The two routes of a check: who asks, who reads, and what a check goes on with while the slot moves. */
class CheckRoutesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val pipeline = realm.service("pipeline", listOf(CheckRig.CHECKER))
        val studio = realm.service("studio", listOf(DESK))
        val maya = realm.person("maya", listOf(DESK, Changes.REFRESHER))
        val karel = realm.person("karel", listOf(DESK, Changes.REFRESHER))

        lateinit var main: Path
        lateinit var changed: Path
        beforeEach {
            WorkflowRig.reset()
            main = WorkflowBundles.compiledNow()
            changed = WorkflowBundles.compiledNow()
            for (dir in listOf(main, changed)) {
                dir.resolve("model/worlds/hero.ttrm").let {
                    it.writeText(it.readText().trimEnd().removeSuffix("}") + WORLD + "\n}\n")
                }
            }
            changed.changed("recipe", "line_fits")
            changed.withCases("recipe", "line_fits", fits("as it was"))
        }
        afterEach {
            listOf(main, changed).forEach { it.toFile().deleteRecursively() }
            OwnStores.clear()
        }

        class Answer(
            val status: Int,
            val text: String,
        ) {
            val json = json(text)
            val code = (json["error"] as? JsonObject)?.text("code")
        }

        /** The routes of [this], for the roles of its configuration. */
        fun CheckRig.over(
            roles: Set<String> = setOf(CheckRig.CHECKER),
            ask: suspend (
                post: suspend (token: String, body: String) -> Answer,
                get: suspend (token: String, id: String, user: String?) -> Answer,
            ) -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                install(StatusPages) {
                    installAutomationErrors()
                    installRequestErrors()
                }
                routing {
                    authenticate(AUTOMATION_AUTH) {
                        checkRoutes(checks, roles, roles, RoleGate({ replica.bundles.served }, verifier))
                    }
                }
            }

            suspend fun HttpResponse.answer() = Answer(status.value, bodyAsText())
            ask(
                { token, body ->
                    client
                        .post(CHECKS) {
                            bearerAuth(token)
                            header("Content-Type", "application/json")
                            setBody(body)
                        }.answer()
                },
                { token, id, user ->
                    client
                        .get("$CHECKS/$id") {
                            bearerAuth(token)
                            user?.let { header(ON_BEHALF_OF, it) }
                        }.answer()
                },
            )
        }

        fun rig(
            config: ChecksConfig = ChecksConfig(roles = setOf(CheckRig.CHECKER)),
            staging: StagingStore = OwnStores.next(),
            block: (CheckRig) -> Unit,
        ) = CheckRig(main, changed, staging, config, verifier).use {
            it.preview(checkNotNull(Caller.of(maya)))
            block(it)
        }

        "a pipeline asks for a check of a preview and reads its answer, without any grant or approval" {
            rig { rig ->
                rig.over { post, get ->
                    val asked = post(pipeline, ASKED)
                    withClue(asked.text) {
                        asked.status shouldBe 202
                        asked.json.keys shouldBe setOf("checkId")
                    }
                    val id = asked.json.text("checkId")
                    val answer = rig.done(UUID.fromString(id))
                    get(pipeline, id, null).let {
                        it.status shouldBe 200
                        it.json shouldBe answer
                        it.json.keys shouldBe
                            setOf("state", "bundleId", "cases", "withoutCases", "notRead", "scores")
                        it.json.passed() shouldBe mapOf("as it was" to JsonPrimitive(true))
                    }
                }
            }
        }

        "nobody without the role starts a check, and with no role configured nobody at all" {
            rig { rig ->
                rig.over { post, _ ->
                    // The person of the preview reads its checks and starts none.
                    for (token in listOf(studio, maya)) {
                        post(token, ASKED).let { it.status to it.code shouldBe (403 to "identity") }
                    }
                }
                rig.over(roles = emptySet()) { post, _ ->
                    post(pipeline, ASKED).let { it.status to it.code shouldBe (403 to "identity") }
                }
                rig.runs().shouldBeEmpty()
                rig.replica.rig
                    .rows("SELECT count(*) FROM automation.checks") { it.getInt(1) }
                    .single() shouldBe 0
            }
        }

        "the person of a preview reads its checks, by themselves or by a client; to others they are not there" {
            rig { rig ->
                rig.over { post, get ->
                    val id = post(pipeline, ASKED).json.text("checkId")
                    rig.done(UUID.fromString(id))
                    get(maya, id, null).status shouldBe 200
                    get(studio, id, maya).status shouldBe 200
                    val nobody = get(pipeline, "${UUID.randomUUID()}", null)
                    nobody.status to nobody.code shouldBe (404 to "check_unknown")
                    for ((token, user) in listOf(karel to null, studio to karel, studio to null)) {
                        // The same as for a check that is not there.
                        get(token, id, user).let { it.status to it.text shouldBe (404 to nobody.text) }
                    }
                    // A check of main is of no preview.
                    val asked = """{"slot": "main", "pieces": ["recipe:line_fits"]}"""
                    val ofMain = post(pipeline, asked).json.text("checkId")
                    rig.done(UUID.fromString(ofMain))
                    get(maya, ofMain, null).code shouldBe "check_unknown"
                    get(pipeline, "nothing", null).let { it.status to it.code shouldBe (400 to "bad-request") }
                }
            }
        }

        "a request that nobody can read is refused, and names no slot of others" {
            rig { rig ->
                rig.over { post, _ ->
                    for (body in listOf(
                        "",
                        "[]",
                        "{}",
                        """{"slot": 1}""",
                        """{"slot": "main", "pieces": "recipe:line_fits"}""",
                        """{"slot": "main", "pieces": []}""",
                        """{"slot": "main", "pieces": ["line_fits"]}""",
                        """{"slot": "main", "pieces": ["rule_set:line_band"]}""",
                        """{"slot": "main", "pices": ["recipe:line_fits"]}""",
                    )) {
                        withClue(body) {
                            post(pipeline, body).let { it.status to it.code shouldBe (400 to "bad-request") }
                        }
                    }
                    post(pipeline, """{"slot": "model/karel/9"}""").let {
                        it.status to it.code shouldBe (404 to "slot_unknown")
                        it.text shouldNotContain CheckRig.SLOT
                    }
                    post(pipeline, """{"slot": "main", "pieces": ["recipe:nobody"]}""").code shouldBe "piece_unknown"
                }
            }
        }

        // One at a time.

        /** A staging store that holds a case in the middle, until [go]. */
        class Held {
            val at = CountDownLatch(1)
            val go = CountDownLatch(1)
            private val own = OwnStores.next()
            val store =
                object : StagingStore by own {
                    override fun putIfAbsent(
                        path: String,
                        bytes: ByteArray,
                    ): Boolean {
                        at.countDown()
                        go.await(60, TimeUnit.SECONDS)
                        return own.putIfAbsent(path, bytes)
                    }
                }
        }

        "what to measure is a list of pairs, a call and its model, and does not go with pieces" {
            fun measure(list: String) = """{"slot": "main", "measure": $list}"""

            fun entry(
                call: String,
                model: String = "typing-small",
            ) = """{"llmCall": "$call", "model": "$model"}"""
            val good = entry("order_remark_type")
            rig { rig ->
                rig.over { post, _ ->
                    for (body in listOf(
                        measure("[]"),
                        measure(good),
                        measure("""["llm_call:order_remark_type"]"""),
                        measure("""[{"llmCall": "order_remark_type"}]"""),
                        measure("""[{"model": "typing-small"}]"""),
                        measure("""[{"llmCall": "order_remark_type", "model": 1}]"""),
                        measure("""[{"llmCall": "order_remark_type", "model": "typing-small", "modell": "x"}]"""),
                        measure("[${entry("")}]"),
                        measure("[${entry("order_remark_type", " ")}]"),
                        measure("[${entry("order_remark_type", "typing\\u0000")}]"),
                        """{"slot": "main", "pieces": ["recipe:line_fits"], "measure": [$good]}""",
                    )) {
                        withClue(body) {
                            post(pipeline, body).let { it.status to it.code shouldBe (400 to "bad-request") }
                        }
                    }
                    post(pipeline, measure("[$good, ${entry("nobody")}]")).let {
                        it.status to it.code shouldBe (404 to "piece_unknown")
                        it.text shouldContain "nobody"
                    }
                    // Left out, as `pieces` can be.
                    val none = post(pipeline, measure("null"))
                    none.status shouldBe 202
                    rig.done(UUID.fromString(none.json.text("checkId")))
                    val asked = post(pipeline, measure("[$good]"))
                    asked.status shouldBe 202
                    // The call has no golden set here.
                    rig.done(UUID.fromString(asked.json.text("checkId"))).getValue("withoutCases").jsonArray shouldBe
                        listOf(JsonPrimitive("llm_call:order_remark_type"))
                }
            }
        }

        "the same question again while the check runs is the same check; another one is told which one runs" {
            val held = Held()
            changed.withCases("workflow", "release_each", loops())
            rig(staging = held.store) { rig ->
                rig.over { post, get ->
                    fun asked(vararg pieces: String) =
                        """{"slot": "${CheckRig.SLOT}", "pieces": [${pieces.joinToString { "\"$it\"" }}]}"""
                    val asked = asked("workflow:release_each", "recipe:line_fits")
                    val id = post(pipeline, asked).json.text("checkId")
                    try {
                        held.at.await(60, TimeUnit.SECONDS) shouldBe true
                        get(pipeline, id, null).json.text("state") shouldBe "running"
                        for (same in listOf(asked, asked("recipe:line_fits", "workflow:release_each"))) {
                            post(pipeline, same).let { it.status to it.json.text("checkId") shouldBe (202 to id) }
                        }
                        for (other in listOf(ASKED, asked("workflow:release_each"))) {
                            post(pipeline, other).let {
                                it.status to it.code shouldBe (409 to "check_running")
                                val error = it.json.getValue("error").jsonObject
                                error.getValue("detail").jsonObject.text("checkId") shouldBe id
                            }
                        }
                        // Another slot has its own.
                        val ofMain = post(pipeline, """{"slot": "main", "pieces": ["recipe:line_fits"]}""")
                        ofMain.status shouldBe 202
                    } finally {
                        held.go.countDown()
                    }
                    rig.done(UUID.fromString(id)).passed() shouldBe
                        listOf("a credit block", "as it was").associateWith { JsonPrimitive(true) }
                    // One that has ended is not asked for again: this is a new one.
                    post(pipeline, asked).json.text("checkId") shouldNotBe id
                }
            }
        }

        "a refresh in the middle changes nothing for a running check: it ends on its own bundle and says which" {
            val held = Held()
            changed.withCases("workflow", "release_each", loops())
            rig(staging = held.store) { rig ->
                val before =
                    checkNotNull(
                        rig.replica.bundles
                            .previews()
                            .single()
                            .bundle.id,
                    )
                val id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("workflow:release_each"))
                held.at.await(60, TimeUnit.SECONDS) shouldBe true
                // The next commit of the Change expects something else.
                changed.withCases("workflow", "release_each", loops("""{"status": "done"}"""))
                changed.changed("workflow", "release_each")
                val after = rig.preview(checkNotNull(Caller.of(maya))).id
                after shouldNotBe before
                // The same words ask for another bundle now.
                shouldThrow<RequestRefused> {
                    rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("workflow:release_each"))
                }.let {
                    it.code shouldBe RequestErrorCode.CHECK_RUNNING
                    checkNotNull(it.detail).text("checkId") shouldBe "$id"
                }
                held.go.countDown()
                rig.done(id).let {
                    it.text("bundleId") shouldBe before
                    it.passed() shouldBe mapOf("a credit block" to JsonPrimitive(true))
                }
                rig.checked("workflow:release_each", slot = CheckRig.SLOT).let {
                    it.text("bundleId") shouldBe after
                    it.passed() shouldBe mapOf("a credit block" to JsonPrimitive(false))
                }
            }
        }

        // What an approval asks.

        "a fingerprint is passed when a finished check on a bundle with it passed its cases and those of its users" {
            changed.withCases("workflow", "decide_line", line("short"))
            rig { rig ->
                fun fingerprint(
                    of: Path,
                    piece: String,
                ) = json(of.resolve(WorkflowBundles.manifest(piece)).readText()).getValue("fingerprints") as JsonObject

                fun verdict(
                    dir: Path = changed,
                    piece: String = "line_fits",
                    kind: String = "recipe",
                ): CheckVerdict {
                    val text = fingerprint(dir, piece).text("text")
                    val bundle = rig.bundleAt(if (dir == main) "main" else CheckRig.SLOT)
                    return rig.checks.last(kind, piece, text, bundle, CheckRig.SLOT).verdict
                }
                verdict() shouldBe CheckVerdict.MISSING
                // Of the recipe alone: the case of the workflow that uses it was not run.
                rig.checked("recipe:line_fits", slot = CheckRig.SLOT)
                verdict() shouldBe CheckVerdict.MISSING
                rig.checked(slot = CheckRig.SLOT)
                verdict() shouldBe CheckVerdict.PASSED
                // The same check says nothing of the text that main has.
                verdict(main) shouldBe CheckVerdict.MISSING
                // Of two workflows that use it, one has no case of its own.
                verdict(piece = "decide_line", kind = "workflow") shouldBe CheckVerdict.PASSED
                verdict(piece = "decide_lines", kind = "workflow") shouldBe CheckVerdict.MISSING
            }
        }

        "one failed case of a piece that uses it is enough against it, until a later check passes" {
            changed.withCases("workflow", "decide_line", line("over"))
            rig { rig ->
                val text = json(changed.resolve(WorkflowBundles.manifest("line_fits")).readText())
                val fingerprint = (text.getValue("fingerprints") as JsonObject).text("text")

                fun last() =
                    rig.checks.last("recipe", "line_fits", fingerprint, rig.bundleAt(CheckRig.SLOT), CheckRig.SLOT)
                val first = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, null)
                rig.done(first).passed() shouldBe
                    mapOf("as it was" to JsonPrimitive(true), "a line" to JsonPrimitive(false))
                last() shouldBe LastCheck(CheckVerdict.FAILED, first, CheckRig.SLOT)
                // The case was wrong, not the rule; no fingerprint moves by it.
                changed.withCases("workflow", "decide_line", line("short"))
                rig.preview(checkNotNull(Caller.of(maya)))
                val second = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, null)
                rig.done(second)
                last() shouldBe LastCheck(CheckVerdict.PASSED, second, CheckRig.SLOT)
            }
        }

        "the last check of the slot counts, and the last one of any slot only where the slot has none" {
            main.withCases("workflow", "write_release", released())
            changed.withCases("workflow", "write_release", released(status = "failed"))
            rig { rig ->
                val manifest = json(main.resolve(WorkflowBundles.manifest("write_release")).readText())
                val fingerprint = (manifest.getValue("fingerprints") as JsonObject).text("text")

                // But for its cases both slots have the workflow alike.
                fun last(slot: String) =
                    rig.checks.last("workflow", "write_release", fingerprint, rig.bundleAt("main"), slot)

                fun check(slot: String): UUID =
                    rig.checks.ask(WorkflowRig.CALLER, slot, listOf("workflow:write_release")).also { rig.done(it) }
                val draft = LastCheck(CheckVerdict.FAILED, check(CheckRig.SLOT), CheckRig.SLOT)
                withClue("main has none yet, as right after a merge") { last("main") shouldBe draft }
                val ofMain = LastCheck(CheckVerdict.PASSED, check("main"), "main")
                last("main") shouldBe ofMain
                withClue("a later check of another slot takes nothing back") { last(CheckRig.SLOT) shouldBe draft }
                last("model/karel/9") shouldBe ofMain
                val again = draft.copy(id = check(CheckRig.SLOT))
                last(CheckRig.SLOT) shouldBe again
                withClue("somebody's draft does not hold up main") { last("main") shouldBe ofMain }
                last("model/karel/9") shouldBe again
            }
        }

        "an unfinished case is no pass" {
            changed.withCases("workflow", "write_release", released())
            rig { rig ->
                rig.replica.rig.pause
                    .set(true, "a spec", "olga")
                rig.checked("workflow:write_release", slot = CheckRig.SLOT)
                val manifest = json(changed.resolve(WorkflowBundles.manifest("write_release")).readText())
                val fingerprint = (manifest.getValue("fingerprints") as JsonObject).text("text")
                val bundle = rig.bundleAt(CheckRig.SLOT)
                rig.checks.last("workflow", "write_release", fingerprint, bundle, CheckRig.SLOT) shouldBe
                    LastCheck(CheckVerdict.MISSING)
            }
        }

        // How long it stays.

        "the runs and the differences go with the protocols, and the check with its verdicts stays" {
            changed.withCases("workflow", "decide_line", line("over"))
            rig { rig ->
                val id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, null)
                val fresh = rig.done(id)
                (fresh.case("a line").getValue("diff") as JsonObject).keys shouldNotBe emptySet<String>()
                val runs = rig.runs()
                rig.forget()
                rig.runs().shouldBeEmpty()
                for (table in listOf("effects", "run_protocol", "run_outputs")) {
                    val column = if (table == "effects") "run_id" else "run"
                    for (run in runs) {
                        rig.replica.rig
                            .rows("SELECT count(*) FROM automation.$table WHERE $column = ?", run) { it.getInt(1) }
                            .single() shouldBe 0
                    }
                }
                val later = rig.read(id)
                later.passed() shouldBe fresh.passed()
                later.getValue("withoutCases").jsonArray shouldBe fresh.getValue("withoutCases").jsonArray
                later.case("a line").text("fingerprint") shouldBe fresh.case("a line").text("fingerprint")
                later.case("a line").getValue("diff") shouldBe json("{}")
                withClue("a case that failed says why, and one that passed has nothing to say") {
                    fresh.case("a line")["reason"] shouldBe null
                    later.case("a line").text("reason") shouldContain "retention.protocolDays"
                    later.case("as it was")["reason"] shouldBe null
                }
            }
        }

        "the runs go by the ledger's number, as the protocols do, and by none that does not stand" {
            rig { rig ->
                val id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, null)
                val fresh = rig.done(id)
                val runs = rig.runs()
                val ended = Instant.now()
                val clock = MutableClock(ended)

                fun replica(days: Long) = ProtocolRetention(rig.replica.rig.db, clock, days).also { it.begin() }

                fun ran(days: Long) {
                    clock.now = ended.plus(Duration.ofDays(days))
                    LedgerTestDb.ranUntil(clock.now)
                }
                replica(10)
                ran(8)
                val wrong = replica(4)
                withClue("a number typed wrong, from its first moment") {
                    rig.checks.forget(wrong::whenItStands) shouldBe 0
                }
                val right = replica(10)
                ran(14)
                withClue("a replica with the wrong one that stayed") {
                    rig.checks.forget(wrong::whenItStands) shouldBe 0
                }
                withClue("the right one stands for a week again") {
                    rig.checks.forget(right::whenItStands) shouldBe 0
                }
                rig.runs() shouldBe runs
                rig.read(id) shouldBe fresh
                ran(16)
                rig.checks.forget(right::whenItStands) shouldBe runs.size
                rig.runs().shouldBeEmpty()
                rig.read(id).passed() shouldBe fresh.passed()
            }
        }

        "whether its protocols go first or its runs do, the check stays as it is" {
            for (protocolsFirst in listOf(true, false)) {
                rig { rig ->
                    val id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, null)
                    val fresh = rig.done(id)
                    val runs = rig.runs()
                    val clock = MutableClock(Instant.now())
                    val retention = ProtocolRetention(rig.replica.rig.db, clock, 1).also { it.begin() }
                    clock.now = clock.now.plus(Duration.ofDays(8))
                    LedgerTestDb.ranUntil(clock.now)
                    withClue("the protocols first: $protocolsFirst") {
                        if (protocolsFirst) {
                            retention.pass() shouldBe runs.size
                            rig.read(id) shouldBe fresh
                        }
                        rig.checks.forget(retention::whenItStands) shouldBe runs.size
                        retention.pass() shouldBe 0
                        rig.runs().shouldBeEmpty()
                        rig.read(id).passed() shouldBe fresh.passed()
                    }
                }
            }
        }

        "a live run of the same time stays where it is" {
            rig { rig ->
                val case = rig.recorded("live", "decide_twice", """{"block": 7}""", blocks())
                case.text("name") shouldBe "live"
                rig.checked(slot = CheckRig.SLOT)
                rig.forget()
                rig.replica.rig.rows("SELECT kind FROM automation.runs") { it.getString(1) } shouldBe listOf("workflow")
            }
        }
    })

private const val CHECKS = "/automation/checks"
private const val DESK = "hartland-order-desk"
private const val ASKED = """{"slot": "${CheckRig.SLOT}"}"""

private fun blocks() = PartsDoor(listOf("block_id", "order_number", "state") to listOf(listOf(7L, 10L, "active")))

/** A loop, whose only round fails: its set is staged, so that a store can hold it. */
private fun loops(
    result: String = """{"status": "failed", "rounds": [{"step": "per_block", "round": 0, "outcome": "failed"}]}""",
): JsonObject =
    goldenCase(
        "a credit block",
        """{"workflow": "release_each", "key": {"order": 3}}""",
        """{"blocks": {"rows": [{"block_id": 5, "block_type": "credit"}]}}""",
        result,
    )

/** The Studio asks on behalf of its user. */
private val WORLD =
    """
    def client studio {
        keycloak_client: "studio", delivery: poll, may_impersonate: true, user_roles: [role.order_desk]
    }
    """
