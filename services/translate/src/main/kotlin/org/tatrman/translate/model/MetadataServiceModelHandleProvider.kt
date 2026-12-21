// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.model

import org.tatrman.meta.v1.GetSnapshotRequest
import org.tatrman.meta.v1.GetSnapshotResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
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
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translator.framework.ModelHandle
import java.util.concurrent.atomic.AtomicReference

/**
 * [ModelHandleProvider] backed by the metadata service's `GetSnapshot`, with ETag-based
 * skipping and periodic refresh.
 *
 * Until the first successful fetch, [current] returns [fallback] (the boot fixture) so the
 * translator can start before the metadata service is reachable; the background refresh loop
 * swaps in the real model as soon as a snapshot is available. Each gRPC RPC of the translator
 * captures `current()` once at entry, satisfying the per-request snapshot-capture rule.
 *
 * **An unfinished model is not taken.** Metadata serves a model as soon as it is loaded and parses its stored queries
 * after that. Until a query is parsed its body is missing from the snapshot, and every question about an entity over
 * it would be refused. So a snapshot with a PENDING query is left where it is: the model held so far stays, and the
 * next try comes after [initialRetryIntervalMs]. A FAILED query does not hold a model back. After [unparsedLimitMs]
 * the model is taken as it is ([unparsedQueries] names what is missing) and the short interval stays until Metadata
 * has finished: a parse that never ends must not leave Translate without a model.
 *
 * [getSnapshot] is injected so tests can supply a canned response without a real channel; in
 * production it's a thin wrapper over `MetadataServiceCoroutineStub.getSnapshot(...)`.
 */
class MetadataServiceModelHandleProvider(
    private val getSnapshot: suspend (GetSnapshotRequest) -> GetSnapshotResponse,
    private val refreshIntervalMs: Long = 60_000,
    // Retry cadence while the FIRST load is still pending. Until a snapshot has
    // ever loaded the translator serves the boot fixture (real objects fail to
    // resolve), so we retry far more often than the steady-state poll to recover
    // from a cold-start blip (slow channel / deadline) within seconds, not one
    // full poll interval.
    private val initialRetryIntervalMs: Long = 5_000,
    private val unparsedLimitMs: Long = 120_000,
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
    )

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

    /** One fetch at a time: the loop and `POST /refresh` both decide on what is held. */
    private val fetching = Mutex()

    /** Ends the loop's pause early, when a fetch from outside found an unfinished model. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var refreshJob: Job? = null

    override fun current(): ModelHandle = held.get().handle

    /** The name is the mark of Metadata's snapshot; it also moves when a stored query's parse ends. */
    override fun served(): ServedModel =
        held.get().let { ServedModel(it.handle, if (it.refreshedAt == null) FIXTURE_IDENTITY else it.etag) }

    /** Unix timestamp millis of the last successful metadata refresh, or null if never refreshed. */
    fun lastSuccessfulRefreshTimestamp(): Long? = held.get().refreshedAt

    /** The stored queries that were not parsed when the served model was taken; empty for a finished model. */
    fun unparsedQueries(): List<String> = held.get().unparsed

    /** True while Metadata offers a model whose stored queries are not all parsed, and it has not been taken. */
    fun waitingForParse(): Boolean = waitingSince != null

    /** Fetch once; swap in a fresh handle if the model changed since the last ETag and is finished. */
    suspend fun refreshOnce(): Outcome =
        fetch().also { if (it == Outcome.WAITING || unparsedQueries().isNotEmpty()) wake.trySend(Unit) }

    private suspend fun fetch(): Outcome =
        fetching.withLock {
            val before = held.get()
            val resp =
                try {
                    getSnapshot(GetSnapshotRequest.newBuilder().setIfNoneMatch(before.etag).build())
                } catch (e: Exception) {
                    // Metadata was away: it may have started again, so its next model gets the whole wait.
                    waitingSince = null
                    throw e
                }
            when {
                resp.notModified -> {
                    waitingSince = null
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
        val unparsed = unparsedIn(resp.snapshot)
        if (unparsed.isNotEmpty() && mustWait(before, version, unparsed)) {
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
        // LQ (L-28): serve every parsed saved query under its obj name, so a query that reads another one —
        // sent as text by a pattern, the lattice or free SQL — parses with the body inlined from its stored plan.
        val handle =
            SnapshotModelHandle.from(
                resp.snapshot,
                savedQueriesAsObj = true,
                placedPackages = placedPackages,
                placedEntities = placedEntities,
            )
        held.set(Held(handle, resp.etag, System.currentTimeMillis(), unparsed))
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
                    val outcome = runCatching { fetch() }
                    // Recompute AFTER the attempt: a successful first load flips this to
                    // the steady-state poll; a still-pending first load, and a model Metadata has not
                    // finished parsing, keep the fast retry.
                    val firstLoadPending = held.get().refreshedAt == null
                    val unfinished = waitingForParse() || unparsedQueries().isNotEmpty()
                    val nextDelayMs = if (firstLoadPending || unfinished) initialRetryIntervalMs else refreshIntervalMs
                    outcome.onFailure { ex ->
                        if (firstLoadPending) {
                            logger.error(
                                "Initial metadata load from {} failed; translator is serving the BOOT FIXTURE model, " +
                                    "so real schema objects will NOT resolve (expect schema_object_unknown). " +
                                    "Retrying in {} ms.",
                                endpoint,
                                nextDelayMs,
                                ex,
                            )
                        } else {
                            logger.warn(
                                "Metadata refresh from {} failed; keeping last successfully loaded model. " +
                                    "Retrying in {} ms.",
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
    }
}

/** `er.query.shopper_revenue` — how a stored query is named to a person. */
internal fun QualifiedName.dotted(): String =
    listOf(schemaCodeToToken(schemaCode), namespace, name).filter { it.isNotEmpty() }.joinToString(".")
