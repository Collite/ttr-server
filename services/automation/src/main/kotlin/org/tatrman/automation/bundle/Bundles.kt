// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.slf4j.LoggerFactory
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.config.PreviewsConfig
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** The `bundles` rows of the ledger (contracts §2): one per loaded bundle; a preview's `last_used_at` moves on use. */
interface BundleBook {
    fun record(bundle: Bundle)

    fun touch(
        id: String,
        at: Instant,
    )
}

/** A preview bundle (D-111) and when it was last used — eviction (P4) reads [lastUsedAt]. */
data class Preview(
    val bundle: Bundle,
    val lastUsedAt: Instant,
    val ownerSubject: String? = null,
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

    fun preview(branch: String): Preview? = previews[branch]

    fun visiblePreviews(subject: String): List<Preview> {
        val now = clock.instant()
        return previews().filter { it.ownerSubject == subject && !expired(it, now) }
    }

    /** Resolve and touch the exact caller-owned snapshot in one per-branch operation. */
    fun previewFor(
        id: String,
        subject: String,
    ): Bundle {
        fun unknown(): Nothing = throw AutomationException(ErrorCode.BUNDLE_UNKNOWN, "no bundle $id is available")

        val branch = id.substringBeforeLast('@', "").removePrefix("preview:")
        return previews
            .computeIfPresent(branch) { _, current ->
                val now = clock.instant()
                if (current.bundle.id != id || current.ownerSubject != subject || expired(current, now)) {
                    unknown()
                }
                book.touch(id, now)
                current.copy(lastUsedAt = now)
            }?.bundle ?: unknown()
    }

    private fun expired(
        preview: Preview,
        now: Instant,
    ): Boolean = Duration.between(preview.lastUsedAt, now).toHours() >= previewsConfig.idleEvictHours

    /**
     * Marks a preview used (a run on it — P4); the ledger row follows. Atomic per branch: a refresh swapping the
     * preview's bundle meanwhile is never undone by a stale copy.
     */
    fun touch(branch: String) {
        val now = clock.instant()
        val touched = previews.computeIfPresent(branch) { _, p -> p.copy(lastUsedAt = now) } ?: return
        book.touch(touched.bundle.id, now)
    }

    suspend fun refresh(
        branch: String? = null,
        ownerSubject: String? = null,
    ): RefreshOutcome {
        val target = branch?.takeIf { it.isNotBlank() } ?: servedBranch
        val kind = if (target == servedBranch) BundleKind.SERVED else BundleKind.PREVIEW
        return try {
            refreshLocked(target, kind, ownerSubject).also { refreshed(if (it.changed) LOADED else UNCHANGED) }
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
        ownerSubject: String?,
    ): RefreshOutcome {
        if (kind == BundleKind.PREVIEW && !allowed(target)) {
            throw AutomationException(ErrorCode.BRANCH_NOT_ALLOWED, "branch $target is not an allowed preview branch")
        }
        if (!lock.tryLock()) throw AutomationException(ErrorCode.REFRESH_IN_PROGRESS, "a refresh is in progress; retry")
        try {
            return withContext(Dispatchers.IO) { swap(target, kind, ownerSubject) }
        } finally {
            lock.unlock()
        }
    }

    private fun swap(
        branch: String,
        kind: BundleKind,
        ownerSubject: String?,
    ): RefreshOutcome {
        val prior = if (kind == BundleKind.PREVIEW) previews[branch] else null
        if (prior?.ownerSubject != null && prior.ownerSubject != ownerSubject) {
            throw AutomationException(ErrorCode.REFRESH_FORBIDDEN, "the preview branch belongs to another caller")
        }
        val current = if (kind == BundleKind.SERVED) served else prior?.bundle
        val checkout =
            try {
                source.checkout(branch)
            } catch (e: CheckoutFailedException) {
                if (kind == BundleKind.SERVED) refreshFailed = true
                log.warn("automation: refresh of {} failed: {}", branch, e.message)
                throw AutomationException(ErrorCode.CHECKOUT_FAILED, e.message ?: "checkout failed")
            }
        if (kind == BundleKind.SERVED) latestCommit = checkout.commit
        if (current != null && current.commit == checkout.commit) {
            if (kind == BundleKind.SERVED) refreshFailed = false
            if (prior != null) {
                val now = clock.instant()
                book.touch(current.id, now)
                previews[branch] = Preview(current, now, ownerSubject)
            }
            return RefreshOutcome(current, changed = false)
        }
        val bundle =
            try {
                loader.load(checkout, kind)
            } catch (e: BundleInvalidException) {
                if (kind == BundleKind.SERVED) refreshFailed = true
                log.warn("automation: {} at {} refused: {}", branch, checkout.commit.take(12), e.diagnostics)
                throw AutomationException(
                    ErrorCode.BUNDLE_INVALID,
                    "the bundle at ${checkout.commit.take(12)} is invalid (${e.diagnostics.size} finding(s))",
                    buildJsonObject { put("diagnostics", JsonArray(e.diagnostics.map { JsonPrimitive(it) })) },
                )
            }
        try {
            if (kind == BundleKind.SERVED) prepare(bundle)
        } catch (e: AutomationException) {
            if (kind == BundleKind.SERVED) refreshFailed = true
            throw e
        }
        book.record(bundle)
        when (kind) {
            BundleKind.SERVED -> {
                served = bundle
                refreshFailed = false
            }
            BundleKind.PREVIEW -> previews[branch] = Preview(bundle, bundle.loadedAt, ownerSubject)
        }
        log.info("automation: {} now serves {}", kind.wire, bundle.id)
        return RefreshOutcome(bundle, changed = true)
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
