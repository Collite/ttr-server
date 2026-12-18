// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.SpanRecord

/** A `Chunk` annotation as retrieval reads it: its section, its first span, its text (never stored twice). */
data class ResolvedChunk(
    val chunkId: Long,
    val unitId: Long,
    val sourceId: Long,
    /** The first span: where the chunk sits in [SpanRecord.unitId]'s text (code points) — its citation's `#c`. */
    val span: SpanRecord,
    /** The spans' text, each sliced by code points from its unit's NFC text, joined by a newline. */
    val text: String,
    val producer: String,
)

/**
 * Units → their active `Chunk` annotations of a chunking family: retrieval works at chunk grain
 * over the chunking the mart's profile names. A unit with no chunk of that family answers with its legacy chunks — the
 * V5 migration's or a v1 load's ([LEGACY_PRODUCERS]) — so a v1 corpus keeps answering until a real chunk run lands.
 * One read of the chunks per [PAGE] annotations, one of the units their spans sit on.
 */
class ChunkResolver(
    private val annotations: AnnotationPort,
    private val relational: RelationalPort,
) {
    /** The chunks of each of [unitIds] that has any, in document order (by span start, then id). */
    fun resolve(
        unitIds: Set<Long>,
        family: String,
    ): Map<Long, List<ResolvedChunk>> {
        if (unitIds.isEmpty()) return emptyMap()
        val chunks = mutableListOf<AnnotationRecord>()
        var after: Long? = null
        do {
            val page =
                annotations.list(
                    AnnotationFilter(
                        allowedSourceIds = null,
                        types = listOf(TypeSelector(CHUNK)),
                        producers = listOf(family) + LEGACY_PRODUCERS,
                        unitIds = unitIds,
                    ),
                    after,
                    PAGE,
                )
            chunks += page.annotations.filter { it.spans.isNotEmpty() }
            after = page.nextAfterId
        } while (after != null)
        val chosen =
            chunks
                .groupBy { it.unitId }
                .mapValues { (_, own) -> own.filter { it.producer == family }.ifEmpty { own } }
        val units =
            relational
                .unitsByIds(
                    chosen.values
                        .flatten()
                        .flatMap { c -> c.spans.map { it.unitId } + c.unitId }
                        .toSet(),
                ).associateBy { it.id }
        return chosen
            .mapNotNull { (unitId, own) ->
                val sourceId = units[unitId]?.sourceId ?: return@mapNotNull null
                unitId to
                    own
                        .map { c ->
                            ResolvedChunk(
                                chunkId = c.id,
                                unitId = unitId,
                                sourceId = sourceId,
                                span = c.spans.first(),
                                text = textOf(c) { units[it]?.contentText.orEmpty() },
                                producer = c.producer,
                            )
                        }.sortedWith(compareBy<ResolvedChunk> { it.span.start }.thenBy { it.chunkId })
            }.toMap()
    }

    companion object {
        const val CHUNK = "Chunk"

        /** The producers of the chunks every section got before chunking was a pipeline line (V5, v1 loads). */
        val LEGACY_PRODUCERS = listOf("migration", "legacy-load")

        private const val PAGE = 1_000

        /** [chunk]'s text: each span [slice]d from its unit's text ([unitText] of the unit id), joined by a newline. */
        fun textOf(
            chunk: AnnotationRecord,
            unitText: (Long) -> String,
        ): String = chunk.spans.joinToString("\n") { s -> slice(unitText(s.unitId), s) }

        /** [text] cut at [span]'s code-point offsets; a span past the text's end is clamped (never a throw). */
        fun slice(
            text: String,
            span: SpanRecord,
        ): String {
            val n = text.codePointCount(0, text.length)
            val start = span.start.coerceIn(0, n)
            val end = span.end.coerceIn(start, n)
            return text.substring(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end))
        }
    }
}
