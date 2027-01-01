// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.model

import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.tatrman.meta.v1.GetSnapshotRequest
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.GetStatusResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.ParseStatus
import org.slf4j.LoggerFactory
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.schemaCodeToToken
import org.tatrman.translate.snapshot.ModelName
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translator.framework.ModelHandle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * [ModelHandleProvider] backed by the metadata service's `GetSnapshot`, with ETag-based
 * skipping and periodic refresh.
 *
 * **Every call asks** ([forCall]), but for one that names the model held here: that is a further part of something
 * whose first part has asked. An unchanged model costs one small request, a new one is fetched once for all calls that
 * wait for it, and each call works with one model from its beginning to its end. When Metadata does not answer, the
 * call fails: the model held may no longer be the current one.
 *
 * Until the first successful fetch, [current] returns [fallback] (the boot fixture), and no call is answered from it.
 * The background refresh loop loads the first model, and follows one that is unfinished.
 *
 * **An unfinished model is not taken.** Metadata serves a model as soon as it is loaded and parses its stored queries
 * after that. Until a query is parsed its body is missing from the snapshot, and every question about an entity over
 * it would be refused. So a snapshot with a PENDING query is left where it is: the model held so far stays, and the
 * next try comes after [initialRetryIntervalMs]. A FAILED query does not hold a model back. After [unparsedLimitMs]
 * the model is taken as it is ([unparsedQueries] names what is missing) and the short interval stays until Metadata
 * has finished: a parse that never ends must not leave Translate without a model.
 * While such a model is left aside, a call goes on with the one held, unless the two send a table of its plan to
 * different places ([ServedModel.requireSettled]).
 *
 * **While queries are being parsed** the ETag moves with each of them, though the model is the same. A call asks
 * `GetStatus` then, and fetches only what is not the model known here already, left aside or taken unfinished. The
 * progress comes with the loop, so the identity of the served model moves with the loop and not with each call.
 *
 * [getSnapshot] and [getStatus] are injected so tests can supply a canned response without a real channel; in
 * production they are thin wrappers over `MetadataServiceCoroutineStub`. A status that says nothing makes each call
 * fetch the model.
 */
