// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.corpus

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.text.Normalizer

/** A writer's optional alignment over the NFC unit text. Bounds are half-open code-point offsets. */
@Serializable
data class WordLemmaAlignment(
    val version: Int,
    val contentHash: String,
    val slots: List<WordLemmaSlot> = emptyList(),
) {
    internal fun fits(unit: UnitRecord): Boolean = contentHash == unit.contentHash && fits(unit.contentText)

    internal fun fits(text: String): Boolean {
        if (version != VERSION ||
            contentHash != contentHashOf(text) ||
            !Normalizer.isNormalized(text, Normalizer.Form.NFC)
        ) {
            return false
        }

        val words = WORD.findAll(text).iterator()
        var charEnd = 0
        var end = 0
        for (slot in slots) {
            if (!words.hasNext()) return false
            val word = words.next().range
            val start = end + text.codePointCount(charEnd, word.first)
            charEnd = word.last + 1
            end = start + text.codePointCount(word.first, charEnd)
            if (slot.start != start || slot.end != end) return false
            val lemma = slot.lemma
            if (lemma != null &&
                (!WORD.matches(lemma) || !Normalizer.isNormalized(lemma, Normalizer.Form.NFC))
            ) {
                return false
            }
        }
        return !words.hasNext()
    }

    companion object {
        const val VERSION = 1
        internal val WORD = Regex("[\\p{L}\\p{Nd}]+")
    }
}

@Serializable
data class WordLemmaSlot(
    val start: Int = 0,
    val end: Int = 0,
    val lemma: String? = null,
)

/** The persisted companion is valid only for the raw search input written with it. */
@Serializable
data class StoredWordLemmaAlignment(
    val alignment: WordLemmaAlignment,
    val rawLemmasHash: String,
) {
    internal fun forUnit(unit: UnitRecord): WordLemmaAlignment? =
        alignment.takeIf { rawLemmasHash == contentHashOf(unit.contentLemmas) && it.fits(unit) }

    internal fun toJson() = Json.encodeToString(serializer(), this)

    companion object {
        internal fun fromJson(value: String?): StoredWordLemmaAlignment? =
            value?.let {
                try {
                    Json.decodeFromString(serializer(), it)
                } catch (_: SerializationException) {
                    null
                }
            }
    }
}
