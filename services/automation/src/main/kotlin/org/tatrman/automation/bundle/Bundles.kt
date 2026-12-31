// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import org.tatrman.automation.EndOfMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.databaseError
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.pause
import org.tatrman.automation.rest
import org.tatrman.ttr.metadata.model.WorldClient
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes

/** What a slot points to: the served branch's bundle, or a [preview]'s. */
data class BundleSlot(
    val branch: String,
    val bundleId: String,
    val lastUsedAt: Instant,
    val preview: SharedPreview? = null,
)

/** Whose preview it is, and what allowed it. */
@Serializable
data class SharedPreview(
    val owner: PreviewPerson,
    val proof: ChangePreviewProof,
)

/**
 * The part of the registry all replicas share, in the ledger: one row per loaded bundle, the files it was loaded from,
 * and the slots that say which bundle is served; a preview's `last_used_at` moves on use.
 */
interface BundleBook : HeldFiles {
    /** What the replicas serve; null when no refresh has ended yet. */
    fun served(): BundleSlot?

    fun previews(): List<BundleSlot>

    /**
     * Stores the bundle and serves it, unless another replica has moved the slot on from [expected]. As [publishPreview],
     * it refuses a bundle with a file under a key that is held with other content by then.
     */
    fun publish(
        bundle: Bundle,
        files: List<BundleFile>,
        expected: String?,
    ): Boolean

    fun publishPreview(
        bundle: Bundle,
        files: List<BundleFile>,
        preview: SharedPreview,
        at: Instant,
    )

    /** Null for a bundle without files. */
    fun stored(id: String): StoredBundle?

    fun touch(
        id: String,
        at: Instant,
    )

    /** Frees the slots of the previews last used at [until] or before. */
    fun evictPreviews(until: Instant)
}

/** A preview bundle (D-111) and when it was last used. */
data class Preview(
    val bundle: Bundle,
    val lastUsedAt: Instant,
    val owner: PreviewPerson,
    val proof: ChangePreviewProof,
)

/** The previews a person sees; [incomplete] when the lookup gave no answer about one of their own. */
data class VisiblePreviews(
    val previews: List<Preview>,
    val incomplete: Boolean,
)

/** Selection proves visibility. [confirm] proves entitlement again immediately before a run claim. */
class PreviewAccess(
    val bundle: Bundle,
    val proof: ChangePreviewProof,
    val confirm: () -> Unit,
)

/** What a refresh did: [changed] = a new commit was loaded and swapped in; false = the commit was already served. */
data class RefreshOutcome(
    val bundle: Bundle,
    val changed: Boolean,
)

/**
 * The bundle registry (D-47, D-74, D-111): the **served** bundle every deployment runs, and **previews** — other
 * branches loaded beside it. A refresh is all-or-nothing: the commit is checked out and loaded in full before it
 * replaces anything, so a failing checkout (`502 checkout-failed`) or an invalid commit (`422 bundle-invalid`)
 * leaves the served bundle untouched. One refresh at a time — a second one meanwhile is `409 refresh-in-progress`,
 * never queued (the CI call, the poll and a person may race; the loser retries). Refreshing a commit already
 * loaded is a no-op. A preview branch must match `previews.allowedBranches` (an exact name, or a prefix ending in
 * `*`) — else `403 branch-not-allowed`. Any other failure (the ledger's `bundles` write, say) fails the refresh as
 * well: the served bundle stays, health's `refreshFailed` turns true, and the exception goes on to the caller.
 *
 * Several replicas serve one bundle: a refresh stores the files it loaded and moves the shared slot in [book], and every
 * replica calls [follow] before it admits a request. Only the replica a refresh reaches reads git.
 * [refreshed] counts every outcome (`automation_refresh_total`, §10): `loaded`, `unchanged`, `not-followed`, or the error code.
 */
