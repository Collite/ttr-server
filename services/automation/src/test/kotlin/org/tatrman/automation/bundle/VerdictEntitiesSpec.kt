// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.tatrman.automation.Logged
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The table of a recipe's verdicts has the recipe's name and not its package: a commit has one entity of that name. */
class VerdictEntitiesSpec :
    StringSpec({
        val entity = "wish_block_verdict"
        val catalog = "wish_block/wish_block.bundle/catalog"
        val own = "automation/$catalog/$entity.ttrm"

        /** Changes a file of the recipe's bundle and its sum in the manifest. */
        fun Path.rewrite(
            file: String,
            change: (String) -> String,
        ) {
            val before = resolve(file).readText()
            val after = change(before)
            withClue("$file has changed") { (after != before) shouldBe true }
            resolve(file).writeText(after)
            resolve(WorkflowBundles.manifest("wish_block")).let {
                it.writeText(it.readText().replace(Fingerprints.sha256(before), Fingerprints.sha256(after)))
            }
        }

        /** The recipe is of the package [name], as a compiler makes it that reads a `package` line. */
        fun Path.movedTo(name: String) {
            for (file in listOf(own, "automation/$catalog/wish_block.ttrm")) {
                rewrite(file) { it.replace("package automation.generated\n", "package $name\n") }
            }
        }

        /** Another recipe of the same name, with its whole bundle, in a folder below [folder]. */
        fun Path.second(folder: String) {
            val there = resolve("automation/$folder/wish_block")
            copyFixtureTree(resolve("automation/wish_block"), there)
            for (file in there.toFile().walk().filter { it.extension == "ttrm" }) {
                file.writeText(
                    file
                        .readText()
                        .replace("package automation.generated\n", "package credit.generated\n")
                        .replace("def attribute block_id {", "def attribute credit_line {"),
                )
            }
        }

        /** One more definition of [name] in a file of its own. */
        fun Path.define(
            file: String,
            head: String,
            name: String = entity,
        ) = resolve(file).let {
            it.parent.createDirectories()
            it.writeText("$head\n\ndef entity $name { attributes: [def attribute run { type: text, isKey: true }] }\n")
        }

        fun findings(change: Path.() -> Unit): List<String> {
            val dir = WorkflowBundles.compiledNow().apply(change)
            return shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics
        }

        fun twice(
            other: String,
            name: String = entity,
            recipe: String = "wish_block",
            first: String = "in the package automation.generated ($own)",
        ) = "bundle $recipe: the entity $name is defined twice in this commit: $first and $other. Both would write " +
            "the table $name. Give one of the two recipes another name, or take its files out of the commit"

        "two recipes of one name in two packages refuse the commit, whichever file comes last" {
            for (folder in listOf("zone", "credit")) {
                findings { second(folder) } shouldBe
                    listOf(twice("in the package credit.generated (automation/$folder/$catalog/$entity.ttrm)"))
            }
        }

        "an entity of the name in the model's folder refuses it too, and one of another namespace or in no bundle" {
            findings {
                define("model/wishes.ttrm", "package credit.generated\nmodel er")
            } shouldContainExactlyInAnyOrder
                listOf(
                    "<reconcile>: Duplicate er.entity qname '$entity' contributed by sources [model, automation] at " +
                        "priority 100",
                    twice("in the package credit.generated (model/wishes.ttrm)"),
                )
            findings { define("automation/wishes.ttrm", "package credit\nmodel er schema credit") } shouldBe
                listOf(twice("in the package credit (automation/wishes.ttrm)"))
        }

        "every definition beside the recipe's own is named" {
            findings {
                second("zone")
                define("automation/wishes.ttrm", "package credit\nmodel er")
            } shouldContainExactlyInAnyOrder
                listOf(
                    twice("in the package credit.generated (automation/zone/$catalog/$entity.ttrm)"),
                    twice("in the package credit (automation/wishes.ttrm)"),
                )
        }

        "a recipe whose catalog has no entity is to be compiled again, also when another file has one" {
            fun Path.without() = rewrite(own) { it.replace("def entity $entity ", "def entity wishes_of_before ") }
            val again = "compile the recipe again"
            findings { without() } shouldBe listOf("bundle wish_block: its catalog has no entity $entity; $again")
            findings {
                without()
                define("automation/wishes.ttrm", "package credit\nmodel er")
            } shouldBe
                listOf(
                    "bundle wish_block: its catalog has no entity $entity (there is one in the package credit " +
                        "(automation/wishes.ttrm)); $again",
                )
        }

        "the two other entities of an older recipe are its own as well" {
            for (name in listOf("settle_verdict_detail", "settle_verdict_current")) {
                val dir = BundleFixture.copy()
                dir.define("automation/more.ttrm", "package credit\nmodel er", name)
                val own = "automation/settle/settle.bundle/catalog/settle_verdict.ttrm"
                shouldThrow<BundleInvalidException> { BundleFixture.load(dir) }.diagnostics shouldContain
                    twice(
                        "in the package credit (automation/more.ttrm)",
                        name,
                        "settle",
                        "in the package hartland.automation.generated ($own)",
                    )
            }
        }

        fun replica(
            book: MemoryBook,
            commits: List<Path>,
            compared: Boolean = true,
        ): Bundles {
            var next = 0
            return Bundles(
                "master",
                PreviewsConfig(emptyList(), 24),
                { WorkflowBundles.checkout(commits[next], commit = "$next".repeat(40)).also { next++ } },
                WorkflowBundles.loader(compared = compared),
                book,
            )
        }

        "a bundle that was stored with two of one name is served on, and its runs get it when another is served" {
            val book = MemoryBook()
            val two = WorkflowBundles.compiledNow().apply { second("zone") }
            // As a version of the service without this rule took the commit.
            val earlier = replica(book, listOf(two, WorkflowBundles.compiledNow()), compared = false)
            val id = earlier.refresh().bundle.id
            val started = replica(book, emptyList())
            started.start()
            started.served?.id shouldBe id
            earlier.refresh().changed shouldBe true
            val later = replica(book, emptyList())
            later.follow()
            later.served.shouldNotBeNull().id shouldNotBe id
            later.bundle(id)?.id shouldBe id
        }

        val said =
            "recipe wish_block: its verdicts were of the package automation.generated and are now of " +
                "orders.generated, in the same table $entity. If this is another recipe, give it another name. " +
                "If it has moved, name the new package in TRANSLATE_PLACED_PACKAGES"

        "a recipe whose entity is of another package than in the served bundle is named, in the answer and in the log" {
            val moved = WorkflowBundles.compiledNow().apply { movedTo("orders.generated") }
            val bundles = replica(MemoryBook(), listOf(WorkflowBundles.compiledNow(), moved, moved))
            Logged().use { log ->
                val first = bundles.refresh().bundle
                first.warnings.shouldBeEmpty()
                bundles.refresh().bundle.warnings shouldBe listOf(said)
                bundles.served.shouldNotBeNull().warnings shouldBe listOf(said)
                log.of(Bundles::class.java) shouldBe listOf("automation: $said")
                // The next commit has it as the served one has.
                bundles.refresh().let {
                    it.changed shouldBe true
                    it.bundle.warnings.shouldBeEmpty()
                }
            }
        }

        "a preview names it too, against what is served" {
            val moved = WorkflowBundles.compiledNow().apply { movedTo("orders.generated") }
            val branch = "model/maya/1"
            val head = "b".repeat(40)
            val proof = ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", "refs/heads/$branch", head, 1)
            val bundles =
                Bundles(
                    "master",
                    PreviewsConfig(listOf("model/maya/*"), 24),
                    { WorkflowBundles.checkout(WorkflowBundles.compiledNow()) },
                    WorkflowBundles.loader(),
                    MemoryBook(),
                    previewAuthority = ChangePreviewAuthority { _, _, _ -> proof },
                    previewSource =
                        PreviewBundleSource { _, _, load ->
                            load(WorkflowBundles.checkout(moved, commit = head, branch = branch))
                        },
                    refreshRoles = setOf("ops"),
                )
            val served = bundles.refresh().bundle
            val maya =
                Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "unused", issuer = "https://realm.test")
            val preview = bundles.refresh(branch, maya).bundle
            preview.kind shouldBe BundleKind.PREVIEW
            preview.warnings shouldBe listOf(said)
            bundles.served shouldBe served
            served.warnings.shouldBeEmpty()
        }

        "the first bundle of a service says nothing of packages" {
            val moved = WorkflowBundles.compiledNow().apply { movedTo("orders.generated") }
            val first = replica(MemoryBook(), listOf(moved)).refresh()
            first.changed shouldBe true
            first.bundle.warnings.shouldBeEmpty()
        }
    })
