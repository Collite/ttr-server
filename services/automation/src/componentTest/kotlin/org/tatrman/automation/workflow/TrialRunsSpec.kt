// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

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
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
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
        ) = BundleReplica(name, { WorkflowBundles.checkout(main) }, performers, changes) { bundles ->
            ServedAdmission(
                { bundles.served },
                performers,
                ApprovalReader { kind, piece, _ -> approved("$kind $piece") },
                verifier,
                bundles::previewAt,
            )
        }

        fun deciding(door: PartsDoor): Performers {
            val staging = LocalStagingStore(Files.createTempDirectory("trial-runs"))
            val decide = DecideStep(Decisions(door, 1_000, 1_000_000), staging, Duration.ofSeconds(60))
            return ServicePerformers(QueryCall(door, emptySet(), staging, 100), CallDefaults(), decide)
        }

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
            changed.resolve(WorkflowBundles.manifest("write_release")).let { file ->
                val text =
                    WorkflowBundles
                        .load(main)
                        .pieces
                        .getValue("write_release")
                        .manifest.fingerprints.text
                file.writeText(file.readText().replace(text, "sha256:" + "0".repeat(64)))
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

    fun closesAfter(answers: Int) {
        left = answers
    }

    override fun authorize(
        person: PreviewPerson,
        fullRef: String,
        expected: ChangePreviewProof?,
    ): ChangePreviewProof {
        if (person != owner || left-- <= 0) throw AutomationException(ErrorCode.REFRESH_FORBIDDEN, "change denied")
        return ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", fullRef, HEAD, 1)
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
