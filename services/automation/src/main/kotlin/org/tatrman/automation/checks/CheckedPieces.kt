// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.NeededApproval
import org.tatrman.automation.bundle.NeededApprovals
import org.tatrman.automation.journal.NUL
import org.tatrman.ttrp.cases.CaseFile

/** A piece that can have golden cases or a golden set, as a request and an answer name it: `recipe:still_blocked`. */
internal data class PieceName(
    val kind: String,
    val name: String,
) : Comparable<PieceName> {
    override fun toString() = "$kind:$name"

    override fun compareTo(other: PieceName) = compareValuesBy(this, other, PieceName::kind, PieceName::name)

    companion object {
        private val KINDS = setOf(CaseFile.RECIPE, CaseFile.WORKFLOW, CaseFile.LLM_CALL)

        /** Refused with 400 when it is no name of such a piece. */
        fun of(text: String): PieceName {
            val named = PieceName(text.substringBefore(':', ""), text.substringAfter(':'))
            if (named.kind in KINDS && named.name.isNotBlank() && NUL !in text) return named
            throw AutomationException(
                ErrorCode.BAD_REQUEST,
                "a piece is named with its kind, one of ${KINDS.joinToString()}: `recipe:release_payment_block`",
            )
        }
    }
}

/** A piece as one bundle has it. */
internal data class CheckedPiece(
    val name: PieceName,
    val fingerprint: String,
)

/** The recipes, the workflows and the LLM calls of [bundle], and which of them uses which. */
internal class CheckedPieces(
    val bundle: Bundle,
) {
    /** By a recipe or a workflow all that a run of it needs, itself among it: the texts and the values, to any depth. */
    private val needs: Map<CheckedPiece, Set<NeededApproval>> =
        bundle.pieces.values.associate { piece ->
            CheckedPiece(PieceName(piece.manifest.kind, piece.name), piece.manifest.fingerprints.text) to
                (bundle.approvalsOf[piece.name] ?: NeededApprovals.of(piece, bundle.pieces)).toSet()
        }

    /** Two LLM calls can have one name, in two packages. */
    private val calls: Set<CheckedPiece> =
        needs.values
            .flatten()
            .filter { it.kind == CaseFile.LLM_CALL }
            .map { CheckedPiece(PieceName(it.kind, it.name), it.fingerprint) }
            .toSet()

    val all: List<CheckedPiece> =
        (needs.keys + calls).sortedWith(compareBy(CheckedPiece::name, CheckedPiece::fingerprint))

    fun named(name: PieceName): List<CheckedPiece> = all.filter { it.name == name }

    /**
     * Those that [main] does not have so: with another text, other values or another sentence, its own or of a piece that
     * it uses.
     */
    fun changedAgainst(main: CheckedPieces): List<CheckedPiece> {
        val before = main.needs.entries.associate { (piece, needed) -> piece.name to (needed to main.labels(needed)) }
        return all.filter { piece ->
            needs[piece]?.let { (it to labels(it)) != before[piece.name] } ?: (piece !in main.calls)
        }
    }

    /**
     * What a recipe's own decision says behind `because:` is in none of the fingerprints that are approved, for it explains
     * and decides nothing. A golden case compares it.
     */
    private fun labels(needed: Set<NeededApproval>): Map<String, String> =
        needed
            .mapNotNull { need -> bundle.pieces[need.name]?.takeIf { it.manifest.kind == need.kind } }
            .associate { it.name to it.manifest.fingerprints.labels }

    /** The recipes and the workflows that use [piece], to any depth. */
    fun usersOf(piece: CheckedPiece): List<CheckedPiece> {
        val used = NeededApproval(piece.name.kind, piece.name.name, piece.fingerprint)
        return needs.filter { (user, needed) -> user != piece && used in needed }.keys.toList()
    }
}
