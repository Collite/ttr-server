// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.slf4j.LoggerFactory
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.Caller
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes

/** The `bundles` rows of the ledger (contracts §2): one per loaded bundle; a preview's `last_used_at` moves on use. */
interface BundleBook {
    fun record(bundle: Bundle)

    fun touch(
        id: String,
        at: Instant,
    )
}

/** A preview bundle (D-111) and when it was last used. */
data class Preview(
    val bundle: Bundle,
    val lastUsedAt: Instant,
    val owner: PreviewPerson,
    val proof: ChangePreviewProof,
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
 * [refreshed] counts every outcome (`automation_refresh_total`, §10): `loaded`, `unchanged`, or the error code.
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
    private val previewAuthority: ChangePreviewAuthority? = null,
    private val previewSource: PreviewBundleSource? = source as? PreviewBundleSource,
    private val refreshRoles: Set<String> = emptySet(),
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

    fun previews(): List<Preview> = previews.values.sortedBy { it.bundle.branch }

    fun visiblePreviews(caller: Caller): List<Preview> {
        val person = caller.previewPerson() ?: return emptyList()
        if (caller.roles.none { it in refreshRoles }) return emptyList()
        val now = clock.instant()
        return previews().mapNotNull { entry ->
            val branch = entry.bundle.branch
            if (entry.owner != person || expired(entry, now) || !allowed(branch)) return@mapNotNull null

            try {
                revalidate(person, entry.proof)
                previews[branch]?.takeIf { current ->
                    current.owner == person && current.proof == entry.proof && !expired(current, clock.instant())
                }
            } catch (_: AutomationException) {
                null
            }
        }
    }

    fun previewFor(
        id: String,
        caller: Caller,
    ): Bundle {
        val entry = candidate(id, caller)
        confirmAccess(id, entry)
        return entry.bundle
    }

    fun previewAccess(
        id: String,
        caller: Caller,
    ): PreviewAccess {
        val entry = candidate(id, caller)
        authorizeAccess(id, entry)
        return PreviewAccess(entry.bundle, entry.proof) { confirmAccess(id, entry) }
    }

    private fun candidate(
        id: String,
        caller: Caller,
    ): Preview {
        val person = caller.previewPerson() ?: unknown(id)
        val branch = id.substringBeforeLast('@', "").removePrefix("preview:")
        return previews[branch]
            ?.takeIf {
                it.bundle.id == id &&
                    it.owner == person &&
                    !expired(it, clock.instant()) &&
                    allowed(branch) &&
                    caller.roles.any { role -> role in refreshRoles }
            } ?: unknown(id)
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
    ): Boolean = Duration.between(preview.lastUsedAt, now).toHours() >= previewsConfig.idleEvictHours

    /** Release only registry references. Recheck under the same per-branch lock as authorized touches. */
    internal fun evictIdlePreviews() {
        val now = clock.instant()
        for (branch in previews.keys) {
            previews.computeIfPresent(branch) { _, current -> current.takeUnless { expired(it, now) } }
        }
    }

    suspend fun refresh(
        branch: String? = null,
        caller: Caller? = null,
    ): RefreshOutcome {
        val target = branch ?: servedBranch
        val kind = if (target == servedBranch) BundleKind.SERVED else BundleKind.PREVIEW
        return try {
            refreshLocked(target, kind, caller).also { refreshed(if (it.changed) LOADED else UNCHANGED) }
        } catch (e: AutomationException) {
            refreshed(e.code.code)
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (kind == BundleKind.SERVED) refreshFailed = true
            log.error("automation: refresh of {} failed", target, e)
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
        val current = served
        val checkout =
            try {
                source.checkout(branch)
            } catch (e: CheckoutFailedException) {
                refreshFailed = true
                log.warn("automation: refresh of {} failed: {}", branch, e.message)
                throw AutomationException(ErrorCode.CHECKOUT_FAILED, e.message ?: "checkout failed")
            }
        latestCommit = checkout.commit
        if (current != null && current.commit == checkout.commit) {
            refreshFailed = false
            return RefreshOutcome(current, changed = false)
        }
        val bundle = load(checkout, BundleKind.SERVED)
        try {
            prepare(bundle)
        } catch (e: AutomationException) {
            refreshFailed = true
            throw e
        }
        book.record(bundle)
        served = bundle
        refreshFailed = false
        log.info("automation: served now serves {}", bundle.id)
        return RefreshOutcome(bundle, changed = true)
    }

    private fun swapPreview(
        branch: String,
        caller: Caller?,
    ): RefreshOutcome {
        val person = caller?.previewPerson() ?: previewForbidden()
        if (caller.roles.none { it in refreshRoles }) previewForbidden()
        if (!changeBranch.matches(branch) || !allowed(branch)) {
            throw AutomationException(ErrorCode.BRANCH_NOT_ALLOWED, "not an allowed Change branch")
        }
        val verify = previewAuthority ?: previewUnavailable()
        val source = previewSource ?: previewUnavailable()
        val ref = "refs/heads/$branch"
        val proof = verify.authorize(person, ref, null)
        if (proof.fullRef != ref || !fullCommit.matches(proof.head)) previewUnavailable()
        val prior =
            previews[branch]?.takeIf { it.proof == proof && it.owner == person && !expired(it, clock.instant()) }
        if (prior != null) {
            revalidate(person, proof)
            if (touch(prior)) return RefreshOutcome(prior.bundle, changed = false)
        }
        evictIdlePreviews()
        if (branch !in previews.keys && previews.size >= previewsConfig.max) {
            throw AutomationException(ErrorCode.PREVIEWS_FULL, "preview capacity reached")
        }
        val bundle =
            try {
                source.load(branch, proof.head) { checkout ->
                    if (checkout.branch != branch || checkout.commit != proof.head) previewChanged()
                    load(checkout, BundleKind.PREVIEW)
                }
            } catch (_: CheckoutFailedException) {
                throw AutomationException(ErrorCode.CHECKOUT_FAILED, "could not check out the authorized Change")
            }
        if (bundle.branch != branch || bundle.commit != proof.head) previewChanged()
        revalidate(person, proof)
        val now = clock.instant()
        book.record(bundle)
        previews[branch] = Preview(bundle, now, person, proof)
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
            if (kind == BundleKind.SERVED) refreshFailed = true
            log.warn("automation: {} at {} refused: {}", checkout.branch, checkout.commit.take(12), e.diagnostics)
            throw AutomationException(
                ErrorCode.BUNDLE_INVALID,
                "the bundle at ${checkout.commit.take(12)} is invalid (${e.diagnostics.size} finding(s))",
                buildJsonObject { put("diagnostics", JsonArray(e.diagnostics.map { JsonPrimitive(it) })) },
            )
        }

    private fun allowed(branch: String): Boolean =
        previewsConfig.allowedBranches.any { p ->
            if (p.endsWith("*")) branch.startsWith(p.dropLast(1)) else branch == p
        }

    companion object {
        /** The `outcome` of `automation_refresh_total` besides an error code. */
        const val LOADED = "loaded"
        const val UNCHANGED = "unchanged"

        private val log = LoggerFactory.getLogger(Bundles::class.java)
    }
}

/** The application owns this job independently of served-bundle polling. */
internal fun CoroutineScope.launchPreviewEviction(
    bundles: Bundles,
    interval: kotlin.time.Duration = 1.minutes,
) = launch {
    while (isActive) {
        delay(interval)
        bundles.evictIdlePreviews()
    }
}
