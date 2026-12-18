// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.model.MetadataSingle

/**
 * Unit texts and the titles a `/traverse` listing gives them, the same on the memory profile
 * (`BrowseRoutesSpec`) and on Postgres (`PostgresProfileSpec`): the text is trimmed (Kotlin's whitespace) BEFORE it is
 * cut, so blank lines ahead of the words never make a title of "…".
 */
object UnitTitleCases {
    /** 100 code points, a supplementary one among them. */
    private val ALPHA = "Alpha 𝛂 " + "b".repeat(92)

    /** (text, metadata title, expected title). */
    val cases: List<Triple<String, String?, String>> =
        listOf(
            Triple("\n".repeat(200) + ALPHA, null, ALPHA.substring(0, ALPHA.offsetByCodePoints(0, 80)) + "…"),
            Triple("x".repeat(60) + " ".repeat(150), null, "x".repeat(60)),
            // beyond ASCII: a no-break space, an em space and an ideographic space are Kotlin whitespace too
            Triple("   Krátký text 　", null, "Krátký text"),
            Triple("y".repeat(80), null, "y".repeat(80)),
            Triple("y".repeat(81), null, "y".repeat(80) + "…"),
            Triple("\n\nText pod nadpisem", "Recenze sluchátek", "Recenze sluchátek"),
        )

    /** The [cases]' units in [sourceId], ids paired with the title each expects. */
    fun insert(
        relational: RelationalPort,
        sourceId: Long,
    ): List<Pair<Long, String>> {
        val units =
            cases.mapIndexed { i, (text, title, _) ->
                NewUnit(
                    -(i + 1L),
                    null,
                    i,
                    UnitKind.SECTION,
                    text,
                    title?.let { mapOf("title" to MetadataSingle(it)) } ?: emptyMap(),
                )
            }
        return relational.insertUnits(sourceId, units).mapIndexed { i, u -> u.id to cases[i].third }
    }
}
