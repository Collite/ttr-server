// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.Approvable
import org.tatrman.automation.bundle.Approvables
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.Performers
import org.tatrman.ttrp.cases.CaseFile
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/** What the checks say of something that is to be approved. */
internal sealed interface CheckWord {
    /** No check is asked of it: it is no piece that a case runs, and no piece with a case uses it. */
    data object NotAsked : CheckWord

    class Passed(
        val checks: List<LastCheck>,
    ) : CheckWord

    class Failed(
        val check: LastCheck,
        /** The pieces whose cases counted. */
        val counted: List<CheckedPiece>,
    ) : CheckWord

    /** A recipe or a workflow without a case of its own. */
    data object WithoutCase : CheckWord

    class Missing(
        /** What one check has to have, for a verdict comes from one that had them all. */
        val pieces: List<CheckedPiece>,
        /** Those of [pieces] that have no verdict. */
        val undecided: List<CheckedPiece>,
        /** False for an LLM call without a golden set. */
        val hasSet: Boolean = true,
    ) : CheckWord
}

/** What the checks say of the pieces of one bundle in one slot, read once for all of them. */
internal class Standing(
    private val pieces: CheckedPieces,
    /** The pieces that have a case or a golden set. */
    private val withCases: Set<CheckedPiece>,
    private val last: Map<CheckedPiece, LastCheck>,
) {
    fun of(asked: Approvable): CheckWord {
        val piece = CheckedPiece(PieceName(asked.kind, asked.name), asked.fingerprint)
        return when (asked.kind) {
            PieceManifest.RECIPE, PieceManifest.WORKFLOW ->
                if (piece in withCases) word(listOf(piece)) else CheckWord.WithoutCase
            CaseFile.LLM_CALL ->
                if (piece in withCases) {
                    word(listOf(piece))
                } else {
                    CheckWord.Missing(listOf(piece), listOf(piece), hasSet = false)
                }
            Approvables.VALUES -> {
                // Only a piece with a case of its own has a verdict. The verdict of one that uses it is of its values too.
                val owner = pieces.named(PieceName(asked.objectKind, asked.name)).single()
                word(if (owner in withCases) listOf(owner) else users(owner))
            }
            Approvables.DEPLOYMENT -> CheckWord.NotAsked
            // A rule set and a context are in the verdicts of those that use them.
            else -> word(users(piece))
        }
    }

    private fun word(deciding: List<CheckedPiece>): CheckWord {
        val verdicts = deciding.associateWith(last::get)
        val failed = verdicts.entries.firstOrNull { it.value?.verdict == CheckVerdict.FAILED }
        val undecided = verdicts.filterValues { it == null }.keys.toList()
        return when {
            deciding.isEmpty() -> CheckWord.NotAsked
            failed != null -> CheckWord.Failed(checkNotNull(failed.value), together(failed.key))
            undecided.isNotEmpty() -> CheckWord.Missing(deciding.flatMap(::together).distinct(), undecided)
            else -> CheckWord.Passed(verdicts.values.filterNotNull().distinctBy { it.id })
        }
    }

    /** What one check has to have for a verdict on [piece]. An LLM call is decided by its golden sets alone. */
    fun together(piece: CheckedPiece): List<CheckedPiece> =
        if (piece.name.kind == CaseFile.LLM_CALL) listOf(piece) else listOf(piece) + users(piece)

    private fun users(piece: CheckedPiece) = pieces.usersOf(piece).filter(withCases::contains)

    fun whole(piece: CheckedPiece): String = checkNotNull(pieces.whole(piece))
}

