// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.approvals

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalBook
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.ApprovalRecord
import org.tatrman.automation.bundle.Approvable
import org.tatrman.automation.bundle.Approvables
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.checks.CheckWord
import org.tatrman.automation.checks.Checks
import org.tatrman.automation.checks.LastCheck
import org.tatrman.automation.checks.PieceName
import org.tatrman.automation.checks.Standing
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.ttrp.cases.CaseFile
import java.time.Instant
import java.util.UUID

/**
 * Approvals of what a slot serves, `main` or a preview: a change is approved on its preview, and after the merge `main` has
 * a fingerprint that is approved. Every piece asks for the check that [Standing] says; a deployment for none.
 */
class PieceApprovals(
    private val bundles: Bundles,
    private val book: ApprovalBook,
    private val given: ApprovalReader,
    private val rows: ApprovalRows,
    private val checks: Checks,
    private val now: () -> Instant,
) {
    /** What somebody wants to approve. */
    class Asked(
        val slot: String,
        val objectKind: String,
        val obj: String,
        val kind: String,
        val fingerprint: String,
        val note: String?,
    )

    /** The [record] as it is stored; it was there already when it is not [created]. */
    class Given(
        val record: JsonObject,
        val created: Boolean,
    )

    fun approve(
        asked: Asked,
        by: String,
    ): Given {
        // Taken once: a preview can move while the check is looked up.
        val at = slotted(asked.slot)
        val bundle = at.bundle
        val piece = served(asked, bundle)
        rows.standing(piece)?.let { return Given(it, created = false) }
        val standing = checks.verdicts.standing(bundle, asked.slot)
        val passed = passed(piece, standing, asked.slot)
        val stored =
            book.approve(
                ApprovalRecord(
                    id = "${UUID.randomUUID()}",
                    objectKind = piece.objectKind,
                    obj = piece.name,
                    kind = piece.kind,
                    fps = fingerprints(piece, bundle),
                    approver = by,
                    at = "${now()}",
                    note = asked.note,
                    toolchain = Approvables.toolchain(piece.kind, piece.name, piece.fingerprint, bundle),
                    slot = asked.slot,
                    person = at.owner,
                    checks = JsonArray(passed.map(::json)),
                    scores = scores(piece, standing.of(piece)),
                ),
            )
        // As the database has it, so that this answer and every later one are the same.
        return Given(checkNotNull(rows.of(UUID.fromString(stored.id))), stored.created)
    }

    /**
     * What [bundle], which [slot] serves, has without an approval, each with what its checks say, and how its approval was
     * taken back if it had one.
     */
    fun needed(
        bundle: Bundle,
        slot: String,
    ): JsonObject {
        val all = Approvables.of(bundle)
        val approved = given.snapshot(all.map { it.name }.distinct())
        val standing = checks.verdicts.standing(bundle, slot)
        return buildJsonObject {
            put("slot", slot)
            put("bundleId", bundle.id)
            put(
                "needed",
                JsonArray(
                    all.filterNot { approved.approved(it.kind, it.name, it.fingerprint) }.map { piece ->
                        val said = standing.of(piece)
                        buildJsonObject {
                            put("objectKind", piece.objectKind)
                            put("object", piece.name)
                            put("kind", piece.kind)
                            put("fingerprint", piece.fingerprint)
                            put("check", word(said))
                            put("checks", JsonArray(checksOf(said).map(::json)))
                            scores(piece, said)?.let { put("scores", it) }
                            approved.withdrawn(piece.kind, piece.name, piece.fingerprint)?.let { gone ->
                                putJsonObject("withdrawn") {
                                    put("by", gone.by)
                                    put("at", "${gone.at}")
                                    put("note", gone.note)
                                }
                            }
                            if (piece.kind == Approvables.DEPLOYMENT) {
                                val rates = bundle.reviewRates[piece.name].orEmpty()
                                put("rates", JsonObject(rates.mapValues { JsonPrimitive(it.value) }))
                            }
                        }
                    },
                ),
            )
        }
    }

    private fun slotted(slot: String): Bundles.Slotted =
        if (slot == RunRequest.MAIN) {
            bundles.served?.let { Bundles.Slotted(it, null) }
                ?: throw RequestRefused(RequestErrorCode.BUNDLE_NOT_LOADED, "this replica serves no bundle yet")
        } else {
            bundles.previewOf(slot)
                ?: throw RequestRefused(RequestErrorCode.SLOT_UNKNOWN, "there is no preview at this slot")
        }

    /** The piece that is asked about, as [bundle] has it. Two rule sets of two packages can have one name. */
    private fun served(
        asked: Asked,
        bundle: Bundle,
    ): Approvable {
        val named =
            Approvables.of(bundle).filter {
                it.objectKind == asked.objectKind && it.name == asked.obj && it.kind == asked.kind
            }
        if (named.isEmpty()) {
            throw RequestRefused(
                RequestErrorCode.PIECE_UNKNOWN,
                "the slot ${asked.slot} serves no ${asked.objectKind} ${asked.obj}",
            )
        }
        return named.firstOrNull { it.fingerprint == asked.fingerprint }
            ?: throw Approver.stale(
                asked.objectKind,
                if (asked.kind == PieceManifest.RECIPE || asked.kind == PieceManifest.WORKFLOW) "text" else asked.kind,
                asked.fingerprint,
                named.joinToString { it.fingerprint },
            )
    }

    /** The checks that [piece] rests on, none when nothing is asked of it; refused when they do not allow it. */
    private fun passed(
        piece: Approvable,
        standing: Standing,
        slot: String,
    ): List<LastCheck> =
        when (val word = standing.of(piece)) {
            CheckWord.NotAsked -> emptyList()
            is CheckWord.Passed -> word.checks
            CheckWord.WithoutCase ->
                throw RequestRefused(
                    RequestErrorCode.GOLDEN_REQUIRED,
                    "the ${piece.kind} ${piece.name} has no golden case of its own, and an approval needs one",
                    buildJsonObject {
                        put("kind", piece.kind)
                        put("name", piece.name)
                    },
                )
            is CheckWord.Missing ->
                throw RequestRefused(
                    RequestErrorCode.CHECK_MISSING,
                    "no check has decided the ${piece.kind} ${piece.name} as the slot $slot serves it",
                    buildJsonObject {
                        put("pieces", names(word.pieces.map { it.name }.sorted()))
                        put("notChecked", names(checks.verdicts.notChecked(word, standing, slot)))
                        reason(piece, word)?.let { put("reason", it) }
                    },
                )
            is CheckWord.Failed ->
                throw RequestRefused(
                    RequestErrorCode.CHECK_FAILED,
                    "the last check of the ${piece.kind} ${piece.name} as the slot $slot serves it has failed",
                    buildJsonObject {
                        put("checkId", "${word.check.id}")
                        put("slot", word.check.slot)
                        put("failed", names(checks.verdicts.failed(word)))
                    },
                )
        }

    /** What the list of the pieces to check does not say by itself. */
    private fun reason(
        piece: Approvable,
        word: CheckWord.Missing,
    ): String? {
        val owner = PieceName(piece.objectKind, piece.name)
        return when {
            !word.hasSet -> "it has no golden set, so no check can measure it"
            piece.kind == Approvables.VALUES && word.pieces.none { it.name == owner } ->
                "the ${piece.objectKind} ${piece.name} has no golden case of its own, so those decide that use it"
            else -> null
        }
    }

    /** Of an LLM call that is measured how it did on each of its golden sets. */
    private fun scores(
        piece: Approvable,
        word: CheckWord,
    ): JsonArray? =
        (word as? CheckWord.Passed)?.takeIf { piece.kind == CaseFile.LLM_CALL }?.checks?.single()?.let {
            checks.verdicts.scores(checkNotNull(it.id), piece.name, piece.fingerprint)
        }

    private fun checksOf(word: CheckWord): List<LastCheck> =
        when (word) {
            is CheckWord.Passed -> word.checks
            is CheckWord.Failed -> listOf(word.check)
            CheckWord.NotAsked, CheckWord.WithoutCase, is CheckWord.Missing -> emptyList()
        }

    private fun word(word: CheckWord): JsonPrimitive =
        when (word) {
            CheckWord.NotAsked -> JsonNull
            is CheckWord.Passed -> JsonPrimitive("passed")
            is CheckWord.Failed -> JsonPrimitive("failed")
            CheckWord.WithoutCase, is CheckWord.Missing -> JsonPrimitive("missing")
        }

    private fun json(check: LastCheck): JsonObject =
        buildJsonObject {
            put("id", "${check.id}")
            put("slot", check.slot)
        }

    private fun names(pieces: List<PieceName>) = JsonArray(pieces.map { JsonPrimitive("$it") })

    /** All that the row of a text or of values names, so that one can see under which text the values were approved. */
    private fun fingerprints(
        piece: Approvable,
        bundle: Bundle,
    ): ApprovalFps {
        val own =
            bundle.pieces[piece.name]
                ?.manifest
                ?.takeIf { it.kind == piece.objectKind }
                ?.fingerprints
        return when {
            own == null -> ApprovalFps(fp = piece.fingerprint)
            piece.objectKind == PieceManifest.WORKFLOW -> ApprovalFps(own.text, own.values, own.text)
            else -> ApprovalFps(own.text, own.values)
        }
    }
}
