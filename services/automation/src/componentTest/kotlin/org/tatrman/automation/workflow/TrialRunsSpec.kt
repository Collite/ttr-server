// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.ON_BEHALF_OF
import io.ktor.server.testing.testApplication
import io.ktor.server.routing.routing
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.Authentication
import io.ktor.server.application.install
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.HttpMethod
import io.ktor.client.request.request
import io.ktor.client.request.header
import io.ktor.client.request.bearerAuth
import io.kotest.matchers.string.shouldStartWith
import java.time.Instant
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ChangePreviewAuthority
import org.tatrman.automation.bundle.ChangePreviewProof
import org.tatrman.automation.bundle.Checkout
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.PreviewBundleSource
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowBundles.rewrite
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Trials on the ledger and the engine: a request on somebody's own preview, from admission to its result. */
class TrialRunsSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val chat = checkNotNull(Caller.of(realm.service("chat", listOf(DESK))))
        val maya = realm.person("maya", listOf(DESK, Changes.REFRESHER))
        val karel = realm.person("karel", listOf(DESK, Changes.REFRESHER))

        lateinit var main: Path
        lateinit var changed: Path
        lateinit var changes: Changes

        fun compiled(): Path =
            WorkflowBundles.compiledNow().also { dir ->
                dir.resolve(WORLDS).let { it.writeText(it.readText().trimEnd().removeSuffix("}") + WORLD + "\n}\n") }
            }
        beforeEach {
            WorkflowRig.reset()
            main = compiled()
            changed = compiled()
            changes = Changes(changed, PreviewPerson(TestRealm.ISSUER, "sub-maya"))
        }
        afterEach { listOf(main, changed).forEach { it.toFile().deleteRecursively() } }

        fun replica(
            name: String,
            performers: Performers,
            approved: (String) -> Boolean = { true },
            smallBytes: Long = WorkflowConfig(name).smallBytes,
        ) = BundleReplica(
            name,
            { WorkflowBundles.checkout(main) },
            performers,
            changes,
            verifier,
            smallBytes,
        ) { bundles ->
            ServedAdmission(
                { bundles.served },
                performers,
                ApprovalReader { kind, piece, _ -> approved("$kind $piece") },
                verifier,
                bundles::previewAt,
            )
        }

        fun deciding(door: Door): Performers {
            val staging = LocalStagingStore(Files.createTempDirectory("trial-runs"))
            val decide = DecideStep(Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE), staging, Duration.ofSeconds(60))
            return ServicePerformers(QueryCall(door, emptySet(), staging, 100), CallDefaults(), decide)
        }

        val nowhere = LocalStagingStore(Files.createTempDirectory("trial-runs-none"))

        fun unused() = Decisions(PartsDoor(BLOCKS to emptyList()), 1_000, 1_000_000, Long.MAX_VALUE)

        /** Refreshes the preview as maya. */
        fun BundleReplica.preview(): Bundle =
            runBlocking { bundles.refresh(SLOT, checkNotNull(Caller.of(maya))) }.bundle

        fun BundleReplica.ask(
            of: String,
            key: String,
            more: String = TRIAL,
            user: String? = maya,
            id: String = "one",
        ): UUID = rig.runs.request(chat, """{$of, "requestId": "$id", "key": $key$more}""", user).id

        /** Of two decisions one reads by the door [many], and the other has gone back to the engine. */
        fun BundleReplica.oneReads(many: PartsDoor) {
            await("the first of them reads") { many.asked.takeIf { it.isNotEmpty() } }
            await("the second waits for the first") {
                check(many.asked.size == 1) { "both read at once" }
                rig
                    .rows(
                        "SELECT count(*) FROM engine.act_ru_job " +
                            "WHERE type_ = 'message' AND lock_owner_ IS NULL AND duedate_ IS NOT NULL",
                    ) { it.getInt(1) }
                    .single()
                    .takeIf { it == 1 }
            }
        }

        fun BundleReplica.runs() = rig.rows("SELECT count(*) FROM automation.runs") { it.getInt(1) }.single()

        "a trial decides by the preview's rule on another replica, and the run on main by main's" {
            changed.resolve("automation/still_blocked/still_blocked.bundle").let { bundle ->
                val sql = bundle.resolve("islands/verdict.verdict.duckdb.sql")
                val before = Fingerprints.sha256(sql.readText())
                sql.writeText(sql.readText().replace("CAST('not_active' AS TEXT)", "CAST('hand_over' AS TEXT)"))
                bundle.resolve("manifest.json").let {
                    it.writeText(it.readText().replace(before, Fingerprints.sha256(sql.readText())))
                }
            }
            val door = PartsDoor(BLOCKS to listOf(listOf(2L, 20L, "removed")))
            replica("r0", deciding(door)).use { a ->
                replica("r1", deciding(door)).use { b ->
                    a.refresh()
                    val preview = a.preview()
                    b.bundles.follow()
                    b.rig.engine.start()
                    val trial = b.ask(STATE, """{"block_id": 2}""")
                    val served = b.ask(STATE, """{"block_id": 2}""", more = "", user = null, id = "two")
                    val (tried, real) = listOf(trial, served).map { a.sealed(it) }
                    withClue("$tried\n$real") {
                        tried.route() shouldBe "hand_over"
                        real.route() shouldBe "not_active"
                        listOf("slot", "bundleId", "dryRun", "status").map(tried::text) shouldContainExactly
                            listOf(SLOT, preview.id, "true", "done")
                        real.keys.filter { it == "slot" || it == "bundleId" }.shouldBeEmpty()
                    }
                    b.pinned(trial) shouldBe preview.id
                    b.pinned(served) shouldBe b.bundles.served?.id
                    b.rig.protocol(trial, "request").single().let {
                        listOf(it.text("slot"), it.text("user")) shouldBe listOf(SLOT, "maya")
                    }
                }
            }
        }

        "a trial that runs out of memory in a step fails, and its result still says which commit was tried" {
            val door = PartsDoor(BLOCKS to listOf(listOf(2L, 20L, "removed")))
            door.onRead = { throw OutOfMemoryError("Java heap space") }
            replica("r0", deciding(door)).use { a ->
                a.refresh()
                val preview = a.preview()
                a.rig.engine.start()
                val result = a.sealed(a.ask(STATE, """{"block_id": 2}"""))
                withClue("$result") {
                    result.text("status") shouldBe "failed"
                    result.getValue("failure").jsonObject.text("message") shouldBe
                        "the service ran out of memory while it performed the step"
                    result.text("slot") to result.text("bundleId") shouldBe (SLOT to preview.id)
                }
            }
        }

        "a trial is stored with whose it is, and reads as main says, whatever the preview says" {
            changed.resolve(WORLDS).let {
                it.writeText(
                    it
                        .readText()
                        .replace("svc-hartland-automation", "svc-other")
                        .replace("credential: TTR_CONN_AUTOMATION_DECIDER", "credential: TTR_CONN_OTHER"),
                )
            }
            val door = PartsDoor(BLOCKS to listOf(listOf(2L, 20L, "removed")))
            replica("r0", deciding(door)).use { a ->
                a.refresh()
                a.preview()
                a.rig.engine.start()
                val run = a.ask(STATE, """{"block_id": 2}""")
                a.sealed(run).text("status") shouldBe "done"
                val read = door.asked.single()
                read.identity.principal to read.identity.credential shouldBe
                    ("svc-hartland-automation" to "TTR_CONN_AUTOMATION_DECIDER")
                a.rig.rows(
                    "SELECT slot, slot_issuer, slot_subject, world, acts_as, credential, user_gates_writes::text, " +
                        "user_principal, dry_run::text FROM automation.runs WHERE id = ?",
                    run,
                ) { row -> (1..9).map { row.getString(it) } } shouldBe
                    listOf(
                        listOf(
                            SLOT,
                            TestRealm.ISSUER,
                            "sub-maya",
                            "hero",
                            "svc-hartland-automation",
                            "TTR_CONN_AUTOMATION_DECIDER",
                            "false",
                            null,
                            "true",
                        ),
                    )
            }
        }

        "a trial by a person who sees few rows does not let large decisions of others go beside each other" {
            for (dir in listOf(main, changed)) {
                dir.resolve(WORLDS).let {
                    it.writeText(
                        it
                            .readText()
                            .replace("recipe: *, as: identity.automation_decider", "recipe: *, as: on_behalf_of")
                            .replace(
                                "recipe: still_blocked, run_as: identity.automation_decider",
                                "recipe: still_blocked, run_as: on_behalf_of",
                            ),
                    )
                }
            }
            val few = PartsDoor(BLOCKS to listOf(listOf(2L, 20L, "removed")))
            val many = PartsDoor(BLOCKS to List(100) { listOf(it + 1L, 20L, "removed") })
            val gate = CountDownLatch(1)
            many.onRead = { check(gate.await(60, TimeUnit.SECONDS)) { "the spec never opened the gate" } }
            val door =
                Door { read -> (if (read.identity.principal == "maya") few else many).read(read) }
            replica("r0", deciding(door), smallBytes = 1_000).use { a ->
                try {
                    a.refresh()
                    a.preview()
                    a.rig.engine.start()
                    a.sealed(a.ask(STATE, "{}")).text("status") shouldBe "done"
                    val others = (1..2).map { a.ask(STATE, "{}", more = "", user = karel, id = "karel $it") }
                    a.oneReads(many)
                    gate.countDown()
                    others.forEach { a.sealed(it).text("status") shouldBe "done" }
                } finally {
                    gate.countDown()
                }
            }
        }

        "few rows in one world do not let large decisions of another go beside each other" {
            main.resolve("model/worlds/other.ttrm").writeText(OTHER_WORLD)
            val few = PartsDoor(BLOCKS to listOf(listOf(2L, 20L, "removed")))
            val many = PartsDoor(BLOCKS to List(100) { listOf(it + 1L, 20L, "removed") })
            val gate = CountDownLatch(1)
            many.onRead = { check(gate.await(60, TimeUnit.SECONDS)) { "the spec never opened the gate" } }
            val principals = CopyOnWriteArrayList<String>()
            val door =
                Door { read ->
                    principals += read.identity.principal
                    (if (read.world == "hero") few else many).read(read)
                }
            replica("r0", deciding(door), smallBytes = 1_000).use { a ->
                try {
                    a.refresh()
                    a.rig.engine.start()
                    a.sealed(a.ask(STATE, "{}", more = "", user = null)).text("status") shouldBe "done"
                    val other = checkNotNull(Caller.of(realm.service("other-chat", listOf(DESK))))
                    val others =
                        (1..2).map {
                            a.rig.runs
                                .request(other, """{$STATE, "requestId": "$it", "key": {}}""", null)
                                .id
                        }
                    a.oneReads(many)
                    gate.countDown()
                    others.forEach { a.sealed(it).text("status") shouldBe "done" }
                    // The world alone tells them apart.
                    principals.toSet() shouldBe setOf("svc-hartland-automation")
                } finally {
                    gate.countDown()
                }
            }
        }

        "a changed workflow is tried under its own key, writes nothing, and main runs its own file afterwards" {
            changed.rewrite("write_release") { it.replace("</definitions>", "\n</definitions>") }
            val done = CopyOnWriteArrayList<String>()
            val performers = BundleReplica.answering { done += "${it.run} ${it.path}" }
            replica("r0", performers).use { a ->
                a.refresh()
                val preview = a.preview()

                fun keys() =
                    a.rig
                        .rows("SELECT key_, version_ FROM engine.act_re_procdef WHERE key_ LIKE 'wf_write_release%'") {
                            it.getString(1) to it.getInt(2)
                        }.toSet()
                keys().size shouldBe 1
                a.rig.engine.start()
                val trial = a.ask(WRITES, KEY)
                val tried = a.sealed(trial)
                withClue("$tried") {
                    tried.text("bundleId") shouldBe preview.id
                    tried.effects().map { it["effect"] } shouldBe listOf("skipped")
                }
                done.shouldBeEmpty()
                val both = keys()
                both.size shouldBe 2
                val served = a.ask(WRITES, KEY, more = "", user = null, id = "two")
                a.sealed(served).keys.contains("slot") shouldBe false
                done shouldContainExactly listOf("$served release")
                // Tried again it is no second version.
                a.sealed(a.ask(WRITES, KEY, id = "three"))
                keys() shouldBe both
                both.map { it.second }.toSet() shouldBe setOf(1)
            }
        }

        "the same person asking again has the same run, and nobody else learns of it" {
            replica("r0", BundleReplica.answering()).use { a ->
                a.refresh()
                val preview = a.preview()
                val run = a.ask(WRITES, KEY)
                a.ask(WRITES, KEY) shouldBe run
                for ((user, more) in listOf(
                    karel to TRIAL,
                    maya to """$TRIAL, "bundleId": "${preview.id}"""",
                    maya to """, "dryRun": true""",
                )) {
                    val e = shouldThrow<RequestRefused> { a.ask(WRITES, KEY, more, user) }
                    e.code.code shouldBe "request_id_conflict"
                    "${e.message} ${e.detail}" shouldNotContain "$run"
                }
                a.runs() shouldBe 1
                shouldThrow<RequestRefused> { a.ask(WRITES, KEY, user = karel, id = "two") }.code.code shouldBe
                    "slot_unknown"
                a.runs() shouldBe 1
            }
        }

        "a person who may no longer see the preview starts nothing, also when that changes during the admission" {
            replica("r0", BundleReplica.answering()).use { a ->
                a.refresh()
                a.preview()
                for (answers in listOf(0, 1)) {
                    changes.closesAfter(answers)
                    withClue("after $answers") {
                        shouldThrow<RequestRefused> { a.ask(WRITES, KEY) }.code.code shouldBe "slot_unknown"
                        a.runs() shouldBe 0
                    }
                }
                a.rig.rows("SELECT code FROM automation.admission_refusals") { it.getString(1) } shouldBe
                    listOf("slot_unknown", "slot_unknown")
            }
        }

        "a preview with a file the engine refuses answers as its refresh would, and there is no run" {
            changed.rewrite(
                "write_release",
            ) { it.replaceFirst("targetRef=\"release__gate\"", "targetRef=\"release__gate_in\"") }
            replica("r0", BundleReplica.answering()).use { a ->
                a.refresh()
                a.preview()
                val e = shouldThrow<AutomationException> { a.ask(WRITES, KEY) }
                e.code shouldBe ErrorCode.BUNDLE_INVALID
                "${e.detail}" shouldContain "bundle write_release: the engine refuses its BPMN"
                a.runs() shouldBe 0
                a.ask(WRITES, KEY, more = "", user = null) shouldNotBe null
            }
        }

        "a changed piece runs without its approval, and an unchanged one does not" {
            val text =
                WorkflowBundles
                    .load(main)
                    .pieces
                    .getValue("write_release")
                    .manifest.fingerprints.text
            // As a compiler leaves it: each workflow that runs the changed one names its new fingerprint.
            for (name in listOf("write_release", "write_inside", "release_lines")) {
                changed.resolve(WorkflowBundles.manifest(name)).let { file ->
                    val now = file.readText()
                    now shouldContain text
                    file.writeText(now.replace(text, "sha256:" + "0".repeat(64)))
                }
            }
            replica("r0", BundleReplica.answering(), { it != "workflow write_release" }).use { a ->
                a.refresh()
                a.preview()
                shouldThrow<RequestRefused> { a.ask(WRITES, KEY, more = "", user = null) }.code.code shouldBe
                    "not_approved"
                a.ask(WRITES, KEY)
                a.runs() shouldBe 1
            }
            replica("r1", BundleReplica.answering(), { it != "values write_release" }).use { a ->
                a.bundles.follow()
                shouldThrow<RequestRefused> { a.ask(WRITES, KEY, id = "two") }.code.code shouldBe "not_approved"
            }
        }

        "a trial is read and cancelled by its person alone, on every replica, and to anybody else it is not there" {
            replica("r0", BundleReplica.answering()).use { a ->
                replica("r1", BundleReplica.answering()).use { b ->
                    a.refresh()
                    a.preview()
                    // No engine works: the run stays as it is.
                    val run = a.ask(WRITES, KEY)
                    val shy = checkNotNull(Caller.of(realm.service("shy", listOf(DESK))))
                    val renamed = realm.person("maya", listOf(DESK), subject = "sub-another-maya")
                    val old = realm.person("maya", listOf(DESK), expiresAt = Instant.now().minusSeconds(600))
                    val asks = listOf<(Caller, RunRef, String?) -> RunView>(b.rig.runs::read, b.rig.runs::cancel)
                    val there = listOf(RunRef.ByRun("$run"), RunRef.ByRequest("one"))
                    val nowhere = listOf(RunRef.ByRun("${UUID.randomUUID()}"), RunRef.ByRequest("nothing"))
                    // Nobody's token, another person's, one of the same name, the service's own, and another client.
                    val strangers =
                        listOf(chat to null, chat to karel, chat to renamed, chat to chat.token, shy to maya)
                    for (ask in asks) {
                        fun refusal(
                            caller: Caller,
                            ref: RunRef,
                            user: String?,
                        ) = when (val e = shouldThrow<RuntimeException> { ask(caller, ref, user) }) {
                            is RequestRefused -> "${e.code.code} ${e.message} ${e.detail}"
                            is AutomationException -> "${e.code} ${e.message} ${e.detail}"
                            else -> throw e
                        }
                        for ((caller, user) in strangers) {
                            (there + nowhere).map { refusal(caller, it, user) }.toSet() shouldBe
                                setOf("request_unknown no such request of this client null")
                        }
                        (there + nowhere).map { refusal(chat, it, old) }.toSet().single() shouldStartWith
                            "${ErrorCode.UNAUTHENTICATED} the user's token is not valid"
                    }
                    for (ref in there) {
                        // None of the refused cancels has left a mark.
                        b.rig.runs
                            .read(chat, ref, maya)
                            .let { it.id to it.cancelled } shouldBe (run to false)
                    }
                    b.rig.runs
                        .cancel(chat, there.first(), maya)
                        .cancelled shouldBe true
                    a.rig.runs
                        .read(chat, there.last(), maya)
                        .cancelled shouldBe true
                }
            }
        }

        "a run on main is read by its client whatever the header has, and it is nobody's trial" {
            replica("r0", BundleReplica.answering()).use { a ->
                a.refresh()
                a.preview()
                val run = a.ask(WRITES, KEY, more = "", user = null)
                val old = realm.person("maya", listOf(DESK), expiresAt = Instant.now().minusSeconds(600))
                for (user in listOf(null, maya, karel, chat.token, old, "no token")) {
                    a.rig.runs
                        .read(chat, RunRef.ByRun("$run"), user)
                        .id shouldBe run
                    a.rig.runs
                        .read(chat, RunRef.ByRequest("one"), user)
                        .id shouldBe run
                }
                a.rig.runs
                    .cancel(chat, RunRef.ByRun("$run"), old)
                    .cancelled shouldBe true
                val trial = a.ask(WRITES, KEY, id = "two")
                val why =
                    WhyNot(a.rig.db, a.bundles::bundle, unused(), Duration.ofSeconds(20), nowhere, KeptRows { null })
                val own = PreviewPerson(TestRealm.ISSUER, "sub-maya")
                listOf(
                    why.isTrialOf(trial, "chat", own),
                    why.isTrialOf(run, "chat", own),
                    why.isTrialOf(trial, "shy", own),
                    why.isTrialOf(trial, "chat", PreviewPerson(TestRealm.ISSUER, "sub-karel")),
                    why.isTrialOf(trial, "chat", PreviewPerson("https://other.example/realm", "sub-maya")),
                ) shouldBe listOf(true, false, false, false, false)
            }
        }

        "the routes of a request take the person's token for a trial" {
            replica("r0", BundleReplica.answering()).use { a ->
                a.refresh()
                a.preview()
                val run = a.ask(WRITES, KEY)
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                        install(StatusPages) {
                            installAutomationErrors()
                            installRequestErrors()
                        }
                        routing { authenticate(AUTOMATION_AUTH) { requestRoutes(a.rig.runs) { false } } }
                    }

                    suspend fun statuses(user: String?) =
                        listOf(
                            HttpMethod.Get to "/$run",
                            HttpMethod.Get to "?requestId=one",
                            HttpMethod.Post to "/$run/cancel",
                            HttpMethod.Post to "/cancel?requestId=one",
                        ).map { (how, path) ->
                            client
                                .request("/automation/requests$path") {
                                    method = how
                                    bearerAuth(chat.token)
                                    user?.let { header(ON_BEHALF_OF, it) }
                                }.status.value
                        }
                    statuses(null) shouldBe List(4) { 404 }
                    statuses(karel) shouldBe List(4) { 404 }
                    statuses(maya) shouldBe List(4) { 200 }
                    // The same subject of another realm is another person.
                    a.rig.execute("UPDATE automation.runs SET slot_issuer = slot_issuer || '/other'")
                    statuses(maya) shouldBe List(4) { 404 }
                    a.rig.execute("UPDATE automation.runs SET slot_issuer = replace(slot_issuer, '/other', '')")
                    statuses(maya) shouldBe List(4) { 200 }
                    // Withdrawn, as before going back to a version without trials. The person can ask with the same id
                    // again, and that one is withdrawn too, whichever row the statement comes to first.
                    repeat(3) {
                        a.rig.execute(WITHDRAW)
                        statuses(maya) shouldBe List(4) { 404 }
                        a.ask(WRITES, KEY)
                        // A row that is written again lies behind the new one.
                        a.rig.execute("UPDATE automation.runs SET status = status WHERE id = ?", run)
                    }
                }
            }
        }
    })

