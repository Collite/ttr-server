// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.runBlocking
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.WorkflowBundles.bpmn
import org.tatrman.automation.bundle.WorkflowBundles.editBpmn
import org.tatrman.automation.bundle.WorkflowBundles.manifest
import org.tatrman.automation.bundle.WorkflowBundles.rewrite
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.workflow.workflows
import java.nio.file.Files
import java.time.Instant
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The loader takes one file per process key. */
class HeldFilesSpec :
    StringSpec({
        val loop = "trailing_loop"
        val key = "wf_trailing_loop_c4498910ac36"
        val file = WorkflowBundles.compiled().resolve(bpmn(loop)).readBytes()
        val other = "another file".toByteArray()
        val finding = "bundle trailing_loop: the key $key is held with other content"

        /** What a place answers that holds [held] under the one key, and nothing under any other. */
        fun holding(held: ByteArray) = HeldFiles { _, k -> held.takeIf { k == key } }

        fun loading(vararg held: HeldFiles) =
            WorkflowBundles.loader(held = held.toList()).load(
                WorkflowBundles.checkout(WorkflowBundles.compiled()),
                BundleKind.SERVED,
            )

        "a file whose key is held with the same content is taken" {
            loading(holding(file), holding(file)).pieces.containsKey(loop) shouldBe true
        }

        "a file whose key is held with other content is refused, whichever place holds it" {
            for (places in listOf(
                listOf(holding(other)),
                listOf(holding(file), holding(other)),
                listOf(holding(other), holding(file)),
                listOf(holding(other), holding(other)),
            )) {
                shouldThrow<BundleInvalidException> { loading(*places.toTypedArray()) }.diagnostics shouldBe
                    listOf(finding)
            }
        }

        "what is held is looked at before the forms of the file" {
            val dir = WorkflowBundles.compiled().apply { editBpmn(loop) { it.replace("== 'failed'", "== 'zzz'") } }
            val e =
                shouldThrow<BundleInvalidException> {
                    WorkflowBundles.loader(held = listOf(holding(file))).load(
                        WorkflowBundles.checkout(dir),
                        BundleKind.SERVED,
                    )
                }
            e.diagnostics.size shouldBe 2
            e.diagnostics.first() shouldBe finding
        }

        "content of the same length is other content" {
            val held = file.copyOf().also { it[it.lastIndex]++ }
            shouldThrow<BundleInvalidException> { loading(holding(held)) }.diagnostics shouldBe listOf(finding)
        }

        "every place is asked for the workflow and its key" {
            val asked = mutableListOf<Pair<String, String>>()
            loading({ workflow, k -> null.also { asked += workflow to k } })
            (loop to key in asked) shouldBe true
            asked.size shouldBe WorkflowBundles.load(WorkflowBundles.compiled()).workflows().size
        }

        "a refresh to a commit with such a file is refused, and the served bundle stays" {
            var held = file
            var commit = "a".repeat(40)
            val bundles =
                Bundles(
                    "master",
                    PreviewsConfig(emptyList(), 24),
                    { WorkflowBundles.checkout(WorkflowBundles.compiled(), commit) },
                    WorkflowBundles.loader(held = listOf(HeldFiles { _, k -> held.takeIf { k == key } })),
                    MemoryBook(),
                )
            val served = runBlocking { bundles.refresh() }.bundle
            held = other
            commit = "b".repeat(40)
            val e = shouldThrow<AutomationException> { runBlocking { bundles.refresh() } }
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            "${e.detail}" shouldContain finding
            bundles.served?.id shouldBe served.id
            bundles.refreshFailed shouldBe true
        }

        val maya = Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "unused", issuer = "https://realm.test")

        fun registry(
            book: BundleBook,
            vararg held: HeldFiles,
        ) = Bundles(
            "master",
            PreviewsConfig(listOf("model/maya/*"), 24),
            { WorkflowBundles.checkout(WorkflowBundles.compiled()) },
            WorkflowBundles.loader(held = held.toList()),
            book,
            previewAuthority = { _, ref, _ ->
                ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", ref, "a".repeat(40), 1)
            },
            previewSource = { branch, commit, load ->
                load(WorkflowBundles.checkout(WorkflowBundles.compiled(), commit, branch))
            },
            refreshRoles = setOf("ops"),
        )

        "a preview with such a file is refused at its refresh" {
            val bundles = registry(MemoryBook(), holding(other))
            val e = shouldThrow<AutomationException> { runBlocking { bundles.refresh("model/maya/1", maya) } }
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            "${e.detail}" shouldContain finding
            bundles.previews().shouldBeEmpty()
        }

        "a stored bundle with such a file is not served after a restart or on a second replica, and no run gets it" {
            val book = MemoryBook()
            val id = runBlocking { registry(book).refresh() }.bundle.id
            val second = registry(book, holding(other))
            second.follow()
            second.served shouldBe null
            shouldThrow<BundleInvalidException> { second.bundle(id) }.diagnostics shouldBe listOf(finding)
        }

        "the same file from a second bundle, and as a preview beside the served one, is taken" {
            val book = MemoryBook()
            val first = registry(book, book)
            runBlocking { first.refresh() }
            runBlocking { registry(book, book).refresh("model/maya/1", maya) }.changed shouldBe true
            registry(book, book).also { it.follow() }.served?.id shouldBe first.served?.id
        }

        "a file is held whatever its name is" {
            val name = "bpmn/manifest.json"
            val dir = WorkflowBundles.compiled()
            dir.resolve(bpmn(loop)).let { Files.move(it, it.resolveSibling("manifest.json")) }
            dir.resolve(manifest(loop)).let { it.writeText(it.readText().replace("bpmn/$loop.bpmn", name)) }
            val book = MemoryBook()
            val bundle = WorkflowBundles.load(dir)
            book.publish(bundle, BundleFiles.read(dir), null)
            book.under(loop, key) shouldBe file
        }

        "what another replica stored in the meantime refuses the bundle too" {
            /** Its answer is asked for when the bundle is stored. */
            class Late(
                private val book: MemoryBook = MemoryBook(),
            ) : BundleBook by book {
                override fun publish(
                    bundle: Bundle,
                    files: List<BundleFile>,
                    expected: String?,
                ): Boolean = throw BundleInvalidException(listOf(finding))

                override fun publishPreview(
                    bundle: Bundle,
                    files: List<BundleFile>,
                    preview: SharedPreview,
                    at: Instant,
                ): Unit = throw BundleInvalidException(listOf(finding))
            }
            for (branch in listOf(null, "model/maya/1")) {
                val bundles = registry(Late())
                val e = shouldThrow<AutomationException> { runBlocking { bundles.refresh(branch, maya) } }
                e.code shouldBe ErrorCode.BUNDLE_INVALID
                "${e.detail}" shouldContain finding
                bundles.served shouldBe null
                bundles.previews().shouldBeEmpty()
                bundles.refreshFailed shouldBe (branch == null)
            }
        }

        // ---- which of the stored files is held ----

        "held is the first file under the key that has the compiler's forms and its own key" {
            val changed = file.decodeToString().replace("== 'failed'", "== 'zzz'").toByteArray()
            val foreign = file.decodeToString().replace("targetRef=\"a_", "targetRef=\"count_").toByteArray()
            val dir =
                WorkflowBundles.compiled().apply {
                    rewrite(
                        loop,
                    ) { it.replace("blocks__gate\" targetRef=\"a_", "blocks__gate\" targetRef=\"count_") }
                }
            val another = dir.resolve(bpmn(loop)).readText().toByteArray()
            for (before in listOf(changed, foreign, another, other, byteArrayOf(-1), ByteArray(0))) {
                HeldFiles.first(key, sequenceOf(before)) shouldBe null
                HeldFiles.first(key, sequenceOf(before, file, before)) shouldBe file
            }
            HeldFiles.first(key, emptySequence()) shouldBe null
            val again = file.copyOf()
            HeldFiles.first(key, sequenceOf(file, again)) shouldBeSameInstanceAs file
            // The one with a key of its own is held under that.
            val own = checkNotNull(WorkflowFileCheck.keyOf(another.decodeToString()))
            HeldFiles.first(own, sequenceOf(file, another)) shouldBe another
        }
    })
