// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.withClue
import java.util.concurrent.CopyOnWriteArrayList
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.Logged
import org.tatrman.automation.Loop
import org.tatrman.automation.Unreportable
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.BundleFixture.edit
import org.tatrman.automation.endsTheProcess
import org.tatrman.automation.endsWithItsScope
import org.tatrman.automation.outlivesItsWait
import org.tatrman.automation.config.BundleGitConfig
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * AU-server S0.2 T4 — `/refresh` over a real git repo (the fixture committed into a throwaway repo, read by
 * `GitArchiveStorage` the way the service reads the world's repo): all-or-nothing, a no-op for a commit already
 * loaded, previews beside the served bundle, and every refusal leaving the served bundle untouched.
 */
class RefreshSpec :
    StringSpec({
        fun source(repo: Path) =
            GitBundleSource(
                BundleGitConfig(repo.toUri().toString(), "master", "", null),
                Files.createTempDirectory("clones"),
            )

        suspend fun Bundles.refusal(branch: String? = null): AutomationException = shouldThrow { refresh(branch) }

        "the first refresh serves the branch's latest commit; a second with the same commit is a no-op" {
            val repo = BundleFixture.gitRepo()
            val book = MemoryBook()
            val bundles = BundleFixture.bundles(source(repo), book = book)
            val first = bundles.refresh()
            first.changed shouldBe true
            bundles.served shouldBe first.bundle
            bundles.latestCommit shouldBe first.bundle.commit
            first.bundle.author shouldBe "po" // the commit author, through the author map
            val again = bundles.refresh()
            again.changed shouldBe false
            again.bundle shouldBe first.bundle
            book.rows.keys shouldBe setOf(first.bundle.id)
        }

        "a new commit is loaded in full and swapped in" {
            val repo = BundleFixture.gitRepo()
            val bundles = BundleFixture.bundles(source(repo))
            val before = bundles.refresh().bundle
            val sha =
                BundleFixture.commit(repo) {
                    edit("automation/programs.json") {
                        it.replace("\"granularity\": \"parts\"", "\"granularity\": \"islands\"")
                    }
                }
            val after = bundles.refresh()
            after.changed shouldBe true
            after.bundle.commit shouldBe sha
            bundles.served!!.deploymentFps.getValue("release_n8n") shouldNotBe
                before.deploymentFps.getValue("release_n8n")
        }

        "an invalid commit is 422 bundle-invalid with every finding, and the served bundle stays" {
            val repo = BundleFixture.gitRepo()
            val bundles = BundleFixture.bundles(source(repo))
            val served = bundles.refresh().bundle
            val bad =
                BundleFixture.commit(repo) {
                    edit("automation/release_order/release_order.bundle/islands/overdue.rows.sql") { "$it-- edited\n" }
                }
            val e = bundles.refusal()
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            e.detail!!
                .jsonObject["diagnostics"]!!
                .jsonArray
                .map { it.jsonPrimitive.content } shouldContain
                "bundle release_order: island overdue — islands/overdue.rows.sql does not match its sha256"
            bundles.served shouldBe served
            bundles.latestCommit shouldBe bad
            bundles.refreshFailed shouldBe true
        }

        "a failing checkout is 502 checkout-failed and the served bundle stays" {
            val repo = BundleFixture.gitRepo()
            val bundles = BundleFixture.bundles(source(repo))
            val served = bundles.refresh().bundle
            repo.toFile().deleteRecursively()
            bundles.refusal().code shouldBe ErrorCode.CHECKOUT_FAILED
            bundles.served shouldBe served
            bundles.refreshFailed shouldBe true
        }

        "`?branch=` loads a preview beside the served bundle (D-111); a branch outside allowedBranches is 403" {
            val repo = BundleFixture.gitRepo()
            val branch = "model/maya/1"
            val sha =
                BundleFixture.commit(repo, branch = branch) {
                    edit("automation/automation.ttrm") { it.replace("value: 0.01", "value: 0.02") }
                }
            val proof = ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", "refs/heads/$branch", sha, 1)
            val owner =
                Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "unused", issuer = "https://realm.test")
            val bundles =
                BundleFixture.bundles(
                    source(repo),
                    allowed = listOf("model/maya/*"),
                    authority =
                        ChangePreviewAuthority { _, ref, _ ->
                            ref shouldBe proof.fullRef
                            proof
                        },
                )
            val served = bundles.refresh().bundle
            val preview = bundles.refresh(branch, owner).bundle
            preview.kind shouldBe BundleKind.PREVIEW
            preview.commit shouldBe sha
            preview.id shouldBe "preview:$branch@${sha.take(12)}"
            bundles.served shouldBe served
            bundles.previews().map { it.bundle } shouldBe listOf(preview)

            val e = shouldThrow<AutomationException> { bundles.refresh("model/other/1", owner) }
            e.code shouldBe ErrorCode.BRANCH_NOT_ALLOWED
        }

        "an authorized Change missing from Git is 502 checkout-failed with no published preview" {
            val clones = Files.createTempDirectory("clones")
            val source =
                GitBundleSource(BundleGitConfig(BundleFixture.gitRepo().toUri().toString(), "master", "", null), clones)
            val owner =
                Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "unused", issuer = "https://realm.test")
            val bundles =
                BundleFixture.bundles(
                    source,
                    allowed = listOf("model/maya/*"),
                    authority =
                        ChangePreviewAuthority { _, ref, _ ->
                            ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", ref, "a".repeat(40), 1)
                        },
                )
            bundles.refresh()
            shouldThrow<AutomationException> { bundles.refresh("model/maya/1", owner) }.code shouldBe
                ErrorCode.CHECKOUT_FAILED
            shouldThrow<AutomationException> { bundles.refresh("model/maya/2", owner) }.code shouldBe
                ErrorCode.CHECKOUT_FAILED
            bundles.previews().size shouldBe 0
            Files.list(clones).use { s -> s.map { it.fileName.toString() }.toList() } shouldBe listOf("master")
        }

        "a close ordered after final authorization fences subsequent access to an overlapping publication" {
            val branch = "model/maya/1"
            val head = "a".repeat(40)
            val proof = ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", "refs/heads/$branch", head, 1)
            val owner =
                Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "unused", issuer = "https://realm.test")
            val book = MemoryBook()
            var open = true
            val bundles =
                BundleFixture.bundles(
                    BundleSource { error("served checkout is not used") },
                    allowed = listOf("model/maya/*"),
                    book = book,
                    authority =
                        ChangePreviewAuthority { _, _, expected ->
                            if (!open) previewForbidden()
                            if (expected == proof) open = false
                            proof
                        },
                    previewSource =
                        PreviewBundleSource { change, sha, load ->
                            load(BundleFixture.checkout(branch = change, commit = sha))
                        },
                )
            val published = bundles.refresh(branch, owner).bundle
            book.rows.keys shouldBe setOf(published.id)
            val receipt = book.rows.getValue(published.id)
            bundles.visiblePreviews(owner).previews shouldBe emptyList()
            shouldThrow<AutomationException> { bundles.previewFor(published.id, owner) }.code shouldBe
                ErrorCode.BUNDLE_UNKNOWN
            shouldThrow<AutomationException> { bundles.refresh(branch, owner) }.code shouldBe
                ErrorCode.REFRESH_FORBIDDEN
            book.rows.getValue(published.id) shouldBe receipt
        }

        "an authorized touch extends idle expiry and an expired head is reloaded from source" {
            val clock = PreviewClock()
            val book = MemoryBook()
            val fixture = PreviewFixture(clock, book)
            val bundles = fixture.bundles
            val served = bundles.refresh().bundle
            val first = bundles.refresh(PreviewFixture.FIRST, fixture.owner).bundle

            clock.advance(Duration.ofHours(24).minusNanos(1))
            val stranger = fixture.owner.copy(sub = "sub-other")
            shouldThrow<AutomationException> { bundles.previewFor(first.id, stranger) }.code shouldBe
                ErrorCode.BUNDLE_UNKNOWN
            book.rows.getValue(first.id).second shouldBe first.loadedAt
            bundles
                .visiblePreviews(fixture.owner)
                .previews
                .single()
                .lastUsedAt shouldBe first.loadedAt
            bundles.previewFor(first.id, fixture.owner) shouldBe first
            book.rows.getValue(first.id).second shouldBe clock.instant()

            clock.advance(Duration.ofHours(1))
            val second = bundles.refresh(PreviewFixture.SECOND, fixture.owner).bundle
            clock.advance(Duration.ofHours(23))
            shouldThrow<AutomationException> { bundles.previewFor(first.id, fixture.owner) }.code shouldBe
                ErrorCode.BUNDLE_UNKNOWN
            bundles.previewFor(second.id, fixture.owner) shouldBe second

            val reloaded = bundles.refresh(PreviewFixture.FIRST, fixture.owner)
            reloaded.changed shouldBe true
            reloaded.bundle.id shouldBe first.id
            (reloaded.bundle === first) shouldBe false
            fixture.checkouts shouldBe listOf(PreviewFixture.FIRST, PreviewFixture.SECOND, PreviewFixture.FIRST)
            bundles.previews().map { it.bundle } shouldBe listOf(reloaded.bundle, second)
            bundles.served shouldBe served
            book.rows.keys shouldBe setOf(served.id, first.id, second.id)
        }

        "scheduled preview eviction reclaims entries without a refresh or an authorized read" {
            val clock = PreviewClock()
            val book = MemoryBook()
            val fixture = PreviewFixture(clock, book)
            val bundles = fixture.bundles
            val served = bundles.refresh().bundle
            val first = bundles.refresh(PreviewFixture.FIRST, fixture.owner).bundle
            clock.advance(Duration.ofHours(1))
            val second = bundles.refresh(PreviewFixture.SECOND, fixture.owner).bundle
            clock.advance(Duration.ofHours(23))

            coroutineScope {
                val sweep = launchPreviewEviction(bundles, interval = 5.milliseconds)
                try {
                    withTimeout(5_000) {
                        while (bundles.previews().size == 2) delay(5)
                    }
                } finally {
                    sweep.cancelAndJoin()
                }
            }
            bundles.previews().single().bundle shouldBe second
            bundles.served shouldBe served
            book.rows.keys shouldBe setOf(served.id, first.id, second.id)
        }

        "an eviction that fails is reported, and the next one happens" {
            val lost = SQLException("away", "08006")
            for (thrown in listOf(
                IllegalStateException("away"),
                lost,
                OutOfMemoryError("Java heap space"),
                Unreportable(),
            )) {
                var passes = 0
                val bundles =
                    mockk<Bundles> {
                        every { evictIdlePreviews() } answers { if (++passes == 1) throw thrown }
                    }
                Logged().use { logged ->
                    supervisorScope {
                        val sweep = launchPreviewEviction(bundles, interval = 5.milliseconds)
                        withTimeoutOrNull(2_000) { while (passes < 3) delay(5) }
                        sweep.cancelAndJoin()
                    }
                    (passes >= 3) shouldBe true
                    logged.of(Bundles::class.java) shouldBe
                        listOf(
                            "automation: idle previews could not be evicted; the next pass tries again" +
                                if (thrown === lost) ": java.sql.SQLException sqlstate=08006" else "",
                        ).filter { thrown !is Unreportable }
                }
            }
        }

        fun evictions(interval: kotlin.time.Duration): Loop =
            { wait, pass ->
                launchPreviewEviction(mockk { every { evictIdlePreviews() } answers { pass() } }, interval, wait)
            }

        "a wait that fails does not end the evictions" { outlivesItsWait(evictions(5.milliseconds)) }

        "the end of the service ends the evictions at once" { endsWithItsScope(evictions(1.hours)) }

        "the catalogue returns the current metadata after an overlapping same-head reload without touching it" {
            val clock = PreviewClock()
            val book = MemoryBook()
            val authorizing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val pauseNextAuthorization = AtomicBoolean(false)
            val fixture =
                PreviewFixture(
                    clock,
                    book,
                    beforeAuthorize = {
                        if (pauseNextAuthorization.compareAndSet(true, false)) {
                            authorizing.complete(Unit)
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                    },
                )
            val bundles = fixture.bundles
            bundles.refresh(PreviewFixture.FIRST, fixture.owner)
            val original = bundles.previews().single()

            coroutineScope {
                pauseNextAuthorization.set(true)
                val listing = async(Dispatchers.IO) { bundles.visiblePreviews(fixture.owner) }
                val current =
                    try {
                        withTimeout(10_000) { authorizing.await() }
                        clock.advance(Duration.ofHours(24))
                        bundles.evictIdlePreviews()
                        bundles.previews() shouldBe emptyList()
                        bundles.refresh(PreviewFixture.FIRST, fixture.owner).changed shouldBe true
                        bundles.previews().single().also {
                            it.proof shouldBe original.proof
                            (it.bundle === original.bundle) shouldBe false
                            it.lastUsedAt shouldBe clock.instant()
                            clock.advance(Duration.ofMinutes(1))
                        }
                    } finally {
                        release.countDown()
                    }

                val visible = listing.await().previews.single()
                visible.lastUsedAt shouldBe current.lastUsedAt
                (visible.bundle === current.bundle) shouldBe true
                bundles.previews().single().lastUsedAt shouldBe current.lastUsedAt
                book.rows.getValue(current.bundle.id).second shouldBe current.lastUsedAt
            }
        }

        "the lookups of one list are asked together under one bound, and what did not answer is left out and said" {
            val asked = CopyOnWriteArrayList<String>()
            var slow = emptySet<String>()
            val never = CountDownLatch(1)
            val fixture =
                PreviewFixture(
                    PreviewClock(),
                    MemoryBook(),
                    listBound = Duration.ofMillis(400),
                    askedFor = { ref ->
                        asked += ref
                        if (ref in slow) never.await(20, TimeUnit.SECONDS)
                    },
                )
            val bundles = fixture.bundles
            val both = listOf(PreviewFixture.FIRST, PreviewFixture.SECOND)
            for (branch in both) bundles.refresh(branch, fixture.owner)
            bundles.visiblePreviews(fixture.owner).let {
                it.previews.map { p -> p.bundle.branch } shouldBe both
                it.incomplete shouldBe false
            }

            slow = setOf("refs/heads/${PreviewFixture.FIRST}")
            bundles.visiblePreviews(fixture.owner).let {
                it.previews.map { p -> p.bundle.branch } shouldBe listOf(PreviewFixture.SECOND)
                it.incomplete shouldBe true
            }
            // Both are slow, and it is one bound: were they asked in turn, the second would not have been asked.
            slow = both.map { "refs/heads/$it" }.toSet()
            asked.clear()
            bundles.visiblePreviews(fixture.owner) shouldBe VisiblePreviews(emptyList(), incomplete = true)
            asked.toSet() shouldBe slow

            // Of another person's preview the lookup is not asked, and nothing is said.
            asked.clear()
            bundles.visiblePreviews(fixture.owner.copy(sub = "sub-other")) shouldBe
                VisiblePreviews(emptyList(), incomplete = false)
            asked.toList() shouldBe emptyList()
        }

        "a lookup that cannot be reached is no answer, and one that says no is one" {
            var refusal: ErrorCode? = null
            val fixture =
                PreviewFixture(
                    PreviewClock(),
                    MemoryBook(),
                    askedFor = { refusal?.let { throw AutomationException(it, "no") } },
                )
            fixture.bundles.refresh(PreviewFixture.FIRST, fixture.owner)
            for ((code, incomplete) in listOf(
                ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE to true,
                ErrorCode.REFRESH_FORBIDDEN to false,
                ErrorCode.CHANGE_HEAD_CHANGED to false,
            )) {
                refusal = code
                withClue(code) {
                    fixture.bundles.visiblePreviews(fixture.owner) shouldBe VisiblePreviews(emptyList(), incomplete)
                }
            }
        }

        "capacity is checked after authority and before checkout or ledger writes" {
            val clock = PreviewClock()
            val book = MemoryBook()
            val fixture = PreviewFixture(clock, book, max = 1)
            val bundles = fixture.bundles
            val served = bundles.refresh().bundle
            val first = bundles.refresh(PreviewFixture.FIRST, fixture.owner).bundle
            val before = book.rows.toMap()

            val stranger = fixture.owner.copy(sub = "sub-other")
            shouldThrow<AutomationException> { bundles.refresh(PreviewFixture.SECOND, stranger) }.code shouldBe
                ErrorCode.REFRESH_FORBIDDEN
            val full = shouldThrow<AutomationException> { bundles.refresh(PreviewFixture.SECOND, fixture.owner) }
            full.code shouldBe ErrorCode.PREVIEWS_FULL
            full.detail shouldBe null
            fixture.checkouts shouldBe listOf(PreviewFixture.FIRST)
            book.rows shouldBe before
            bundles.previews().single().bundle shouldBe first
            bundles.served shouldBe served

            bundles.refresh(PreviewFixture.FIRST, fixture.owner).changed shouldBe false
            fixture.head = "b".repeat(40)
            val replacement = bundles.refresh(PreviewFixture.FIRST, fixture.owner)
            replacement.changed shouldBe true
            bundles.previews().single().bundle shouldBe replacement.bundle

            clock.advance(Duration.ofHours(24))
            val admitted = bundles.refresh(PreviewFixture.SECOND, fixture.owner).bundle
            bundles.previews().single().bundle shouldBe admitted
            book.rows.keys shouldBe setOf(served.id, first.id, replacement.bundle.id, admitted.id)
        }

        "competing preview admissions cannot overbook and failed checkout cannot consume capacity" {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val book = MemoryBook()
            val fixture =
                PreviewFixture(PreviewClock(), book, max = 1) { branch ->
                    if (branch == PreviewFixture.FIRST) {
                        entered.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                        throw CheckoutFailedException("fixture refused checkout")
                    }
                }
            val bundles = fixture.bundles
            coroutineScope {
                val attempt =
                    async {
                        shouldThrow<AutomationException> { bundles.refresh(PreviewFixture.FIRST, fixture.owner) }
                    }
                try {
                    entered.await()
                    shouldThrow<AutomationException> {
                        bundles.refresh(
                            PreviewFixture.SECOND,
                            fixture.owner,
                        )
                    }.code shouldBe
                        ErrorCode.REFRESH_IN_PROGRESS
                } finally {
                    release.countDown()
                }
                attempt.await().code shouldBe ErrorCode.CHECKOUT_FAILED
            }
            bundles.previews() shouldBe emptyList()
            book.rows shouldBe emptyMap()
            val admitted = bundles.refresh(PreviewFixture.SECOND, fixture.owner).bundle
            bundles.previews().single().bundle shouldBe admitted
        }

        "a checkout that fails for lack of memory ends the process, of the served branch and of a preview" {
            // As the library for git reports it: an exception of its own, with the error behind it.
            val lack = IllegalStateException("object too large", OutOfMemoryError("Java heap space"))
            for ((cause, ends) in listOf(lack to true, IllegalStateException("away") to false)) {
                val failed = CheckoutFailedException("fixture refused checkout", cause)
                withClue("$cause") {
                    endsTheProcess { BundleFixture.bundles(BundleSource { throw failed }).refresh() } shouldBe ends
                    val fixture = PreviewFixture(PreviewClock(), MemoryBook(), max = 1) { throw failed }
                    endsTheProcess { fixture.bundles.refresh(PreviewFixture.FIRST, fixture.owner) } shouldBe ends
                }
            }
        }

        "one refresh at a time: a second one meanwhile is 409 refresh-in-progress" {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val slow =
                BundleSource { branch ->
                    entered.complete(Unit)
                    release.await(10, TimeUnit.SECONDS)
                    BundleFixture.checkout(branch = branch)
                }
            val bundles = BundleFixture.bundles(slow)
            runBlocking {
                coroutineScope {
                    val first = async { bundles.refresh() }
                    entered.await()
                    bundles.refusal().code shouldBe ErrorCode.REFRESH_IN_PROGRESS
                    release.countDown()
                    first.await().changed shouldBe true
                }
            }
        }
    })