/** The one Change there is, at [dir], which [owner] may preview. */
class Changes(
    private val dir: Path,
    private val owner: PreviewPerson,
) : ChangePreviewAuthority,
    PreviewBundleSource {
    /** How many more questions are answered with yes. */
    @Volatile
    private var left = Int.MAX_VALUE

    /** The commit that the branch is at. */
    @Volatile
    var head = HEAD

    fun closesAfter(answers: Int) {
        left = answers
    }

    override fun authorize(
        person: PreviewPerson,
        fullRef: String,
        expected: ChangePreviewProof?,
    ): ChangePreviewProof {
        if (person != owner || left-- <= 0) throw AutomationException(ErrorCode.REFRESH_FORBIDDEN, "change denied")
        return ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", fullRef, head, 1)
    }

    override fun load(
        branch: String,
        head: String,
        load: (Checkout) -> Bundle,
    ): Bundle = load(WorkflowBundles.checkout(dir, head, branch))

    companion object {
        const val REFRESHER = "refresher"
        private val HEAD = "c".repeat(40)
    }
}

private fun JsonObject.route() =
    getValue("decisions")
        .jsonArray
        .single()
        .jsonObject
        .text("route")

private const val DESK = "hartland-order-desk"
private const val SLOT = "model/maya/1"
private const val TRIAL = """, "slot": "$SLOT", "dryRun": true"""
private const val STATE = """"recipe": "still_blocked""""
private const val WRITES = """"workflow": "write_release""""
private const val KEY = """{"block": 7}"""