class Bundles(
    private val servedBranch: String,
    private val previewsConfig: PreviewsConfig,
    private val source: BundleSource,
    private val loader: BundleLoader,
    private val book: BundleBook,
    private val clock: Clock = Clock.systemUTC(),
    private val refreshed: (outcome: String) -> Unit = {},
    /** Validated served-bundle DDL runs before publication; preview bundles get no tables (P4). */
    private val prepare: (Bundle) -> Unit = {},
    /** Gives the engine the workflows of a bundle before this replica serves it. */
    private val deploy: (Bundle) -> Unit = {},
    private val previewAuthority: ChangePreviewAuthority? = null,
    private val previewSource: PreviewBundleSource? = source as? PreviewBundleSource,
    /** Who may refresh a preview; to see and use one's own asks no role. The route asks the role for the served branch. */
    private val refreshRoles: Set<String> = emptySet(),
    /** How long the lookups of one list of previews may take together. */
    private val listBound: Duration = Duration.ofSeconds(7),
) {
    @Volatile
    var served: Bundle? = null
        private set

    /** The latest commit the served branch's last refresh saw — also when it did not load. */
    @Volatile
    var latestCommit: String? = null
        private set

    /** The last refresh of the served branch failed (health's `refreshFailed`). */
    @Volatile
    var refreshFailed: Boolean = false
        private set

    private val previews = ConcurrentHashMap<String, Preview>()
    private val lock = Mutex()

    /** Held while a shared slot and what this replica holds for it are brought together. */
    private val following = Any()

    /** The bundle this replica could not load from its stored files, and when it tries again. */
    private var refused: Pair<String, Instant>? = null

    /** Bundles that are no longer served and that steps still ask for; the one not asked for longest goes first. */
    private val earlier =
        object : LinkedHashMap<String, Bundle>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Bundle>) = size > EARLIER_BUNDLES
        }

    /** At start: what the other replicas serve, and the branch's latest commit from git only when there is nothing. */
    suspend fun start() {
        withContext(Dispatchers.IO) { follow() }
        if (served == null) refresh()
    }

    /**
     * Serves what the shared slot points to, loaded from the stored files. A bundle that does not load leaves what is
     * served as it is, as a failed refresh does.
     */
    fun follow() {
        if (servedSlot() == null) return
        synchronized(following) {
            val slot = servedSlot() ?: return
            if (refused?.let { (id, again) -> id == slot.bundleId && clock.instant() < again } == true) return
            try {
                val bundle = checkNotNull(fromFiles(slot.bundleId)) { "it has no stored files" }
                // The replica that refreshed has prepared the tables; after a start, this version of the service must.
                if (served == null) prepare(bundle)
                deploy(bundle)
                served = bundle
                latestCommit = bundle.commit
                refreshFailed = false
                refused = null
                log.info("automation: served now follows {}", bundle.id)
            } catch (e: Exception) {
                EndOfMemory.tell(e)
                refreshFailed = true
                refused = slot.bundleId to clock.instant().plus(TRY_AGAIN)
                refreshed(NOT_FOLLOWED)
                log.error(
                    "automation: {} is served by the other replicas and does not load here{}",
                    slot.bundleId,
                    e.databaseError(),
                    e,
                )
            }
        }
    }

    /**
     * The clients of the bundle that the replicas serve now, for work that no request begins: this replica takes a new one
     * first. Null when nothing is served, and while the new one does not load here: the earlier one no longer holds then.
     */
    fun clients(): List<WorldClient>? {
        if (servedSlot() != null) {
            follow()
            if (servedSlot() != null) return null
        }
        return served?.worlds?.values?.flatMap { it.clients }
    }

    /** The shared slot when it is ahead of this replica. The slot of another branch is not this configuration's. */
    private fun servedSlot(): BundleSlot? =
        book.served()?.takeIf { it.branch == servedBranch && it.bundleId != served?.id }

    /** Whether a refresh of [branch] is one of the served bundle. */
    fun serves(branch: String): Boolean = branch == servedBranch

    /** The bundle a run was started with, served or not. It never comes from git. */
    fun bundle(id: String): Bundle? {
        served?.takeIf { it.id == id }?.let { return it }
        return synchronized(earlier) { earlier[id] ?: fromFiles(id)?.also { earlier[id] = it } }
    }

    /** As [bundle], for an answer: stored files that this version does not take are refused as by a refresh. */
    fun readable(id: String): Bundle? =
        try {
            bundle(id)
        } catch (e: BundleInvalidException) {
            throw e.refusal(book.stored(id)?.commit.orEmpty())
        }

    private fun fromFiles(id: String): Bundle? {
        val stored = book.stored(id) ?: return null
        val bundle =
            BundleFiles.unpacked(stored.files) { root ->
                loader.load(
                    Checkout(root, stored.branch, stored.commit, null, null, stored.author),
                    stored.kind,
                    stored = true,
                )
            }
        check(bundle.id == id) { "the stored files of $id load as ${bundle.id}" }
        return bundle
    }

    /** Brings this replica's previews to the shared ones, and loads those of [person]. */
    private fun followPreviews(person: PreviewPerson) {
        val before = book.previews()
        if (before.isEmpty() && previews.isEmpty()) return
        synchronized(following) {
            val slots = book.previews().associateBy { it.branch }
            previews.keys.retainAll(slots.keys)
            for ((branch, slot) in slots) {
                val shared = checkNotNull(slot.preview)
                val held = previews[branch]
                if (held?.bundle?.id == slot.bundleId && held.owner == shared.owner && held.proof == shared.proof) {
                    previews.computeIfPresent(branch) { _, current ->
                        if (current.lastUsedAt <
                            slot.lastUsedAt
                        ) {
                            current.copy(lastUsedAt = slot.lastUsedAt)
                        } else {
                            current
                        }
                    }
                    continue
                }
                previews.remove(branch)
                if (shared.owner != person) continue
                val bundle =
                    try {
                        held?.bundle?.takeIf { it.id == slot.bundleId } ?: fromFiles(slot.bundleId)
                    } catch (e: BundleInvalidException) {
                        log.warn("automation: the preview {} does not load here: {}", slot.bundleId, e.diagnostics)
                        null
                    }
                bundle?.let { previews[branch] = Preview(it, slot.lastUsedAt, shared.owner, shared.proof) }
            }
        }
    }

    fun previews(): List<Preview> = previews.values.sortedBy { it.bundle.branch }

    /**
     * The caller's own previews. The owner comes first: the lookup is asked for no other. Those of one list are asked
     * together under one bound; a preview whose lookup gave no answer is left out, and the list says that it lacks one.
     */
    suspend fun visiblePreviews(caller: Caller): VisiblePreviews {
        val person = caller.previewPerson() ?: return VisiblePreviews(emptyList(), incomplete = false)
        withContext(Dispatchers.IO) { followPreviews(person) }
        val now = clock.instant()
        val own = previews().filter { it.owner == person && !expired(it, now) && allowed(it.bundle.branch) }
        val answers = ConcurrentHashMap<String, Boolean>()
        withTimeoutOrNull(listBound.toMillis()) {
            for (entry in own) {
                launch(Dispatchers.IO) {
                    runInterruptible { sees(person, entry.proof) }?.let { answers[entry.bundle.branch] = it }
                }
            }
        }
        val silent = own.map { it.bundle.branch }.filterNot(answers::containsKey)
        if (silent.isNotEmpty()) {
            log.warn("automation: the lookup did not answer in time for {}; a list of previews is without them", silent)
        }
        val seen =
            own.filter { answers[it.bundle.branch] == true }.mapNotNull { entry ->
                previews[entry.bundle.branch]?.takeIf {
                    it.owner == person && it.proof == entry.proof && !expired(it, clock.instant())
                }
            }
        return VisiblePreviews(seen, incomplete = silent.isNotEmpty())
    }

    /** What the lookup says; null when it could not be asked. */
    private fun sees(
        person: PreviewPerson,
        proof: ChangePreviewProof,
    ): Boolean? =
        try {
            revalidate(person, proof)
            true
        } catch (e: AutomationException) {
            if (e.code == ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE) null else false
        }

    fun previewFor(
        id: String,
        caller: Caller,
    ): Bundle {
        val entry = candidate(id, caller)
        confirmAccess(id, entry)
        return entry.bundle
    }

    /** The preview of [branch] as it is now, for the person it is of; null for everybody else, and when there is none. */
    fun previewAt(
        branch: String,
        caller: Caller,
    ): PreviewAccess? {
        val entry = own(branch, caller) ?: return null
        val id = entry.bundle.id
        return try {
            authorizeAccess(id, entry)
            PreviewAccess(entry.bundle, entry.proof) { confirmAccess(id, entry) }
        } catch (e: AutomationException) {
            if (e.code != ErrorCode.BUNDLE_UNKNOWN) throw e
            null
        }
    }

    /** The bundle of a slot, and of a preview the person it is of. */
    class Slotted(
        val bundle: Bundle,
        val owner: PreviewPerson?,
    )

    /**
     * The preview of [branch] as it is now, whosever it is; null when there is none. It is for a caller whose role
     * allows every slot: nobody is looked up, and it is kept no longer for having been read.
     */
    fun previewOf(branch: String): Slotted? =
        book
            .previews()
            .firstOrNull { it.branch == branch && allowed(branch) && !expired(it.lastUsedAt, clock.instant()) }
            ?.let { slot -> readable(slot.bundleId)?.let { Slotted(it, slot.preview?.owner) } }

    private fun candidate(
        id: String,
        caller: Caller,
    ): Preview =
        own(id.substringBeforeLast('@', "").removePrefix("preview:"), caller)?.takeIf { it.bundle.id == id }
            ?: unknown(id)

    private fun own(
        branch: String,
        caller: Caller,
    ): Preview? {
        val person = caller.previewPerson() ?: return null
        followPreviews(person)
        return previews[branch]?.takeIf { it.owner == person && !expired(it, clock.instant()) && allowed(branch) }
    }

    private fun authorizeAccess(
        id: String,
        entry: Preview,
    ) {
        try {
            revalidate(entry.owner, entry.proof)
        } catch (error: AutomationException) {
            if (error.code == ErrorCode.REFRESH_FORBIDDEN) unknown(id)
            throw error
        }
    }

    private fun confirmAccess(
        id: String,
        entry: Preview,
    ) {
        authorizeAccess(id, entry)
        if (!touch(entry)) unknown(id)
    }

    private fun touch(entry: Preview): Boolean {
        var touched = false
        previews.computeIfPresent(entry.bundle.branch) { _, current ->
            val now = clock.instant()
            if (current.bundle !== entry.bundle ||
                current.proof != entry.proof ||
                expired(current, now)
            ) {
                current
            } else {
                book.touch(current.bundle.id, now)
                touched = true
                current.copy(lastUsedAt = now)
            }
        }
        return touched
    }

    private fun unknown(id: String): Nothing =
        throw AutomationException(ErrorCode.BUNDLE_UNKNOWN, "no bundle $id is available")

    private fun expired(
        preview: Preview,
        now: Instant,
    ): Boolean = expired(preview.lastUsedAt, now)

    private fun expired(
        lastUsedAt: Instant,
        now: Instant,
    ): Boolean = Duration.between(lastUsedAt, now).toHours() >= previewsConfig.idleEvictHours

    /** Release only registry references. Recheck under the same per-branch lock as authorized touches. */
    internal fun evictIdlePreviews() {
        val now = clock.instant()
        for (branch in previews.keys) {
            previews.computeIfPresent(branch) { _, current -> current.takeUnless { expired(it, now) } }
        }
        book.evictPreviews(now.minus(Duration.ofHours(previewsConfig.idleEvictHours)))
    }

    suspend fun refresh(
        branch: String? = null,
        caller: Caller? = null,
    ): RefreshOutcome {
        val target = branch ?: servedBranch
        val kind = if (serves(target)) BundleKind.SERVED else BundleKind.PREVIEW
        return try {
            refreshLocked(target, kind, caller).also { refreshed(if (it.changed) LOADED else UNCHANGED) }
        } catch (e: AutomationException) {
            refreshed(e.code.code)
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (kind == BundleKind.SERVED) refreshFailed = true
            log.error("automation: refresh of {} failed{}", target, e.databaseError(), e)
            refreshed(ErrorCode.INTERNAL.code)
            throw e
        }
    }

    private suspend fun refreshLocked(
        target: String,
        kind: BundleKind,
        caller: Caller?,
    ): RefreshOutcome {
        if (!lock.tryLock()) throw AutomationException(ErrorCode.REFRESH_IN_PROGRESS, "a refresh is in progress; retry")
        try {
            return withContext(Dispatchers.IO) {
                if (kind == BundleKind.SERVED) swapServed(target) else swapPreview(target, caller)
            }
        } finally {
            lock.unlock()
        }
    }

    private fun swapServed(branch: String): RefreshOutcome {
        follow()
        val current = served
        val expected = book.served()?.bundleId
        val checkout =
            try {
                source.checkout(branch)
            } catch (e: CheckoutFailedException) {
                EndOfMemory.tell(e)
                refreshFailed = true
                log.warn("automation: refresh of {} failed: {}", branch, e.message)
                throw AutomationException(ErrorCode.CHECKOUT_FAILED, e.message ?: "checkout failed")
            }
        latestCommit = checkout.commit
        if (current != null && current.commit == checkout.commit && current.id == expected) {
            refreshFailed = false
            return RefreshOutcome(current, changed = false)
        }
        val loaded = load(checkout, BundleKind.SERVED)
        val moved = current?.let { VerdictEntities.moved(it, loaded) }.orEmpty()
        val bundle = loaded.copy(warnings = loaded.warnings + moved)
        try {
            prepare(bundle)
            deploy(bundle)
        } catch (e: AutomationException) {
            refreshFailed = true
            throw e
        } catch (e: BundleInvalidException) {
            refuse(checkout, BundleKind.SERVED, e)
        }
        synchronized(following) {
            val published =
                try {
                    book.publish(bundle, BundleFiles.read(checkout.root, bundle.passedOver), expected)
                } catch (e: BundleInvalidException) {
                    refuse(checkout, BundleKind.SERVED, e)
                }
            if (!published) {
                throw AutomationException(
                    ErrorCode.REFRESH_IN_PROGRESS,
                    "another replica has refreshed in the meantime; retry",
                )
            }
            served = bundle
            refreshFailed = false
        }
        log.info("automation: served now serves {}", bundle.id)
        moved.forEach { log.warn("automation: {}", it) }
        return RefreshOutcome(bundle, changed = true)
    }

    /** The preview is the caller's own, or for a service's token that of the person who made the Change. */
    private fun swapPreview(
        branch: String,
        caller: Caller?,
    ): RefreshOutcome {
        if (caller == null || caller.roles.none { it in refreshRoles }) previewForbidden()
        val self = caller.previewPerson()
        if (self == null && caller.kind != TokenKind.SERVICE) previewForbidden()
        if (!changeBranch.matches(branch) || !allowed(branch)) {
            throw AutomationException(ErrorCode.BRANCH_NOT_ALLOWED, "not an allowed Change branch")
        }
        val verify = previewAuthority ?: previewUnavailable()
        val source = previewSource ?: previewUnavailable()
        val ref = "refs/heads/$branch"
        val (person, proof) =
            self?.let { SharedPreview(it, verify.authorize(it, ref, null)) } ?: verify.creatorOf(ref)
        if (proof.fullRef != ref || !fullCommit.matches(proof.head)) previewUnavailable()
        followPreviews(person)
        val prior =
            previews[branch]?.takeIf { it.proof == proof && it.owner == person && !expired(it, clock.instant()) }
        if (prior != null) {
            revalidate(person, proof)
            if (touch(prior)) return RefreshOutcome(prior.bundle, changed = false)
        }
        evictIdlePreviews()
        val taken = book.previews().map { it.branch }
        if (branch !in taken && taken.size >= previewsConfig.max) {
            throw AutomationException(ErrorCode.PREVIEWS_FULL, "preview capacity reached")
        }
        var files = emptyList<BundleFile>()
        val loaded =
            try {
                source.load(branch, proof.head) { checkout ->
                    if (checkout.branch != branch || checkout.commit != proof.head) previewChanged()
                    load(checkout, BundleKind.PREVIEW).also { files = BundleFiles.read(checkout.root, it.passedOver) }
                }
            } catch (e: CheckoutFailedException) {
                EndOfMemory.tell(e)
                throw AutomationException(ErrorCode.CHECKOUT_FAILED, "could not check out the authorized Change")
            }
        if (loaded.branch != branch || loaded.commit != proof.head) previewChanged()
        // Before the merge the name of a recipe can still be changed.
        val moved = served?.let { VerdictEntities.moved(it, loaded) }.orEmpty()
        val bundle = loaded.copy(warnings = loaded.warnings + moved)
        revalidate(person, proof)
        val now = clock.instant()
        synchronized(following) {
            try {
                book.publishPreview(bundle, files, SharedPreview(person, proof), now)
            } catch (e: BundleInvalidException) {
                refuse(branch, proof.head, BundleKind.PREVIEW, e)
            }
            previews[branch] = Preview(bundle, now, person, proof)
        }
        return RefreshOutcome(bundle, changed = true)
    }

    private fun revalidate(
        person: PreviewPerson,
        expected: ChangePreviewProof,
    ) {
        val verify = previewAuthority ?: previewUnavailable()
        if (verify.authorize(person, expected.fullRef, expected) != expected) previewChanged()
    }

    private fun load(
        checkout: Checkout,
        kind: BundleKind,
    ): Bundle =
        try {
            loader.load(checkout, kind)
        } catch (e: BundleInvalidException) {
            refuse(checkout, kind, e)
        }

    private fun refuse(
        checkout: Checkout,
        kind: BundleKind,
        e: BundleInvalidException,
    ): Nothing = refuse(checkout.branch, checkout.commit, kind, e)

    private fun refuse(
        branch: String,
        commit: String,
        kind: BundleKind,
        e: BundleInvalidException,
    ): Nothing {
        if (kind == BundleKind.SERVED) refreshFailed = true
        log.warn("automation: {} at {} refused: {}", branch, commit.take(12), e.diagnostics)
        throw e.refusal(commit)
    }

    private fun allowed(branch: String): Boolean =
        previewsConfig.allowedBranches.any { p ->
            if (p.endsWith("*")) branch.startsWith(p.dropLast(1)) else branch == p
        }

    companion object {
        /** The `outcome` of `automation_refresh_total` besides an error code. */
        const val LOADED = "loaded"
        const val UNCHANGED = "unchanged"

        /** Another replica's bundle that this one could not load, at every try. */
        const val NOT_FOLLOWED = "not-followed"

        /** A loaded bundle holds a whole model, so only a few are kept. */
        private const val EARLIER_BUNDLES = 4

        /** So that a bundle this replica cannot load does not slow every request down. */
        private val TRY_AGAIN = Duration.ofSeconds(10)

        private val log = LoggerFactory.getLogger(Bundles::class.java)
    }
}

private val evictionLog = LoggerFactory.getLogger(Bundles::class.java)

/** The application owns this job independently of served-bundle polling. */
internal fun CoroutineScope.launchPreviewEviction(
    bundles: Bundles,
    interval: kotlin.time.Duration = 1.minutes,
    wait: suspend (Long) -> Unit = ::rest,
) = launch(Dispatchers.IO) {
    while (isActive) {
        pause(interval.inWholeMilliseconds, wait)
        try {
            bundles.evictIdlePreviews()
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            // An Error too: it would end the evictions until the next start. There may be no memory to report it, and what
            // the report ends with, which can be this same error, is let go.
            try {
                evictionLog.warn(
                    "automation: idle previews could not be evicted; the next pass tries again{}",
                    e.databaseError(),
                    e,
                )
            } catch (_: Throwable) {
                // Not runCatching: it needs memory itself, for its result.
            }
        }
    }
}