/** Reads what the finished checks have decided. */
internal class CheckVerdicts(
    private val db: DataSource,
    private val performers: Performers,
    private val config: ChecksConfig,
) {
    fun standing(
        bundle: Bundle,
        slot: String,
    ): Standing {
        val pieces = CheckedPieces(bundle)
        return db.readCommitted { c ->
            val withCases = CheckItems(pieces, config, performers).all(c).mapTo(mutableSetOf()) { it.piece }
            Standing(pieces, withCases, last(c, pieces.all.associateWith { checkNotNull(pieces.whole(it)) }, slot))
        }
    }

    fun last(
        piece: CheckedPiece,
        whole: String,
        slot: String,
    ): LastCheck? = db.readCommitted { c -> last(c, mapOf(piece to whole), slot) }[piece]

    /**
     * The last finished check of [slot] that decided each of [wholes], or of any slot when this one has none. One that nobody
     * decided is not in the answer.
     */
    private fun last(
        c: Connection,
        wholes: Map<CheckedPiece, String>,
        slot: String,
    ): Map<CheckedPiece, LastCheck> {
        val asked = wholes.entries.toList()

        fun texts(of: (Map.Entry<CheckedPiece, String>) -> String) =
            c.createArrayOf("text", asked.map(of).toTypedArray())
        return c
            .query(
                "SELECT DISTINCT ON (a.at) a.at, p.passed, k.id, k.slot " +
                    "FROM unnest(?::text[], ?::text[], ?::text[]) WITH ORDINALITY AS a (kind, name, whole, at) " +
                    "JOIN automation.check_pieces p ON p.kind = a.kind AND p.name = a.name AND p.whole = a.whole " +
                    "JOIN automation.checks k ON k.id = p.check_id " +
                    "WHERE p.passed IS NOT NULL " +
                    "ORDER BY a.at, (k.slot = ?) DESC, k.ended_at DESC, k.id",
                texts { it.key.name.kind },
                texts { it.key.name.name },
                texts { it.value },
                slot,
            ) {
                val verdict = if (it.getBoolean(2)) CheckVerdict.PASSED else CheckVerdict.FAILED
                asked[it.getInt(1) - 1].key to LastCheck(verdict, it.getObject(3, UUID::class.java), it.getString(4))
            }.toMap()
    }

    /** Which pieces' cases failed in the check of [word]. */
    fun failed(word: CheckWord.Failed): List<PieceName> {
        val counted = word.counted.map { it.name }.toSet()
        return db
            .readCommitted { c ->
                c.query(
                    "SELECT DISTINCT piece_kind, piece FROM automation.check_items " +
                        "WHERE check_id = ? AND kind = 'case' AND passed IS FALSE",
                    word.check.id,
                ) { PieceName(it.getString(1), it.getString(2)) }
            }.filter(counted::contains)
            .sorted()
    }

    /** What the last check that left a piece of [word] undecided did not have as it is now; all of it without such a check. */
    fun notChecked(
        word: CheckWord.Missing,
        standing: Standing,
        slot: String,
    ): List<PieceName> =
        db
            .readCommitted { c ->
                word.undecided.flatMap { piece ->
                    val had = undecidedWith(c, piece, standing.whole(piece), slot)
                    standing.together(piece).filter { (it.name to standing.whole(it)) !in had }
                }
            }.map { it.name }
            .distinct()
            .sorted()

    /** Everything that the last finished check had which had this piece and did not decide it. */
    private fun undecidedWith(
        c: Connection,
        piece: CheckedPiece,
        whole: String,
        slot: String,
    ): Set<Pair<PieceName, String>> =
        c
            .query(
                "SELECT kind, name, whole FROM automation.check_pieces WHERE check_id = (" +
                    "SELECT k.id FROM automation.check_pieces p JOIN automation.checks k ON k.id = p.check_id " +
                    "WHERE p.kind = ? AND p.name = ? AND p.whole = ? AND p.passed IS NULL AND k.state = 'done' " +
                    "ORDER BY (k.slot = ?) DESC, k.ended_at DESC, k.id LIMIT 1)",
                piece.name.kind,
                piece.name.name,
                whole,
                slot,
            ) { PieceName(it.getString(1), it.getString(2)) to it.getString(3) }
            .toSet()

    /** How the LLM call [name] did in [check] on each of its golden sets: the set's checksum, the form, the score, the models. */
    fun scores(
        check: UUID,
        name: String,
        fingerprint: String,
    ): JsonArray =
        JsonArray(
            db.readCommitted { c ->
                c.query(
                    "SELECT sha256, form, outcome::text FROM automation.check_items WHERE check_id = ? " +
                        "AND kind = 'golden_set' AND piece_kind = ? AND piece = ? AND fingerprint = ? ORDER BY seq",
                    check,
                    CaseFile.LLM_CALL,
                    name,
                    fingerprint,
                ) { row ->
                    val head = mapOf("goldenSet" to row.getString(1), "form" to row.getString(2))
                    val outcome = row.getString(3)?.let { Json.parseToJsonElement(it) as? JsonObject }
                    JsonObject(
                        head.filterValues { it != null }.mapValues { JsonPrimitive(it.value) } + outcome.orEmpty(),
                    )
                }
            },
        )
}
