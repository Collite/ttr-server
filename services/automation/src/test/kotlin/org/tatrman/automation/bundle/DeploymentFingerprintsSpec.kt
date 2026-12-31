// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.automation.api.approvalWorlds
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** An approval names a deployment by its fingerprint: one that moves without a change of the text takes the approval away. */
class DeploymentFingerprintsSpec :
    StringSpec({
        val asWorkflow = "workflow: release_blocked_order,\n        run_as"

        fun load(change: (String) -> String): Bundle {
            val dir = WorkflowBundles.compiled()
            dir.resolve("model/worlds/hero.ttrm").let { it.writeText(change(it.readText())) }
            return WorkflowBundles.load(dir)
        }

        fun with(vararg deployments: String) =
            load { it.trimEnd().removeSuffix("}") + deployments.joinToString("") { d -> "\n    $d" } + "\n}\n" }

        "the fingerprint of a workflow's deployment stays what it was" {
            val written =
                mapOf(
                    "of_answer_only" to "workflow: answer_only, run_as: author",
                    "of_ask_first" to "workflow: ask_first, run_as: caller",
                    "of_format_release" to
                        "workflow: format_release, run_as: identity.automation_decider, dry_run: true",
                    "of_pass_values" to "workflow: pass_values, run_as: on_behalf_of",
                    "of_quote_parcel" to
                        "workflow: quote_parcel, run_as: identity.automation_decider, deadline: 2 hours",
                    "of_rate_parcel" to "workflow: rate_parcel, run_as: identity.automation_decider, enabled: false",
                    "of_release_order" to
                        "workflow: release_order, run_as: author, review: { released: released_sample }",
                    "of_trailing_loop" to "workflow: trailing_loop, run_as: caller, enabled: false",
                    "of_trailing_names" to
                        "workflow: trailing_names, run_as: identity.automation_decider, user: gates_writes",
                )
            val b = with(*written.map { (name, says) -> "def deployment $name { $says }" }.toTypedArray())
            b.deploymentFps shouldBe FROZEN
        }

        "a deployment of a recipe loads beside the others" {
            val b = with("def deployment pick_payment { recipe: release_payment_block, run_as: author }")
            // The recipe is not in this commit.
            b.warnings shouldBe
                listOf(
                    "deployment pick_payment: the recipe release_payment_block is not loaded; it cannot be asked for",
                )
            b.worlds.values
                .single()
                .workflowDeployments shouldHaveSize 2
            b.deploymentFps.getValue("release_blocked_order") shouldBe FROZEN.getValue("release_blocked_order")
        }

        "the recipe is in the fingerprint of its deployment, and an approval speaks for its world" {
            fun of(recipe: String) = with("def deployment picked { recipe: $recipe, run_as: author }")
            val payment = of("release_payment_block")
            payment.deploymentFps.getValue("picked") shouldNotBe
                of("release_stock_block").deploymentFps.getValue("picked")
            approvalWorlds(payment, "deployment", "picked").map { it.name } shouldBe listOf("hero")
        }

        "the fingerprint of a recipe's deployment stays what it is, and names the recipe once" {
            val b =
                with(
                    "def deployment pick_payment { recipe: release_payment_block, run_as: author }",
                    "def deployment pick_stock { recipe: release_stock_block, run_as: identity.automation_decider, " +
                        "deadline: 2 hours, review: { release: released_sample } }",
                )
            b.deploymentFps.getValue("pick_payment") shouldBe
                Fingerprints.sha256(
                    """
                    deployment pick_payment
                    world=hero
                    recipe=release_payment_block
                    run_as=author
                    user=null
                    deadline=null
                    enabled=true
                    dry_run=false
                    review={}
                    target=null
                    {}
                    """.trimIndent(),
                )
            b.deploymentFps.getValue("pick_payment") shouldBe
                "sha256:ffcd0b5a207104321190c75510c50c0ab10f65db0ea2fdfe423b7817f0d60c88"
            b.deploymentFps.getValue("pick_stock") shouldBe
                "sha256:140e6e34ca5b71350f3bc5fe478ad37a1667ffa25b3aab358c85f2db4629b627"
        }

        "the rate of a review is in the fingerprint as the model writes it, and needs a new approval when it changes" {
            fun of(value: String): String {
                val dir = WorkflowBundles.compiled()
                dir.resolve("automation/operations.ttrm").let {
                    val before = it.readText()
                    it.writeText(before.replace("$SAMPLE 0.05 }", "$SAMPLE $value }"))
                    (value == "0.05" || it.readText() != before) shouldBe true
                }
                return WorkflowBundles.load(dir).deploymentFps.getValue("release_blocked_order")
            }
            of("0.05") shouldBe FROZEN.getValue("release_blocked_order")
            of("0.05") shouldBe
                Fingerprints.sha256(
                    """
                    deployment release_blocked_order
                    world=hero
                    workflow=release_blocked_order
                    run_as=identity.automation_decider
                    user=gates_writes
                    deadline=10 minutes
                    enabled=true
                    dry_run=false
                    review={released: released_sample = 0.05}
                    target=null
                    {}
                    """.trimIndent(),
                )
            listOf("0.05", "0.050", "0.1").map { of(it) }.toSet().size shouldBe 3
        }

        "a deployment of both, and one of neither, refuse the commit" {
            for (says in listOf(
                "workflow: answer_only, recipe: release_payment_block, run_as: author",
                "run_as: author",
            )) {
                withClue(says) {
                    val refused = shouldThrow<BundleInvalidException> { with("def deployment odd { $says }") }
                    refused.diagnostics.forEach { it shouldContain "deployment 'odd'" }
                }
            }
        }
    })

private const val SAMPLE = "def parameter released_sample { type: decimal, value:"

/**
 * Written down with the service as it was when a deployment could only be a workflow's. The two that have a `review` were
 * written down anew when the values of its parameters came in.
 */
private val FROZEN =
    mapOf(
        "release_blocked_order" to "sha256:9928e85c277e96601d09d1deaa0cf40aa14c9d43f18a7ea4d0a748889b712f02",
        "of_answer_only" to "sha256:c18d3c76de7d01adc1adb0126b61a3c17b0fd50fbec2c046ba9da555271de2d4",
        "of_ask_first" to "sha256:e3b43360e6068f8c80522829af1b10e3f08099660f2ca0793f0a0885bba24e16",
        "of_format_release" to "sha256:0c5edca44c5931e8b42bbe14ed45831d209b300015ddd5e272a0cd8afab7804a",
        "of_pass_values" to "sha256:4a81628c798adcb6a0ef2a788567ad866398bd0a61e4b2f17d547ad823e1ec01",
        "of_quote_parcel" to "sha256:106fa1f9111b16ab930fe9701fd45c81b6ab7d4081477b08c81e43ac0f3d36f1",
        "of_rate_parcel" to "sha256:f61c940dc5815351ce50e1df760868faf766a435533c2a977fe32833e8dd7139",
        "of_release_order" to "sha256:4941765d8fe0d119645fa353ad28734e55bd9a3a7ac33353cdce472b80616e04",
        "of_trailing_loop" to "sha256:515259cc26b8b14dc664a758ee863af7edafcac772ff571270ceeb37c7d4caba",
        "of_trailing_names" to "sha256:ef22d3bb60874b5627cb29678fcd0b04cdfad6b3e54d594ba9cf285b48a760bb",
    )