private class PreviewClock : Clock() {
    @Volatile private var now = BundleFixture.clock.instant()

    override fun getZone(): ZoneId = BundleFixture.clock.zone

    override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)

    override fun instant(): Instant = now

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }
}

private class PreviewFixture(
    clock: Clock,
    book: BundleBook,
    max: Int = 16,
    listBound: Duration = Duration.ofSeconds(20),
    beforeAuthorize: () -> Unit = {},
    askedFor: (String) -> Unit = {},
    beforeLoad: (String) -> Unit = {},
) {
    val owner = Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "unused", issuer = "https://realm.test")
    val checkouts = mutableListOf<String>()
    var head = "a".repeat(40)
    private val checkout = BundleFixture.checkout()
    val bundles =
        BundleFixture.bundles(
            BundleSource { checkout },
            allowed = listOf("model/maya/*"),
            book = book,
            authority =
                ChangePreviewAuthority { person, ref, _ ->
                    if (person.subject != owner.sub) previewForbidden()
                    beforeAuthorize()
                    askedFor(ref)
                    ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", ref, head, 1)
                },
            previewSource =
                PreviewBundleSource { branch, sha, load ->
                    checkouts += branch
                    beforeLoad(branch)
                    load(checkout.copy(branch = branch, commit = sha))
                },
            clock = clock,
            maxPreviews = max,
            listBound = listBound,
        )

    companion object {
        const val FIRST = "model/maya/1"
        const val SECOND = "model/maya/2"
    }
}
