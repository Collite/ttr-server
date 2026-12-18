// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.fulltext.FullTextPort
import org.tatrman.docwh.store.adapters.fulltext.IndexedPart
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.relational.UnitTree
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.StoredWordLemmaAlignment
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.contentHashOf
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.model.MetadataValue
import org.tatrman.docwh.store.tx.Transactor
import java.text.Normalizer

/** Thrown when ingestion targets a mart that does not exist (scope is mandatory). */
class NotebookNotFoundException(
    val notebookId: String,
) : RuntimeException("notebook not found: $notebookId")

/** One unit's lemmas from the `lemmatize` processor (`POST /load/lemmas`). */
data class LemmaInput(
    val unitId: Long,
    val contentLemmas: String,
    val lang: String = "",
    val lemmatizer: String = "",
    val wordLemmaAlignment: WordLemmaAlignment? = null,
)

private data class LemmaUpdate(
    val unit: UnitRecord,
    val rawLemmas: String,
    val metadata: Map<String, MetadataValue>,
    val alignment: StoredWordLemmaAlignment?,
)

/** A v2 load: the source, its units in input order, and each local id's real id. */
data class TreeLoadResult(
    val source: SourceRecord,
    val units: List<UnitRecord>,
    val unitIds: Map<Long, Long>,
)

/**
 * Mechanical ingestion — one source's unit tree fans out to the relational + full-text + graph (`CONTAINS`) planes
 * inside ONE transaction. A throw in any plane rolls the whole fan-out back, leaving nothing. The
 * vector plane is the one non-atomic edge — written later, by docwh-pipeline's `embed` family through `POST /load/vectors`
 * (a source keeps the vestigial `embedding_status = PENDING`) — so it is NOT in this transaction. The
 * source is added to the target mart; `notebook_id` is REQUIRED.
 *
 * One body lands a source: the v2 tree ([loadTree], `POST /load/source` with `units`). The v1 parts path (and its
 * `LegacyChunking`) is gone: no route reached it since 0.11.11 (`/load/source` with `parts`
 * and `/documents` are 410), and a v1 corpus loaded before that keeps its `legacy-load` chunks. Unit
 * text is NFC-normalized on load (spans are code points of the NFC text).
 */
class IngestionService(
    private val relational: RelationalPort,
    private val fullText: FullTextPort,
    private val notebooks: NotebookPort,
    private val graph: GraphPort,
    private val annotations: AnnotationPort,
    private val transactor: Transactor,
) {
    /**
     * The v2 body: a tree whose units carry negative local ids and local parent ids. Refused with
     * `unit/tree` unless [UnitTree.check] passes. No chunks are written — chunking is a processor's (`chunk`).
     */
    fun loadTree(
        notebookId: String,
        source: NewSource,
        units: List<NewUnit>,
    ): TreeLoadResult {
        UnitTree.check(units)?.let { throw LoadRefusedException(422, "unit/tree", it) }
        return transactor.inTransaction {
            if (notebooks.get(notebookId) == null) throw NotebookNotFoundException(notebookId)
            writeTree(notebookId, source, units)
        }
    }

    /**
     * `POST /load/lemmas` — the `lemmatize` processor's sink: `units.content_lemmas` plus `lang`/`lemmatizer` in the
     * unit's metadata. Idempotent by `(runId, unitId)`: the unit records the run that wrote it (`lemmaRunId`), so a
     * redelivered item skips it. Returns (updated, skipped). The tsv trigger that reads the lemmas is V7.
     */
    fun loadLemmas(
        runId: String,
        lemmas: List<LemmaInput>,
    ): Pair<Int, Int> {
        if (runId.isBlank()) throw LoadRefusedException(400, "run_id required", "every load names its run")
        return transactor.inTransaction {
            val units = relational.unitsForLemmaLoad(lemmas.map { it.unitId }).associateBy { it.id }
            lemmas.firstOrNull { it.unitId !in units }?.let {
                throw LoadRefusedException(
                    422,
                    "unit/not-found",
                    "${it.unitId}",
                )
            }
            val processed = mutableSetOf<Long>()
            // Prepare the entire batch under the same transaction before mutating any plane.
            val updates =
                lemmas.mapNotNull { l ->
                    val unit = units.getValue(l.unitId)
                    if ((unit.metadata[LEMMA_RUN] as? MetadataSingle)?.value == runId || !processed.add(l.unitId)) {
                        return@mapNotNull null
                    }
                    val meta =
                        buildMap<String, MetadataValue> {
                            if (l.lang.isNotBlank()) put("lang", MetadataSingle(l.lang))
                            if (l.lemmatizer.isNotBlank()) put("lemmatizer", MetadataSingle(l.lemmatizer))
                            put(LEMMA_RUN, MetadataSingle(runId))
                        }
                    val nfc = Normalizer.normalize(l.contentLemmas, Normalizer.Form.NFC)
                    val alignment = l.wordLemmaAlignment?.takeIf { it.version == WordLemmaAlignment.VERSION }
                    if (alignment != null && !alignment.fits(unit)) {
                        throw LoadRefusedException(
                            422,
                            "lemmas/alignment",
                            "unit ${unit.id}: alignment does not fit NFC text",
                        )
                    }
                    val stored =
                        alignment?.let { StoredWordLemmaAlignment(it, contentHashOf(nfc)) }
                            ?: unit.storedWordLemmaAlignment?.takeIf {
                                nfc == unit.contentLemmas && unit.wordLemmaAlignment != null
                            }
                    LemmaUpdate(unit, nfc, meta, stored)
                }
            for ((unit, rawLemmas, metadata, alignment) in updates) {
                relational.updateLemmas(unit.id, rawLemmas, metadata, alignment)
                // The memory index gets the original search input and its public metadata. Postgres uses the V8 trigger.
                fullText.index(
                    IndexedPart(unit.id, unit.sourceId, unit.contentText, unit.metadata + metadata, rawLemmas),
                )
            }
            updates.size to (lemmas.size - updates.size)
        }
    }

    private fun writeTree(
        notebookId: String,
        newSource: NewSource,
        tree: List<NewUnit>,
    ): TreeLoadResult {
        val source = relational.insertSource(newSource)
        val units =
            relational.insertUnits(
                source.id,
                tree.map { it.copy(contentText = Normalizer.normalize(it.contentText, Normalizer.Form.NFC)) },
            )
        units
            .filter { it.kind != UnitKind.DOCUMENT }
            .forEach { fullText.index(IndexedPart(it.id, source.id, it.contentText, it.metadata)) }

        // This block creates structural CONTAINS edges (Source → Unit for every unit of the tree), the fourth plane of
        // the atomic fan-out. Content links such as MENTIONS, ABOUT and RELATED are handled separately.
        val sourceNode = GraphNodeRef("source", source.id)
        graph.upsertNode(sourceNode)
        units.forEach { u ->
            val unitNode = GraphNodeRef(GraphNodeRef.UNIT, u.id)
            graph.upsertNode(unitNode)
            graph.relate(sourceNode, unitNode, GraphEdgeKind.CONTAINS, weight = u.idx.toDouble())
        }

        notebooks.addMember(notebookId, NodeKind.SOURCE, source.id)
        return TreeLoadResult(source, units, tree.zip(units).associate { (n, u) -> n.localId to u.id })
    }

    private companion object {
        const val LEMMA_RUN = "lemmaRunId"
    }
}
