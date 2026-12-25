// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** A run's status (AU contracts §1.2 `GET /runs/{id}`); the vocabulary of `runs.status`. */
enum class RunStatus(
    val wire: String,
) {
    OPEN("open"),
    RUNNING("running"),
    EVALUATED("evaluated"),
    WAITING("waiting"),
    CLOSED("closed"),
    FAILED("failed"),
    ABANDONED("abandoned"),
    ;

    /** A key held by a run in this status is free for a new claim (D-46: failed ⇒ free · abandoned ⇒ free). */
    val freesKey: Boolean get() = this == FAILED || this == ABANDONED

    val terminal: Boolean get() = this == CLOSED || this == FAILED || this == ABANDONED

    /** The statuses this one may move to. `waiting` is left by its last decision, or fails when nothing can decide it. */
    val next: Set<RunStatus>
        get() =
            when (this) {
                OPEN, RUNNING, EVALUATED -> setOf(RUNNING, EVALUATED, WAITING, CLOSED, FAILED, ABANDONED) - this
                WAITING -> setOf(CLOSED, FAILED)
                CLOSED, FAILED, ABANDONED -> emptySet()
            }

    companion object {
        fun of(wire: String): RunStatus = entries.firstOrNull { it.wire == wire } ?: error("unknown run status `$wire`")
    }
}

/** What [Ledger.claimRun] answers for an idempotency key (D-46). */
sealed interface Claim {
    val runId: UUID

    /** A new run was opened under the key. [abandoned] is the stale run the claim freed first, if any. */
    data class Claimed(
        override val runId: UUID,
        val abandoned: UUID? = null,
        /** The same instant written to runs.started_at, including transaction retry time. */
        val startedAt: Instant,
    ) : Claim

    /** The key's run is done: answer it again rather than run twice. [dryRun] is the run row's (D-195 (D)). */
    data class Replay(
        override val runId: UUID,
        val dryRun: Boolean,
    ) : Claim

    /** The key's run is still live: hand the caller its handle to wait on. [dryRun] is the run row's (D-195 (D)). */
    data class Running(
        override val runId: UUID,
        val status: RunStatus,
        val dryRun: Boolean,
    ) : Claim
}

/** The key's current holder, as the claim reads it: the one run per key that has not freed it. */
data class KeyHolder(
    val runId: UUID,
    val status: RunStatus,
    val startedAt: Instant,
    val budget: Duration,
    /** The holder row's stored `dry_run`, answered on a replay or a live handle (D-195 (D)). */
    val dryRun: Boolean,
)

/** The decision the claim acts on; [Claim] is what the caller then sees. */
sealed interface ClaimDecision {
    data object Open : ClaimDecision

    /** [dryRun]: the holder row's stored `dry_run`, answered on the `200` (D-195 (D)). */
    data class Replay(
        val runId: UUID,
        val dryRun: Boolean,
    ) : ClaimDecision

    /** [dryRun]: the holder row's stored `dry_run`, answered on the `202` (D-195 (D)). */
    data class Wait(
        val runId: UUID,
        val status: RunStatus,
        val dryRun: Boolean,
    ) : ClaimDecision

    data class AbandonThenOpen(
        val runId: UUID,
    ) : ClaimDecision
}

/**
 * D-46's exactly-one rule as a pure function: done ⇒ replay · live within its budget ⇒ wait on it · live past
 * budget + [GRACE] ⇒ abandon it and open anew · no holder (none, or only failed/abandoned runs) ⇒ open.
 * A `waiting` run is never abandoned by the clock (D-97): its open tasks hold it, however long they take.
 */
object IdempotencyPolicy {
    val GRACE: Duration = Duration.ofMinutes(2)

    fun decide(
        holder: KeyHolder?,
        now: Instant,
    ): ClaimDecision {
        if (holder == null || holder.status.freesKey) return ClaimDecision.Open
        return when (holder.status) {
            RunStatus.CLOSED -> ClaimDecision.Replay(holder.runId, holder.dryRun)
            RunStatus.WAITING -> ClaimDecision.Wait(holder.runId, holder.status, holder.dryRun)
            else ->
                if (now.isAfter(holder.startedAt + holder.budget + GRACE)) {
                    ClaimDecision.AbandonThenOpen(holder.runId)
                } else {
                    ClaimDecision.Wait(holder.runId, holder.status, holder.dryRun)
                }
        }
    }
}

/**
 * The ledger's idempotency key for one run kind (review-273 N1): `<prefix>:` + the SHA-256 hex of [material]'s JSON text.
 * The key index is global, so every caller-asserted key is namespaced inside [material] (caller subject, deployment …).
 */
fun idempotencyKey(
    prefix: String,
    material: kotlinx.serialization.json.JsonArray,
): String =
    "$prefix:" +
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(material.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