class MetadataServiceModelHandleProvider(
    private val getSnapshot: suspend (GetSnapshotRequest) -> GetSnapshotResponse,
    private val getStatus: suspend () -> GetStatusResponse = { GetStatusResponse.getDefaultInstance() },
    private val refreshIntervalMs: Long = 60_000,
    // Retry cadence while the FIRST load is still pending. Until a snapshot has
    // ever loaded every call is refused, so we retry far more often than the
    // steady-state poll to recover from a cold-start blip (slow channel /
    // deadline) within seconds, not one full poll interval.
    private val initialRetryIntervalMs: Long = 5_000,
    private val unparsedLimitMs: Long = 120_000,
    /** How long a call waits for Metadata: less than its own caller waits for it, so that the refusal arrives. */
    private val callLimitMs: Long = 5_000,
    private val endpoint: String = "metadata service",
    fallback: ModelHandle = BootFixtureModel.handle(),
    private val placedPackages: Set<String> = emptySet(),
    private val placedEntities: Set<String> = emptySet(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : ModelHandleProvider {
    private val logger = LoggerFactory.getLogger(MetadataServiceModelHandleProvider::class.java)

    /** The model served now, with everything known about it: replaced whole, never in parts. */
    private data class Held(
        val handle: ModelHandle,
        val etag: String = "",
        val refreshedAt: Long? = null,
        val unparsed: List<String> = emptyList(),
        val name: String = "",
        val checked: String = "",
        /** When Metadata loaded it. The same version loaded again can be another model: see [ModelName]. */
        val loadedAt: String = "",
        /** The newer model that is left aside until its stored queries are parsed. */
        val offered: Offered? = null,
    )

    /** What is known of a model that is not served yet. */
    private class Offered(
        val handle: SnapshotModelHandle,
        val name: String,
        val checked: String,
        val loadedAt: String,
    ) {
        val version: String get() = handle.currentVersion()
    }

    /** What one fetch came to. */
    enum class Outcome {
        /** The snapshot is served now. */
        TAKEN,

        /** Metadata has nothing newer. */
        UNCHANGED,

        /** Metadata is still parsing stored queries; the model held so far stays. */
        WAITING,

        /** Metadata answered without a snapshot. */
        NO_SNAPSHOT,
    }

    private val held = AtomicReference(Held(fallback))

    /**
     * When the snapshots Metadata offers were first found unfinished, on [nowMs]' clock; null = not waiting. It counts
     * across model versions, so that a source that changes all the time cannot keep Translate waiting for ever, and
     * starts anew after a failed fetch.
     */
    @Volatile
    private var waitingSince: Long? = null

    /** One look at Metadata at a time: each decides on what is held. */
    private val looking = Mutex()

    /** A look at Metadata, and whether it has to fetch the model also where a call could do with less. */
    private class Look(
        var whole: Boolean,
    ) {
        lateinit var outcome: Deferred<Outcome>
    }

    /** The look that has not begun yet: whoever comes until it does takes its answer. Read and set under [lock]. */
    private var next: Look? = null
    private val lock = Any()

    /** A look is nobody's own: a caller who runs out of time does not end it for the others. */
    private val looks = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Ends the loop's pause early, when a fetch from outside found an unfinished model. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** The forms of a checked model's name that are not the one here, each of which has been logged. */
    private val otherForms = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var refreshJob: Job? = null

    override fun current(): ModelHandle = held.get().handle

    /** The name is the mark of Metadata's snapshot; it also moves when a stored query's parse ends. */
    override fun served(): ServedModel = held.get().served()

    private fun Held.served() =
        ServedModel(handle, if (refreshedAt == null) FIXTURE_IDENTITY else etag, name, checked, offered?.handle)

    override suspend fun forCall(
        wished: String,
        checked: String,
        identity: String,
    ): ServedModel {
        val before = held.get()
        // What another release calls its models says nothing here: the call goes as one that names none.
        val sameForm = checked.takeUnless { it.isNotEmpty() && inOtherForm(it) }.orEmpty()
        if (before.isNamedBy(wished, sameForm, identity)) return before.served()
        val outcome =
            try {
                withTimeoutOrNull(callLimitMs) { look(whole = false).await() }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw unknown(e.message.orEmpty(), e)
            }
        when (outcome) {
            null -> throw unknown("no answer within $callLimitMs ms")
            Outcome.NO_SNAPSHOT -> throw unknown("its answer holds no model")
            else -> Unit
        }
        val now = held.get()
        if (now.unfinished() && !before.unfinished()) wake.trySend(Unit)
        if (now.refreshedAt == null) throw newModelComing("it is the first one")
        if (wished.isNotEmpty() && wished != now.name && wished != now.offered?.name) {
            throw newModelComing("it is not the one that the call names")
        }
        if (sameForm.isNotEmpty() && sameForm != now.checked && sameForm != now.offered?.checked) {
            throw newModelComing("it is not the one that the plan was checked with")
        }
        return now.served()
    }

    /** Whether a call names this model, and with nothing that it names another one. No call names the boot fixture. */
    private fun Held.isNamedBy(
        wished: String,
        checked: String,
        identity: String,
    ): Boolean {
        val named = listOf(wished to name, checked to this.checked, identity to etag).filter { it.first.isNotEmpty() }
        return named.isNotEmpty() && named.all { (given, own) -> given == own }
    }

    private fun inOtherForm(checked: String): Boolean {
        val form = ModelName.otherForm(checked) ?: return false
        val shown = form.take(SHOWN_FORM).filterNot { it.isISOControl() }
        if (otherForms.size < MAX_OTHER_FORMS && otherForms.add(shown)) {
            logger.warn(
                "A plan comes with the name of its checked model in the form '{}', and this service knows the form " +
                    "'{}': validate and translate are of different releases. Until they are of one, the SQL of such " +
                    "a plan is written from the current model",
                shown,
                ModelName.CHECKED_FORM,
            )
        }
        return true
    }

    private fun Held.unfinished() = offered != null || unparsed.isNotEmpty()

    private fun unknown(
        why: String,
        cause: Throwable? = null,
    ): StatusRuntimeException {
        logger.warn("Metadata at {} did not say which model is the current one; a call is refused: {}", endpoint, why)
        return Status.UNAVAILABLE
            .withDescription(
                "metadata service unavailable: it did not say which model is the current one ($why), so nothing is " +
                    "translated; the call may come again",
            ).withCause(cause)
            .asRuntimeException()
    }

    /** Unix timestamp millis of the last successful metadata refresh, or null if never refreshed. */
    fun lastSuccessfulRefreshTimestamp(): Long? = held.get().refreshedAt

    /** The stored queries that were not parsed when the served model was taken; empty for a finished model. */
    fun unparsedQueries(): List<String> = held.get().unparsed

    /** True while Metadata offers a model whose stored queries are not all parsed, and it has not been taken. */
    fun waitingForParse(): Boolean = waitingSince != null

    /** Fetch once; swap in a fresh handle if the model changed since the last ETag and is finished. */
    suspend fun refreshOnce(): Outcome =
        look(whole = true).await().also {
            if (it == Outcome.WAITING || unparsedQueries().isNotEmpty()) wake.trySend(Unit)
        }

    /**
     * A look at Metadata that begins after this call. One runs at a time, and all who come while it does share the one
     * after it: so a new model is fetched once, and nobody gets an answer older than the question.
     */
    private fun look(whole: Boolean): Deferred<Outcome> =
        synchronized(lock) {
            next?.let {
                it.whole = it.whole || whole
                return it.outcome
            }
            val mine = Look(whole).also { next = it }
            mine.outcome =
                looks.async {
                    looking.withLock {
                        val all =
                            synchronized(lock) {
                                next = null
                                mine.whole
                            }
                        (if (all) null else sameUnfinished()) ?: fetch()
                    }
                }
            mine.outcome
        }

    /**
     * What a look comes to when Metadata still has the unfinished model that is known here, with queries to parse;
     * null when it may have another one, or has finished.
     */
    private suspend fun sameUnfinished(): Outcome? {
        val now = held.get()
        val offered = now.offered
        if (!now.unfinished()) return null
        val version = offered?.version ?: now.handle.currentVersion()
        val loadedAt = offered?.loadedAt ?: now.loadedAt
        val status = answered { getStatus() }
        val same =
            status.queriesPending > 0 &&
                status.modelVersion == version &&
                status.modelLoadedAt == loadedAt &&
                loadedAt.isNotEmpty()
        return when {
            !same -> null
            offered != null -> Outcome.WAITING
            else -> Outcome.UNCHANGED
        }
    }

    private suspend fun <T> answered(ask: suspend () -> T): T =
        try {
            ask()
        } catch (e: Exception) {
            // Metadata was away: it may have started again, so its next model gets the whole wait.
            waitingSince = null
            throw e
        }

    private suspend fun fetch(): Outcome {
        val before = held.get()
        val resp = answered { getSnapshot(GetSnapshotRequest.newBuilder().setIfNoneMatch(before.etag).build()) }
        return when {
            resp.notModified -> {
                waitingSince = null
                held.set(before.copy(offered = null))
                Outcome.UNCHANGED
            }
            resp.hasSnapshot() -> takeIfFinished(before, resp)
            else -> {
                logger.warn(
                    "Metadata GetSnapshot from {} returned no snapshot (messages={}); keeping current model",
                    endpoint,
                    resp.messagesList.map { it.code },
                )
                Outcome.NO_SNAPSHOT
            }
        }
    }

    private fun takeIfFinished(
        before: Held,
        resp: GetSnapshotResponse,
    ): Outcome {
        val version = resp.snapshot.model.version
        val loadedAt = resp.snapshot.model.versionSwappedAt
        val unparsed = unparsedIn(resp.snapshot)
        // LQ (L-28): serve every parsed saved query under its obj name, so a query that reads another one —
        // sent as text by a pattern, the lattice or free SQL — parses with the body inlined from its stored plan.
        val handle =
            SnapshotModelHandle.from(
                resp.snapshot,
                savedQueriesAsObj = true,
                placedPackages = placedPackages,
                placedEntities = placedEntities,
            )
        val name =
            ModelName(
                version,
                ModelName.tablesOf(resp.snapshot),
                ModelName.settingsOf(placedPackages, placedEntities, handle.placedNames),
            )
        if (unparsed.isNotEmpty() && mustWait(before, version, unparsed)) {
            held.set(before.copy(offered = Offered(handle, "$name", name.checked, loadedAt)))
            logger.info(
                "Metadata model (version={}) from {} has {} stored queries still to parse; keeping the current " +
                    "model, next try in {} ms",
                version,
                endpoint,
                unparsed.size,
                initialRetryIntervalMs,
            )
            return Outcome.WAITING
        }
        held.set(Held(handle, resp.etag, System.currentTimeMillis(), unparsed, "$name", name.checked, loadedAt))
        waitingSince = null
        logger.info(
            "Metadata model {} from {} (version={})",
            if (before.refreshedAt == null) "loaded" else "refreshed",
            endpoint,
            version,
        )
        if (unparsed.isNotEmpty() && unparsed != before.unparsed) {
            logger.warn(
                "Metadata model (version={}) was taken with {} stored queries unparsed after {} ms; questions about " +
                    "entities over them are refused (saved_query_not_parsed). Asking again every {} ms. Unparsed: {}",
                version,
                unparsed.size,
                unparsedLimitMs,
                initialRetryIntervalMs,
                unparsed.joinToString(),
            )
        }
        return Outcome.TAKEN
    }

    /**
     * Whether an unfinished snapshot is left for later. Not when the model held is the same one, taken unfinished, and
     * this snapshot misses no more than it does: that is progress on a model already served.
     */
    private fun mustWait(
        before: Held,
        version: String,
        unparsed: List<String>,
    ): Boolean {
        if (before.unparsed.isNotEmpty() &&
            before.handle.currentVersion() == version &&
            unparsed.size <= before.unparsed.size
        ) {
            return false
        }
        val now = nowMs()
        val since = waitingSince ?: now.also { waitingSince = it }
        return now - since < unparsedLimitMs
    }

    private fun unparsedIn(snapshot: ModelSnapshot): List<String> =
        snapshot.objectsList
            .filter {
                it.contentCase == ObjectEntry.ContentCase.QUERY &&
                    it.query.parseStatus == ParseStatus.PARSE_STATUS_PENDING
            }.map { it.objectDescriptor.qualifiedName.dotted() }
            .sorted()

    /** Start the background refresh loop on [scope]. Idempotent; the first iteration runs immediately. */
    fun start(scope: CoroutineScope) {
        if (refreshJob != null) return
        logger.info(
            "Starting metadata refresh loop against {} (initial load now, then every {} ms)",
            endpoint,
            refreshIntervalMs,
        )
        refreshJob =
            scope.launch {
                while (isActive) {
                    val outcome = runCatching { look(whole = true).await() }
                    // Recompute AFTER the attempt: a successful first load flips this to
                    // the steady-state poll; a still-pending first load, and a model Metadata has not
                    // finished parsing, keep the fast retry.
                    val firstLoadPending = held.get().refreshedAt == null
                    val unfinished = waitingForParse() || held.get().unfinished()
                    val nextDelayMs = if (firstLoadPending || unfinished) initialRetryIntervalMs else refreshIntervalMs
                    outcome.onFailure { ex ->
                        if (firstLoadPending) {
                            logger.error(
                                "Initial metadata load from {} failed; every call is refused until a model is " +
                                    "loaded. Retrying in {} ms.",
                                endpoint,
                                nextDelayMs,
                                ex,
                            )
                        } else {
                            logger.warn(
                                "Metadata refresh from {} failed; each call asks by itself, and is refused until " +
                                    "Metadata answers. Retrying in {} ms.",
                                endpoint,
                                nextDelayMs,
                                ex,
                            )
                        }
                    }
                    withTimeoutOrNull(nextDelayMs) { wake.receive() }
                }
            }
    }

    fun stop() {
        refreshJob?.cancel()
        refreshJob = null
        looks.cancel()
    }

    private companion object {
        /** How many forms are logged, and how much of each: a caller writes them. */
        const val MAX_OTHER_FORMS = 8
        const val SHOWN_FORM = 40
    }
}

/** `er.query.shopper_revenue` — how a stored query is named to a person. */
internal fun QualifiedName.dotted(): String =
    listOf(schemaCodeToToken(schemaCode), namespace, name).filter { it.isNotEmpty() }.joinToString(".")
