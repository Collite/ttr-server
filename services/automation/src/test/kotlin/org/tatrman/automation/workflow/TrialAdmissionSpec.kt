// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ChangePreviewProof
import org.tatrman.automation.bundle.PreviewAccess
import org.tatrman.automation.bundle.WorkflowBundles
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
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Admission of a trial: what is decided is the preview's; who may ask, and as whom it runs, is the served bundle's. */
class TrialAdmissionSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val chat = checkNotNull(Caller.of(realm.service("chat", listOf(ROLE))))
        val maya = realm.person("maya", listOf(ROLE))
        val karel = realm.person("karel", listOf(ROLE))

        fun bundle(
            world: String = WORLD,
            from: () -> Path = WorkflowBundles::compiledNow,
            change: (Path) -> Unit = {},
        ): Bundle {
            val dir = from()
            dir.resolve("model/worlds/hero.ttrm").let {
                it.writeText(it.readText().trimEnd().removeSuffix("}") + world + "\n}\n")
            }
            change(dir)
            return WorkflowBundles.load(dir).also { dir.toFile().deleteRecursively() }
        }

        fun Bundle.preview() = copy(id = PREVIEW, branch = SLOT)

        fun Bundle.text(name: String) =
            pieces
                .getValue(name)
                .manifest.fingerprints.text

        val main = bundle()
        val payment = main.text("release_payment_block")

        /** The recipe with another text, and what uses it compiled again. */
        val changed =
            bundle { dir ->
                for (it in dir.toFile().walk().filter { it.name == "manifest.json" }) {
                    it.writeText(it.readText().replace(payment, "sha256:" + "0".repeat(64)))
                }
            }.preview()

        val staging = LocalStagingStore(Files.createTempDirectory("trial-admission"))
        val door = PartsDoor()
        val performers =
            ServicePerformers(
                QueryCall(door, emptySet(), staging, 100),
                CallDefaults(),
                DecideStep(Decisions(door, 1000, 1_000_000, Long.MAX_VALUE), staging, Duration.ofSeconds(20)),
            )

        class Trials(
            private val preview: Bundle = changed,
            private val served: Bundle = main,
        ) {
            val lookedUp = mutableListOf<Pair<String, String>>()
            val asked = mutableListOf<String>()
            val fingerprints = mutableMapOf<String, String>()
            var unapproved = emptySet<String>()

            fun admit(
                of: String = """"recipe": "release_payment_block"""",
                more: String = """, "slot": "$SLOT", "dryRun": true""",
                user: String? = maya,
                key: String = "{}",
            ): Admitted {
                val approvals =
                    ApprovalReader { kind, name, fingerprint ->
                        asked += "$kind $name"
                        fingerprints["$kind $name"] = fingerprint
                        "$kind $name" !in unapproved
                    }
                val request = RunRequest.parse("""{$of, "key": $key, "requestId": "r"$more}""")
                val client =
                    ServedAdmission({ served }, performers, approvals, verifier) { slot, person ->
                        lookedUp += slot to person.sub
                        PreviewAccess(preview, PROOF) {}.takeIf { slot == SLOT && person.sub == "sub-maya" }
                    }.client(chat)
                return client.admit(request, client.user(user))
            }

            fun refused(
                of: String = """"recipe": "release_payment_block"""",
                more: String = """, "slot": "$SLOT", "dryRun": true""",
                user: String? = maya,
                key: String = "{}",
            ) = shouldThrow<RequestRefused> { admit(of, more, user, key) }
        }

        "a trial is pinned to the preview and decides by its text" {
            val admitted = Trials().admit()
            admitted.workflow.bundle shouldBe PREVIEW
            admitted.fingerprint shouldBe "sha256:" + "0".repeat(64)
            admitted.dryRun shouldBe true
            admitted.trial?.slot shouldBe SLOT
            admitted.trial?.person?.subject shouldBe "sub-maya"
            Trials().admit(more = """, "dryRun": true""").let {
                it.workflow.bundle shouldBe main.id
                it.fingerprint shouldBe payment
                it.trial shouldBe null
            }
        }

        "a trial that is not dry, or has a callback, is refused before the preview is looked for" {
            for ((more, field) in listOf(
                "" to "dryRun",
                """, "dryRun": false""" to "dryRun",
                """, "dryRun": true, "callback": {"address": "https://chat.test/x"}""" to "callback",
            )) {
                withClue(more) {
                    val trials = Trials()
                    val e = trials.refused(more = """, "slot": "$SLOT"$more""")
                    e.code.code to e.code.status.value shouldBe ("trial_invalid" to 422)
                    e.detail
                        ?.getValue("field")
                        ?.jsonPrimitive
                        ?.content shouldBe field
                    trials.lookedUp.shouldBeEmpty()
                }
            }
        }

        "a trial needs a user" {
            val trials = Trials()
            trials.refused(user = null).code.code shouldBe "user_required"
            trials.lookedUp.shouldBeEmpty()
        }

        "a slot that is not there and a preview of somebody else have one answer" {
            val unknown = Trials().refused(more = """, "slot": "model/maya/9", "dryRun": true""")
            val other = Trials().refused(user = karel)
            unknown.code.code to unknown.code.status.value shouldBe ("slot_unknown" to 404)
            other.code shouldBe unknown.code
            other.message shouldBe unknown.message
            other.detail shouldBe unknown.detail
        }

        "a trial that expects another bundle is refused, and the one there is named" {
            val e = Trials().refused(more = """, "slot": "$SLOT", "dryRun": true, "bundleId": "preview:old"""")
            e.code.code to e.code.status.value shouldBe ("preview_moved" to 409)
            e.detail
                ?.getValue("bundleId")
                ?.jsonPrimitive
                ?.content shouldBe PREVIEW
            Trials()
                .admit(more = """, "slot": "$SLOT", "dryRun": true, "bundleId": "$PREVIEW"""")
                .workflow.bundle shouldBe PREVIEW
        }

        "the grant, the deployment and as whom it runs are the served bundle's" {
            val own =
                "    def identity other { principal: \"svc-other\", credential: TTR_CONN_OTHER }" +
                    WORLD
                        .replace("def grant { who: role.order_desk, recipe: *, as: identity.automation_decider }", "")
                        .replace("def deployment pick_payment { $NAMED, deadline: 5 minutes }", "") +
                    "\n    def grant { who: role.order_desk, recipe: *, as: caller }" +
                    "\n    def deployment pick_payment { " +
                    "recipe: release_payment_block, run_as: caller, deadline: 9 minutes }" +
                    "\n    def deployment new_one { recipe: clerk_block, run_as: caller }"
            val moved =
                bundle(own) { dir ->
                    dir.resolve("model/worlds/hero.ttrm").let {
                        it.writeText(it.readText().replace("svc-hartland-automation", "svc-moved"))
                    }
                }
            val trials = Trials(moved.preview())
            val admitted = trials.admit()
            admitted.workflow.bundle shouldBe PREVIEW
            admitted.mode shouldBe "identity"
            admitted.identity shouldBe "automation_decider"
            admitted.acts shouldBe RunsAs("hero", "svc-hartland-automation", "TTR_CONN_AUTOMATION_DECIDER", false)
            admitted.workflow.deadline shouldBe Duration.ofMinutes(5)
            admitted.grant?.runAs?.wire shouldBe "identity.automation_decider"
            trials.fingerprints["deployment pick_payment"] shouldBe main.deploymentFps["pick_payment"]
            // It has no deployment where it counts.
            trials.refused(""""recipe": "clerk_block"""").code.code shouldBe "workflow_unknown"
        }

        "a piece that the preview does not have is unknown, and so is one of another kind" {
            val without =
                bundle { dir ->
                    for (gone in listOf(
                        "line_fits",
                        "decide_line",
                        "decide_lines",
                        "line_inside",
                        "lines_inside",
                        "judge_each",
                    )) {
                        dir.resolve("automation/$gone").toFile().deleteRecursively()
                    }
                }.preview()
            Trials(without).refused(""""recipe": "line_fits"""").code.code shouldBe "workflow_unknown"
            Trials().refused(""""workflow": "release_payment_block"""").code.code shouldBe "workflow_unknown"
        }

        "a deployment of a recipe is none of a workflow with its name, and the other way round" {
            val twice =
                main.copy(
                    pieces =
                        main.pieces +
                            ("decide_payment" to main.pieces.getValue("release_payment_block")) +
                            ("release_payment_block" to main.pieces.getValue("decide_payment")),
                )
            for (asked in listOf(
                """"recipe": "decide_payment"""",
                """"workflow": "release_payment_block"""",
                // Its deployment is there, and what has its name now is a workflow.
                """"recipe": "release_payment_block"""",
            )) {
                withClue(asked) {
                    Trials(served = twice).refused(asked, more = "", user = null).code.code shouldBe "workflow_unknown"
                }
            }
        }

        "whether a run can be performed is asked of the preview, and not of what is served" {
            fun decidingBy(engine: String) =
                bundle { dir ->
                    dir.resolve(WorkflowBundles.manifest("release_payment_block")).let {
                        val (before, decision) = it.readText().split("\"ruleSets\"", limit = 2)
                        it.writeText(before + "\"ruleSets\"" + decision.replaceFirst("\"duckdb\"", "\"$engine\""))
                    }
                }
            val other = decidingBy("drools")
            val refused = Trials(other.preview()).refused()
            refused.code.code shouldBe "workflow_not_supported"
            refused.message.orEmpty() shouldContain "decides by the engine drools"
            // The other way round the preview is what makes it possible.
            Trials(changed, served = other).admit().workflow.bundle shouldBe PREVIEW
        }

        "a workflow that runs one which only the preview has is tried, and no approval is asked of that one" {
            val whole = bundle(ASKING, WorkflowBundles::compiled)
            val served = whole.copy(pieces = whole.pieces - "answer_only")
            val trials = Trials(whole.preview(), served)
            val admitted = trials.admit(""""workflow": "ask_first"""", key = """{"outcome": "x", "message": "y"}""")
            admitted.trial?.slot shouldBe SLOT
            trials.asked.filter { it.endsWith(" ask_first") } shouldNotBe emptyList<String>()
            trials.asked.filter { it.endsWith(" answer_only") }.shouldBeEmpty()
        }

        "no approval is asked of what the preview changed" {
            val trials = Trials().apply { unapproved = setOf("recipe release_payment_block") }
            trials.admit().trial?.slot shouldBe SLOT
            trials.asked.filter { it == "recipe release_payment_block" }.shouldBeEmpty()
            // The same recipe as it is served needs one.
            trials.refused(more = """, "dryRun": true""").code.code shouldBe "not_approved"
        }

        for (missing in listOf(
            "values release_payment_block",
            "context open_invoices",
            "rule_set overdue_invoice",
            "deployment pick_payment",
        )) {
            "what the preview did not change needs its approval: the $missing" {
                val trials = Trials().apply { unapproved = setOf(missing) }
                trials.refused().let {
                    it.code.code to it.message shouldBe
                        ("not_approved" to "the $missing is not approved as it is served")
                }
            }
        }

        "the protocol's pins tell what was approved and what was not asked" {
            Trials()
                .admit()
                .pieces
                .map { it.jsonObject }
                .filter { "approval" !in it }
                .map { it.getValue("name").jsonPrimitive.content }
                .contains("release_payment_block") shouldBe true
        }

        "the key is the one the preview's recipe has" {
            val two =
                bundle { dir ->
                    dir.resolve(WorkflowBundles.manifest("release_payment_block")).let {
                        it.writeText(
                            it.readText().replace(
                                Regex("\"key\": \\[\\s*\"order_block.block_id\"\\s*]"),
                                """"key": ["order_block.block_id", "order_block.order_number"]""",
                            ),
                        )
                    }
                }.preview()
            Trials(two).admit(key = """{"block_id": 1, "order_number": 2}""").workflow.bundle shouldBe PREVIEW
            Trials(two).refused(key = """{"block_id": 1}""").code.code shouldBe "key_invalid"
        }

        "a named identity that takes no user ignores one in a dry run, and refuses one otherwise" {
            Trials().admit().user shouldBe null
            Trials().admit(more = """, "dryRun": true""").user shouldBe null
            Trials().refused(more = "").code.code shouldBe "user_not_accepted"
            // Dry by its deployment is dry.
            Trials().admit(""""recipe": "still_blocked"""", more = "").let {
                it.user shouldBe null
                it.dryRun shouldBe true
            }
        }

        "who has the run is kept beside who takes part in it" {
            val admitted = Trials().admit(""""recipe": "line_fits"""")
            admitted.mode shouldBe "on_behalf_of"
            admitted.user?.principal shouldBe "maya"
            admitted.trial?.person?.issuer shouldBe TestRealm.ISSUER
        }

        "a run of what is served says as whom it runs too" {
            Trials().admit(more = """, "dryRun": true""").acts shouldBe
                RunsAs("hero", "svc-hartland-automation", "TTR_CONN_AUTOMATION_DECIDER", false)
            Trials().admit(""""recipe": "line_fits"""", more = "").acts shouldBe RunsAs("hero", null, null, false)
        }

        "the preview is looked for once, for the person who asks" {
            val trials = Trials()
            trials.admit()
            trials.lookedUp shouldContainExactly listOf(SLOT to "sub-maya")
        }
    })

private const val ROLE = "hartland-order-desk"
private const val SLOT = "model/maya/1"
private const val PREVIEW = "preview:model/maya/1@aaaaaaaaaaaa"
private const val NAMED = "recipe: release_payment_block, run_as: identity.automation_decider"
private val PROOF =
    ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", "refs/heads/$SLOT", "a".repeat(40), 1)

private val WORLD =
    """
    def client chat { keycloak_client: "chat", delivery: poll, may_impersonate: true, user_roles: [role.order_desk] }
    def grant { who: role.order_desk, recipe: *, as: identity.automation_decider }
    def grant { who: role.order_desk, recipe: *, as: on_behalf_of }
    def deployment pick_payment { $NAMED, deadline: 5 minutes }
    def deployment pick_lines { recipe: line_fits, run_as: on_behalf_of }
    def deployment pick_state { recipe: still_blocked, run_as: identity.automation_decider, dry_run: true }
    """

/** For the bundles of the older compiler, whose `ask_first` runs `answer_only`. */
private val ASKING =
    """
    def client chat { keycloak_client: "chat", delivery: poll, may_impersonate: true, user_roles: [role.order_desk] }
    def grant { who: role.order_desk, workflow: ask_first, as: identity.automation_decider }
    def deployment ask_first { workflow: ask_first, run_as: identity.automation_decider }
    """
