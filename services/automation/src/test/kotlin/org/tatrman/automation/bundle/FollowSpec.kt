// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import java.time.Clock
import java.time.Duration

/** Several replicas over one shared book: only the one that refreshes has a repository. */
class FollowSpec :
    StringSpec({
        val noGit = BundleSource { error("git was read") }

        fun replica(
            book: MemoryBook,
            source: BundleSource = noGit,
            branch: String = "master",
            clock: Clock = BundleFixture.clock,
            prepare: (Bundle) -> Unit = {},
            refreshed: (String) -> Unit = {},
            deploy: (Bundle) -> Unit = {},
        ) = Bundles(
            branch,
            PreviewsConfig(emptyList(), 24),
            source,
            RecipeLoader(BundleFixture.authorMap, clock),
            book,
            clock,
            prepare = prepare,
            refreshed = refreshed,
            deploy = deploy,
        )

        /** A repository whose branch stands at [commit]. */
        class Repository(
            var commit: String = "a".repeat(40),
        ) : BundleSource {
            override fun checkout(branch: String) = BundleFixture.checkout(commit = commit, branch = branch)
        }

        "a replica serves what another one refreshed, from its start and at the next request" {
            val book = MemoryBook()
            val repository = Repository()
            val a = replica(book, repository)
            val first = a.refresh().bundle
            var prepared = 0
            val b = replica(book, prepare = { prepared++ })
            b.start()
            b.served.shouldNotBeNull().id shouldBe first.id
            b.served.shouldNotBeNull().author shouldBe first.author

            repository.commit = "b".repeat(40)
            val second = a.refresh().bundle
            b.follow()
            b.served.shouldNotBeNull().id shouldBe second.id
            b.latestCommit shouldBe second.commit
            // The tables are prepared once after a start, and otherwise by the replica that refreshes.
            prepared shouldBe 1
        }

        "who works without a request asks for the clients that are served now, and gets none of an earlier bundle" {
            val book = MemoryBook()
            val repository = Repository()
            val a = replica(book, repository)
            var broken = false
            val b = replica(book, repository, deploy = { check(!broken) { "the engine's database is gone" } })
            b.clients() shouldBe null
            val first = a.refresh().bundle
            b.clients() shouldBe first.worlds.values.flatMap { it.clients }
            b.served?.id shouldBe first.id
            // Only git is away: what is served has not changed.
            val gone = replica(book, { throw CheckoutFailedException("git is away") })
            gone.follow()
            shouldThrow<AutomationException> { gone.refresh() }
            gone.refreshFailed shouldBe true
            gone.clients().shouldNotBeNull()
            broken = true
            repository.commit = "b".repeat(40)
            a.refresh()
            b.clients() shouldBe null
            b.served?.id shouldBe first.id
        }

        "a refresh to what another replica already serves changes nothing" {
            val book = MemoryBook()
            val repository = Repository()
            val a = replica(book, repository)
            val b = replica(book, repository)
            a.refresh()
            b.refresh().changed shouldBe false
            repository.commit = "b".repeat(40)
            a.refresh().changed shouldBe true
            b.refresh().changed shouldBe false
        }

        "of two refreshes at once the later one is refused, and both serve the first" {
            val book = MemoryBook()
            val a = replica(book, Repository())
            a.refresh()
            val quick = replica(book, Repository("b".repeat(40)))
            val slow =
                replica(
                    book,
                    { branch ->
                        kotlinx.coroutines.runBlocking { quick.refresh() }
                        BundleFixture.checkout(commit = "c".repeat(40), branch = branch)
                    },
                )
            shouldThrow<AutomationException> { slow.refresh() }.code shouldBe ErrorCode.REFRESH_IN_PROGRESS
            slow.follow()
            slow.served.shouldNotBeNull().commit shouldBe "b".repeat(40)
        }

        "a stored file that has changed refuses the bundle; what is served stays, and a refresh repairs it" {
            val book = MemoryBook()
            val repository = Repository()
            val a = replica(book, repository)
            val b = replica(book, repository)
            val first = a.refresh().bundle
            b.follow()
            repository.commit = "b".repeat(40)
            val second = a.refresh().bundle
            val good = book.files.getValue(second.id)
            // A blank line in the model: the bundle would load, and be another one.
            val changed = good.first { it.path.startsWith("model/") && it.path.endsWith(".ttrm") }
            book.files[second.id] =
                good.map {
                    if (it === changed) BundleFile(it.path, it.sha256, it.content + '\n'.code.toByte()) else it
                }
            b.follow()
            b.served.shouldNotBeNull().id shouldBe first.id
            b.refreshFailed shouldBe true
            b.refresh().changed shouldBe true
            b.served.shouldNotBeNull().id shouldBe second.id
            b.refreshFailed shouldBe false
        }

        "every replica gives the engine a bundle before it serves it; one that cannot counts it and says so" {
            val book = MemoryBook()
            val deployed = mutableListOf<String>()
            val outcomes = mutableListOf<String>()
            val repository = Repository()
            val a = replica(book, repository, deploy = { deployed += "a ${it.commit.first()}" })
            var broken = false
            val b =
                replica(book, refreshed = outcomes::add, deploy = {
                    check(!broken) { "the engine's database is gone" }
                    deployed += "b ${it.commit.first()}"
                })
            val first = a.refresh().bundle
            b.follow()
            repository.commit = "b".repeat(40)
            a.refresh()
            deployed shouldBe listOf("a a", "b a", "a b")
            broken = true
            b.follow()
            b.served?.id shouldBe first.id
            b.refreshFailed shouldBe true
            outcomes shouldBe listOf(Bundles.NOT_FOLLOWED)
        }

        "a stored path that leaves the bundle's directory is refused" {
            val file = BundleFile("model/../../outside", Fingerprints.sha256(ByteArray(0)), ByteArray(0))
            shouldThrow<IllegalStateException> { BundleFiles.unpacked(listOf(file)) {} }.message shouldContain "outside"
        }

        "the slot of another branch is not followed" {
            val book = MemoryBook()
            replica(book, Repository()).refresh()
            val other = replica(book, Repository("b".repeat(40)), branch = "next")
            other.start()
            other.served.shouldNotBeNull().branch shouldBe "next"
        }

        "a step gets the bundle its run was started with, also when another is served" {
            val book = MemoryBook()
            val repository = Repository()
            val a = replica(book, repository)
            val first = a.refresh().bundle
            repository.commit = "b".repeat(40)
            a.refresh()
            val b = replica(book)
            b.follow()
            val held = b.bundle(first.id).shouldNotBeNull()
            held.commit shouldBe first.commit
            b.bundle(first.id) shouldBe held
            b.bundle("served:master@000000000000") shouldBe null
        }

        "a preview made on one replica is its owner's on the other, until one of them evicts it" {
            val branch = "model/maya/1"
            val owner = Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "-", issuer = "https://realm.test")
            val other = owner.copy(sub = "sub-tom", principal = "tom")
            val book = MemoryBook()
            var now = BundleFixture.LOADED_AT
            val clock =
                object : Clock() {
                    override fun getZone() = java.time.ZoneOffset.UTC

                    override fun withZone(zone: java.time.ZoneId) = this

                    override fun instant() = now
                }
            var head = "a".repeat(40)

            fun previewing(preview: PreviewBundleSource) =
                BundleFixture.bundles(
                    Repository("f".repeat(40)),
                    allowed = listOf("model/*"),
                    book = book,
                    authority =
                        ChangePreviewAuthority { person, ref, _ ->
                            if (person.subject != owner.sub) {
                                throw AutomationException(ErrorCode.REFRESH_FORBIDDEN, "no")
                            }
                            ChangePreviewProof("change", "17", ref, head, 1)
                        },
                    previewSource = preview,
                    clock = clock,
                    maxPreviews = 1,
                )
            val a = previewing { name, commit, load -> load(BundleFixture.checkout(commit = commit, branch = name)) }
            val b = previewing { _, _, _ -> error("git was read") }
            val first = a.refresh(branch, owner).bundle

            b.previewFor(first.id, owner).id shouldBe first.id
            b.visiblePreviews(owner).previews.map { it.bundle.id } shouldBe listOf(first.id)
            b.visiblePreviews(other).previews shouldBe emptyList()
            shouldThrow<AutomationException> { b.previewFor(first.id, other) }.code shouldBe ErrorCode.BUNDLE_UNKNOWN
            shouldThrow<AutomationException> { b.refresh("model/maya/2", owner) }.code shouldBe ErrorCode.PREVIEWS_FULL

            // Used on one replica, it is not idle on the other.
            now = now.plus(Duration.ofHours(20))
            b.previewFor(first.id, owner)
            now = now.plus(Duration.ofHours(20))
            a.previewFor(first.id, owner).id shouldBe first.id

            head = "b".repeat(40)
            val second = a.refresh(branch, owner).bundle
            shouldThrow<AutomationException> { b.previewFor(first.id, owner) }.code shouldBe ErrorCode.BUNDLE_UNKNOWN
            b.previewFor(second.id, owner).id shouldBe second.id

            now = now.plus(Duration.ofHours(24))
            a.evictIdlePreviews()
            b.visiblePreviews(owner).previews shouldBe emptyList()
            b.previews() shouldBe emptyList()
        }
    })
