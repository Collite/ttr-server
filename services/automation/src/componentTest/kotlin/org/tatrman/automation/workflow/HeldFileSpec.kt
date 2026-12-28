// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleFiles
import org.tatrman.automation.bundle.BundleInvalidException
import org.tatrman.automation.bundle.BundleKind
import org.tatrman.automation.bundle.ChangePreviewProof
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.SharedPreview
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowBundles.bpmn
import org.tatrman.automation.bundle.WorkflowBundles.editBpmn
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.ledger.LedgerBundles
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** One file per process key: what the ledger and the engine hold, and what is taken beside it. */
class HeldFileSpec :
    StringSpec({
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.copy()
        }
        afterEach { dir.toFile().deleteRecursively() }

        val name = "format_answer"
        val key = WorkflowBundles.FORMAT_ANSWER
        val finding = "the key $key is held with other content"

        fun String.changed() = replace("\"P30D\"", "\"P31D\"").also { check(it != this) }

        fun replica(replica: String = "r0") = BundleReplica(replica, { WorkflowBundles.checkout(dir) })

        fun WorkflowRig.emptyEngine() {
            for (table in listOf("act_ge_bytearray", "act_re_procdef", "act_re_deployment")) {
                execute("DELETE FROM engine.$table")
            }
        }

        fun WorkflowRig.versions(of: String = key) =
            rows("SELECT version_ FROM engine.act_re_procdef WHERE key_ = ? ORDER BY 1", of) { it.getInt(1) }

        fun BundleReplica.refused(): String {
            val before = bundles.served?.id
            commit = "f".repeat(40)
            val e = shouldThrow<AutomationException> { refresh() }
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            bundles.served?.id shouldBe before
            return "${e.detail}"
        }

        "the ledger and the engine hold a workflow's file under its key" {
            replica().use {
                it.refresh()
                val file = dir.resolve(bpmn(name)).readText()
                LedgerBundles().under(name, key)?.decodeToString() shouldBe file
                it.rig.engine
                    .held(key)
                    ?.decodeToString() shouldBe file
                LedgerBundles().under("route_order", key) shouldBe null
                LedgerBundles().under(name, "${key.dropLast(1)}x") shouldBe null
                it.rig.engine.held("${key.dropLast(1)}x") shouldBe null
            }
        }

        "the same file from the next commit is taken, on every replica and after a restart" {
            replica().use {
                it.refresh()
                it.commit = "1".repeat(40)
                it.refresh()
                it.rig.versions() shouldContainExactly listOf(1)
            }
            replica("r1").use {
                it.bundles.follow()
                it.bundles.served?.commit shouldBe "1".repeat(40)
                it.rig.engine.start()
                it.rig.versions() shouldContainExactly listOf(1)
            }
        }

        "a commit with other content under a key that the ledger holds is refused" {
            replica().use {
                it.refresh()
                it.rig.emptyEngine()
                dir.editBpmn(name) { f -> f.changed() }
                it.refused() shouldContain "bundle $name: $finding"
            }
        }

        "a commit with other content under a key that the engine holds is refused" {
            replica().use {
                it.refresh()
                it.rig.execute("DELETE FROM automation.bundle_files")
                dir.editBpmn(name) { f -> f.changed() }
                it.refused() shouldContain "bundle $name: $finding"
            }
        }

        "a stored file that does not belong to its key holds nothing" {
            replica().use {
                it.refresh()
                val changed = dir.resolve(bpmn(name)).readText().changed()
                it.rig.execute(
                    "UPDATE automation.bundle_files SET content = ? WHERE path = ?",
                    changed.toByteArray(),
                    bpmn(name),
                ) shouldBe 1
                it.rig.execute(
                    "UPDATE engine.act_ge_bytearray SET bytes_ = ? WHERE name_ = ?",
                    changed.toByteArray(),
                    "$key.bpmn",
                ) shouldBe 1
                it.commit = "1".repeat(40)
                it.refresh().commit shouldBe "1".repeat(40)
                it.rig.versions() shouldContainExactly listOf(1, 2)
            }
        }

        "a file is held in the ledger whatever its name is" {
            dir.resolve(bpmn(name)).let { Files.move(it, it.resolveSibling("manifest.json")) }
            dir.resolve(WorkflowBundles.manifest(name)).let {
                it.writeText(it.readText().replace("bpmn/$name.bpmn", "bpmn/manifest.json"))
            }
            val file = dir.resolve(bpmn(name)).resolveSibling("manifest.json").readText()
            replica().use {
                it.refresh()
                LedgerBundles().under(name, key)?.decodeToString() shouldBe file
            }
        }

        // ---- when a bundle is stored ----

        val files by lazy { WorkflowBundles.copy().let { BundleFiles.read(it, emptySet()) } }
        val right by lazy { WorkflowBundles.load(WorkflowBundles.copy()) }

        /** The bundle with other content in the workflow's file, as it is given to the ledger. */
        fun other(): Bundle {
            val piece = right.pieces.getValue(name)
            return right.copy(
                id = "served:master@ffffffffffff",
                commit = "f".repeat(40),
                pieces = right.pieces + (name to LoadedPiece(piece.manifest, piece.bpmn!!.changed())),
            )
        }
        val shared =
            SharedPreview(
                PreviewPerson("https://realm.test", "sub-maya"),
                ChangePreviewProof("change", "17", "refs/heads/model/maya/1", "f".repeat(40), 1),
            )

        "a bundle with other content under a held key is not stored, served or as a preview" {
            val book = LedgerBundles()
            book.publish(right, files, null) shouldBe true
            shouldThrow<BundleInvalidException> { book.publish(other(), files, right.id) }.diagnostics shouldBe
                listOf("bundle $name: $finding")
            val preview =
                other().copy(
                    id = "preview:model/maya/1@ffffffffffff",
                    kind = BundleKind.PREVIEW,
                    branch = "model/maya/1",
                )
            shouldThrow<BundleInvalidException> {
                book.publishPreview(preview, files, shared, Instant.now())
            }.diagnostics shouldBe listOf("bundle $name: $finding")
            book.served()?.bundleId shouldBe right.id
            book.previews() shouldBe emptyList()
            book.stored(preview.id) shouldBe null
            book.publishPreview(preview.copy(pieces = right.pieces), files, shared, Instant.now())
            book.previews().single().bundleId shouldBe preview.id
        }

        "of two bundles that are stored at once the second one sees the files of the first" {
            val book = LedgerBundles()
            book.publish(right, files, null)
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { c ->
                c.autoCommit = false
                // The files are stored by a transaction that is not at its end yet.
                c.exec("DELETE FROM automation.bundle_files")
                c.commit()
                c.query("SELECT 1 FROM pg_advisory_xact_lock(hashtext('automation/bundles'))") { it.getInt(1) }
                val own = files.single { it.path == bpmn(name) }
                c.exec(
                    "INSERT INTO automation.bundle_files (bundle_id, path, sha256, content) VALUES (?, ?, ?, ?)",
                    right.id,
                    own.path,
                    own.sha256,
                    own.content,
                )
                val second = CompletableFuture.supplyAsync { runCatching { book.publish(other(), files, right.id) } }
                await("the second one waits") {
                    LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { look ->
                        look.createStatement().use { s ->
                            s
                                .executeQuery(
                                    "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                                ).use {
                                    it.next()
                                    it.getInt(1).takeIf { n -> n > 0 }
                                }
                        }
                    }
                }
                c.commit()
                val e = second.get(20, TimeUnit.SECONDS).exceptionOrNull()
                (e as BundleInvalidException).diagnostics shouldBe listOf("bundle $name: $finding")
            }
        }

        // ---- the engine by itself ----

        "the engine takes no second file under a key, and the same file makes no second version" {
            replica().use {
                it.refresh()
                val workflow = right.workflows().single { w -> w.name == name }
                it.rig.engine.deploy(workflow)
                shouldThrow<BundleInvalidException> {
                    it.rig.engine.deploy(workflow.copy(bpmn = workflow.bpmn.changed()))
                }.diagnostics.single() shouldContain finding
                it.rig.versions() shouldContainExactly listOf(1)
            }
        }

        for (own in listOf("ttr_recipe", "ttr_direct")) {
            "a process of the service's own can have other content in the next version: $own" {
                replica().use {
                    it.refresh()
                    it.rig.engine.start()
                    it.rig.execute(
                        "UPDATE engine.act_ge_bytearray SET bytes_ = bytes_ || convert_to(E'\\n', 'UTF8') WHERE name_ = ?",
                        "$own.bpmn",
                    ) shouldBe 1
                }
                replica("r1").use {
                    it.bundles.follow()
                    it.rig.engine.start()
                    it.rig.versions(own) shouldContainExactly listOf(1, 2)
                }
            }
        }
    })
