// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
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

/** Admission of a request for a recipe by itself, on compiled recipes; nothing is started. */
class RecipeAdmissionSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val caller = checkNotNull(Caller.of(realm.service("process-engine", listOf("hartland-order-desk"))))

        fun bundle(
            world: String = WORLD,
            compared: Boolean = true,
            change: (Path) -> Unit = {},
        ): Bundle {
            val dir = WorkflowBundles.compiledNow()
            dir.resolve("model/worlds/hero.ttrm").let {
                it.writeText(it.readText().trimEnd().removeSuffix("}") + world + "\n}\n")
            }
            change(dir)
            return WorkflowBundles.load(dir, compared = compared).also { dir.toFile().deleteRecursively() }
        }
        val served = bundle()

        val door = PartsDoor()
        val staging = LocalStagingStore(Files.createTempDirectory("recipe-admission"))

        fun performers(decide: Boolean = true) =
            ServicePerformers(
                QueryCall(door, emptySet(), staging, 100),
                CallDefaults(),
                if (decide) {
                    DecideStep(
                        Decisions(door, 1000, 1_000_000, Long.MAX_VALUE),
                        staging,
                        Duration.ofSeconds(20),
                    )
                } else {
                    null
                },
            )

        fun admit(
            of: String,
            key: String = "{}",
            more: String = "",
            bundle: Bundle = served,
            performers: Performers = performers(),
            /** As `kind name`. */
            unapproved: Set<String> = emptySet(),
        ): Admitted {
            val approvals = ApprovalReader { kind, name, _ -> "$kind $name" !in unapproved }
            val request = RunRequest.parse("""{$of, "key": $key, "requestId": "r"$more}""")
            return ServedAdmission({ bundle }, performers, approvals, verifier) { _, _ -> null }
                .client(caller)
                .admit(request, null)
        }

        fun refused(block: () -> Unit) =
            shouldThrow<RequestRefused> { block() }.let {
                it.code.code to
                    it.message.orEmpty()
            }

        "a recipe is admitted on its deployment, with everything it uses" {
            val admitted = admit("""$RECIPE "release_payment_block"""", """{"block_id": 1}""")
            admitted.deployment shouldBe "pick_payment"
            admitted.mode shouldBe "caller"
            admitted.fingerprint shouldBe
                served.pieces
                    .getValue("release_payment_block")
                    .manifest.fingerprints.text
            admitted.workflow.bundle shouldBe served.id
            admitted.workflow.deadline shouldBe Duration.ofMinutes(5)
            admitted.pieces.map { p ->
                listOf("kind", "name").joinToString(" ") {
                    p.jsonObject
                        .getValue(it)
                        .jsonPrimitive.content
                }
            } shouldBe
                listOf(
                    "recipe release_payment_block",
                    "values release_payment_block",
                    "context open_invoices",
                    "rule_set overdue_invoice",
                    "deployment pick_payment",
                )
        }

        "a recipe or a deployment that is not there is unknown, and so is one of the other form" {
            for ((asked, more) in listOf(
                """$RECIPE "nothing"""" to "",
                """$RECIPE "notify_block"""" to "",
                """$RECIPE "clerk_block"""" to "",
                """$RECIPE "clerk_block"""" to """, "deployment": "clerk_off"""",
                """$RECIPE "release_blocked_order"""" to "",
                """$WORKFLOW "release_payment_block"""" to "",
                """$WORKFLOW "release_payment_block"""" to """, "deployment": "pick_payment"""",
                """$RECIPE "release_payment_block"""" to """, "deployment": "pick_lines"""",
                """$RECIPE "still_blocked"""" to "",
            )) {
                withClue("$asked$more") { refused { admit(asked, more = more) }.first shouldBe "workflow_unknown" }
            }
        }

        "of several deployments the request names one" {
            admit("""$RECIPE "still_blocked"""", more = """, "deployment": "state_b"""").deployment shouldBe "state_b"
            refused { admit("""$RECIPE "still_blocked"""") }.second shouldContain "the request must name one"
        }

        "a grant on the recipe, or on every one, opens it; one on workflows or for another identity does not" {
            fun granted(vararg grants: String) =
                bundle(
                    "\n    def deployment lines { recipe: line_fits, run_as: caller }\n" +
                        grants.joinToString("\n") { "    def grant { who: role.order_desk, $it }" },
                )
            for (opens in listOf("recipe: line_fits, as: caller", "recipe: *, as: caller")) {
                withClue(opens) {
                    admit("""$RECIPE "line_fits"""", bundle = granted(opens)).deployment shouldBe "lines"
                }
            }
            val others =
                granted(
                    "workflow: *, as: caller",
                    "recipe: still_blocked, as: caller",
                    "recipe: line_fits, as: author",
                    "recipe: *, as: identity.automation_decider",
                )
            refused { admit("""$RECIPE "line_fits"""", bundle = others) }.first shouldBe "no_grant"
        }

        for (missing in listOf(
            "recipe release_payment_block",
            "values release_payment_block",
            "context open_invoices",
            "rule_set overdue_invoice",
            "deployment pick_payment",
        )) {
            "without the approval of the $missing it is refused for that one" {
                refused { admit("""$RECIPE "release_payment_block"""", unapproved = setOf(missing)) } shouldBe
                    ("not_approved" to "the $missing is not approved as it is served")
            }
        }

        "the key has all of the recipe's key columns, or none" {
            for (fits in listOf("{}", """{"block_id": 1}""")) {
                withClue(fits) { admit("""$RECIPE "release_payment_block"""", fits).deployment shouldBe "pick_payment" }
            }
            for (wrong in listOf(
                """{"block": 1}""",
                """{"block_id": 1, "order_number": 2}""",
                """{"block_id": "1"}""",
                """{"block_id": 1.5}""",
                """{"block_id": null}""",
                """{"block_id": [1]}""",
            )) {
                withClue(wrong) {
                    refused { admit("""$RECIPE "release_payment_block"""", wrong) }.first shouldBe "key_invalid"
                }
            }
        }

        "of a key with two columns neither is asked for alone" {
            val two =
                bundle { dir ->
                    dir.resolve(WorkflowBundles.manifest("release_payment_block")).let {
                        val key = Regex("\"key\": \\[\\s*\"order_block.block_id\"\\s*]")
                        it.writeText(
                            it.readText().replace(
                                key,
                                """"key": ["order_block.block_id", "order_block.order_number"]""",
                            ),
                        )
                    }
                }

            fun ask(key: String) = admit("""$RECIPE "release_payment_block"""", key, bundle = two)
            ask("{}").deployment shouldBe "pick_payment"
            ask("""{"block_id": 1, "order_number": 2}""").deployment shouldBe "pick_payment"
            for ((key, lacks) in listOf(
                """{"block_id": 1}""" to "order_number is missing",
                """{"order_number": 2}""" to "block_id is missing",
            )) {
                val (code, message) = refused { ask(key) }
                code shouldBe "key_invalid"
                message shouldContain lacks
            }
        }

        "what this version cannot decide is not supported, by its name" {
            val more =
                bundle(
                    """
                    def grant { who: role.order_desk, recipe: *, as: caller }
                    def deployment by_switch { recipe: switch_block, run_as: caller }
                    def deployment by_model { recipe: release_comment_block, run_as: caller }
                    def deployment by_set { recipe: missing_given, run_as: caller }
                    """,
                )
            for ((recipe, why) in listOf(
                "switch_block" to "a switch of its own",
                "release_comment_block" to "asks an LLM, and no LLM gateway is set up",
                "missing_given" to
                    "decides over the set missing, which only a step of a workflow can give it",
            )) {
                withClue(recipe) {
                    val (code, message) = refused { admit("""$RECIPE "$recipe"""", bundle = more) }
                    code shouldBe "workflow_not_supported"
                    message shouldContain why
                }
            }
            val (code, message) =
                refused { admit("""$RECIPE "release_payment_block"""", performers = performers(decide = false)) }
            code shouldBe "workflow_not_supported"
            message shouldContain "nothing says where its verdicts go"
        }

        "a deployment on behalf of a user asks for one" {
            refused { admit("""$RECIPE "release_stock_block"""") }.first shouldBe "user_required"
        }

        "a recipe's deployment is loaded without a warning, unless its recipe is not there" {
            served.warnings.shouldBeEmpty()
            bundle("\n    def deployment lost { recipe: nothing, run_as: caller }\n").warnings shouldBe
                listOf("deployment lost: the recipe nothing is not loaded; it cannot be asked for")
        }

        "a workflow that names an older version of a recipe is refused, also where that version is still approved" {
            val world =
                """
                def grant { who: role.order_desk, workflow: decide_state, as: caller }
                def deployment states { workflow: decide_state, run_as: caller }
                """

            fun ask(bundle: Bundle) = admit("""$WORKFLOW "decide_state"""", """{"block": 1}""", bundle = bundle)
            val before = bundle(world)
            ask(before).deployment shouldBe "states"
            val text =
                before.pieces
                    .getValue("still_blocked")
                    .manifest.fingerprints.text
            // Read as a stored bundle, which is not compared.
            val moved =
                bundle(world, compared = false) { dir ->
                    dir.resolve(WorkflowBundles.manifest("still_blocked")).let {
                        it.writeText(it.readText().replace(text, "sha256:" + "0".repeat(64)))
                    }
                }
            // Every fingerprint that is asked about is approved, the older one too.
            refused { ask(moved) } shouldBe
                ("not_approved" to "the recipe still_blocked is not served as the piece that uses it names it")
        }
    })

private const val RECIPE = "\"recipe\":"
private const val WORKFLOW = "\"workflow\":"

private val WORLD =
    """
    def grant { who: role.order_desk, recipe: *, as: caller }
    def grant { who: role.order_desk, recipe: release_stock_block, as: on_behalf_of }
    def grant { who: role.order_desk, workflow: *, as: caller }
    def deployment pick_payment { recipe: release_payment_block, run_as: caller, deadline: 5 minutes }
    def deployment pick_stock { recipe: release_stock_block, run_as: on_behalf_of }
    def deployment pick_lines { recipe: line_fits, run_as: caller }
    def deployment clerk_off { recipe: clerk_block, run_as: caller, enabled: false }
    def deployment state_a { recipe: still_blocked, run_as: caller }
    def deployment state_b { recipe: still_blocked, run_as: caller }
    """