/** As the reference has it, for going back to a version without trials. */
private const val WITHDRAW =
    "UPDATE automation.runs SET client = 'withdrawn ' || id || ' ' || client WHERE slot IS NOT NULL"
private const val WORLDS = "model/worlds/hero.ttrm"
private val BLOCKS = listOf("block_id", "order_number", "state")

private val WORLD =
    """
    def client chat { keycloak_client: "chat", delivery: poll, may_impersonate: true, user_roles: [role.order_desk] }
    def grant { who: role.order_desk, recipe: *, as: identity.automation_decider }
    def grant { who: role.order_desk, workflow: write_release, as: identity.automation_decider }
    def deployment state { recipe: still_blocked, run_as: identity.automation_decider }
    def deployment write_release { workflow: write_release, run_as: identity.automation_decider }
    """

/** The same recipe under the same principal, for another client. */
private val OTHER_WORLD =
    """
    package hartland.worlds
    model world

    def world other {
        def engine erp { type: postgres }
        def engine automation { type: postgres }
        def storage erp_db { type: postgres, via: erp, hosts: [hartland] }
        def storage automation_db { type: postgres, via: automation, writable: ["*_verdict", "*_verdict_detail"] }
        def identity automation_decider {
            principal: "svc-hartland-automation",
            credential: TTR_CONN_AUTOMATION_DECIDER
        }
        def client other_chat { keycloak_client: "other-chat", delivery: poll, user_roles: [role.order_desk] }
        def grant { who: role.order_desk, recipe: *, as: identity.automation_decider }
        def deployment other_state { recipe: still_blocked, run_as: identity.automation_decider }
    }
    """.trimIndent()
