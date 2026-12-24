// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import io.kotest.matchers.nulls.shouldNotBeNull
import org.tatrman.automation.bundle.BundleKind
import org.tatrman.automation.bundle.ChangePreviewProof
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.SharedPreview
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.bundle.BundleFiles as CheckoutFiles
import org.tatrman.automation.bundle.Bundles as Registry
import java.nio.file.Files
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.bundle.Checkout
import org.tatrman.automation.identity.AuthorMap
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

private val ROOT = Path.of("src/test/resources/bundles/hartland")

/**
 * AU-server S0.2 — the ledger's side of the bundle registry on a real Postgres: one `bundles` row per loaded
 * bundle (a reload of the commit updates it, a preview's `last_used_at` moves on use), and the `approvals` read a
 * deployment's staleness asks — an `approved` row of the kind, for the object, under exactly the fingerprint.
 */
class LedgerBundlesSpec :
    StringSpec({
        LedgerTestDb.ready()
        beforeTest { LedgerTestDb.reset() }

        val book = LedgerBundles()
        val loader = BundleLoader(AuthorMap(emptyMap()))
        val bundle =
            loader.load(
                Checkout(
                    ROOT,
                    "master",
                    "c".repeat(40),
                    "Ops",
                    "ops@hartland.example",
                ),
                BundleKind.SERVED,
            )

        val files = CheckoutFiles.read(ROOT)

        "a loaded bundle is one row; publishing it again updates the row" {
            book.publish(bundle, files, null) shouldBe true
            book.publish(bundle, files, bundle.id) shouldBe true
            transaction {
                val rows = Bundles.selectAll().toList()
                rows.size shouldBe 1
                rows.single()[Bundles.id] shouldBe bundle.id
                rows.single()[Bundles.kind] shouldBe "served"
                rows.single()[Bundles.commit] shouldBe bundle.commit
                rows.single()[Bundles.modelFp] shouldBe bundle.modelFp
            }
        }

        "touch moves last_used_at" {
            book.publish(bundle, files, null)
            val at = Instant.parse("2026-10-20T08:00:00Z")
            book.touch(bundle.id, at)
            transaction { Bundles.selectAll().single()[Bundles.lastUsedAt]!!.toInstant() shouldBe at }
        }

        "the stored files are the checkout's, byte for byte, and load as the same bundle" {
            book.publish(bundle, files, null)
            val stored = book.stored(bundle.id).shouldNotBeNull()
            stored.files.associate { it.path to it.sha256 } shouldBe files.associate { it.path to it.sha256 }
            stored.files.forEach { Files.readAllBytes(ROOT.resolve(it.path)) shouldBe it.content }
            stored.author shouldBe bundle.author
            val replica = Registry("master", PreviewsConfig(emptyList(), 24), { error("git was read") }, loader, book)
            replica.follow()
            val followed = replica.served.shouldNotBeNull()
            followed.id shouldBe bundle.id
            followed.author shouldBe bundle.author
            followed.modelFp shouldBe bundle.modelFp
            followed.programFps shouldBe bundle.programFps
            followed.deploymentFps shouldBe bundle.deploymentFps
            followed.recipes.mapValues { it.value.manifestFile } shouldBe
                bundle.recipes.mapValues { it.value.manifestFile }
        }

        "the slot moves only from the bundle the refresh saw; the same bundle twice is agreement" {
            val next = bundle.copy(id = "served:master@dddddddddddd", commit = "d".repeat(40))
            book.publish(bundle, files, null) shouldBe true
            book.publish(next, files, null) shouldBe false
            book.stored(next.id) shouldBe null
            book.served()?.bundleId shouldBe bundle.id
            book.publish(next, files, bundle.id) shouldBe true
            book.publish(next, files, bundle.id) shouldBe true
            book.publish(bundle, files, bundle.id) shouldBe false
            book.served()?.bundleId shouldBe next.id
        }

        "a preview has a slot of its own until it is idle; its files stay" {
            val branch = "model/maya/1"
            val preview = bundle.copy(id = "preview:$branch@cccccccccccc", kind = BundleKind.PREVIEW, branch = branch)
            val shared =
                SharedPreview(
                    PreviewPerson("https://realm.test", "sub-maya"),
                    ChangePreviewProof("change", "17", "refs/heads/$branch", "c".repeat(40), 1),
                )
            book.publish(bundle, files, null)
            val at = Instant.parse("2026-10-20T08:00:00Z")
            book.publishPreview(preview, files, shared, at)
            val slot = book.previews().single()
            slot.lastUsedAt shouldBe at
            slot.branch shouldBe branch
            slot.bundleId shouldBe preview.id
            slot.preview shouldBe shared
            book.served()?.bundleId shouldBe bundle.id
            book.evictPreviews(slot.lastUsedAt.minusMillis(1))
            book.previews().size shouldBe 1
            book.evictPreviews(slot.lastUsedAt)
            book.previews() shouldBe emptyList()
            book.served()?.bundleId shouldBe bundle.id
            book.stored(preview.id).shouldNotBeNull().kind shouldBe BundleKind.PREVIEW
        }

        "an approval counts for its kind, object and exact fingerprint, and only while approved" {
            fun approve(
                kind: String,
                obj: String,
                fp: String,
                status: String = "approved",
                at: Instant = Instant.parse("2026-10-19T06:00:00Z"),
            ) = transaction {
                Approvals.insert {
                    it[id] = UUID.randomUUID()
                    it[objectKind] = if (kind == "values") "recipe" else kind
                    it[Approvals.obj] = obj
                    when (kind) {
                        "recipe" -> it[fpText] = fp
                        "values" -> it[fpValues] = fp
                        else -> it[Approvals.fp] = fp
                    }
                    it[Approvals.kind] = kind
                    it[approver] = "po"
                    it[Approvals.at] = at.atOffset(ZoneOffset.UTC)
                    it[Approvals.status] = status
                }
            }
            approve("recipe", "release_order", "sha256:t1")
            approve("values", "release_order", "sha256:v1")
            approve("deployment", "release_n8n", "sha256:d1", status = "superseded")
            book.approved("recipe", "release_order", "sha256:t1") shouldBe true
            book.approved("recipe", "release_order", "sha256:t2") shouldBe false
            book.approved("values", "release_order", "sha256:v1") shouldBe true
            book.approved("values", "settle", "sha256:v1") shouldBe false
            book.approved("deployment", "release_n8n", "sha256:d1") shouldBe false
            book.latestApproved("recipe", "release_order") shouldBe "sha256:t1"
            book.latestApproved("deployment", "release_n8n") shouldBe null
            val snapshot = book.snapshot(listOf("release_order", "release_n8n"))
            approve("recipe", "release_order", "sha256:t2", at = Instant.parse("2026-10-20T06:00:00Z"))
            book.latestApproved("recipe", "release_order") shouldBe "sha256:t2"
            snapshot.latestApproved("recipe", "release_order") shouldBe "sha256:t1"
            snapshot.approved("recipe", "release_order", "sha256:t2") shouldBe false
            snapshot.approved("values", "release_order", "sha256:v1") shouldBe true
        }
    })
