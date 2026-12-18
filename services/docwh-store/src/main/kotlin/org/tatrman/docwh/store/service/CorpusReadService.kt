// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPage
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.relational.SourceKey
import org.tatrman.docwh.store.corpus.AnnotationRecord
import org.tatrman.docwh.store.corpus.SourceRecord
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.tx.Transactor

/**
 * Who a read is for. An OBO caller reads inside one mart ([Mart]); the pipeline's service identity
 * (docwh-pipeline, `docproc`, `docproc-llm`) reads across marts ([Service]): the source's mart already scoped what
 * was put in its plan.
 */
sealed interface ReadScope {
    data object Service : ReadScope

    data class Mart(
        val notebookId: String,
    ) : ReadScope
}

/** Something a read names is not there — or not in the caller's mart, which reads the same (no existence oracle). */
class NotVisibleException(
    val slug: String,
    val id: String,
) : RuntimeException("$slug: $id")

/** A source with the mart it answers for (proto `Source.notebook_id`); "" = no single mart. */
data class MartSource(
    val source: SourceRecord,
    val notebookId: String,
)

/** One page of a mart's sources ([CorpusReadService.sourcesOfMart]); [next] is null on the last page. */
data class SourceListing(
    val sources: List<MartSource>,
    val next: SourceKey?,
)

/** A source's whole tree in document order, with the source itself and its mart (`GET /sources/{id}/units`). */
data class SourceTree(
    val source: MartSource,
    val units: List<UnitRecord>,
)

/** A unit with its tree neighbours (`GetUnit`). */
data class UnitView(
    val unit: UnitRecord,
    val childIds: List<Long>,
)

/** `GET /annotations` as the service takes it (`ListAnnotationsRequest`, the mart resolved apart). */
data class AnnotationQuery(
    val sourceId: Long? = null,
    val unitId: Long? = null,
    val types: List<String> = emptyList(),
    val producers: List<String> = emptyList(),
    val runId: String? = null,
    val activeOnly: Boolean = true,
    val generation: String? = null,
    val generationProducers: List<String> = emptyList(),
    val pageSize: Int = 0,
    val afterId: Long? = null,
)

/**
 * The read surface of the unit tree and the annotation plane. Mart scope is P-8's: a unit, its source's
 * tree and an annotation are visible iff the unit's source is a member of the caller's mart; anything else is
 * [NotVisibleException] — a 404, never a 403, as `GET /sources/{id}` does. A [ReadScope.Mart] naming no notebook is
 * [NotebookNotFoundException]. Every read runs in one [Transactor.read].
 */
class CorpusReadService(
    private val relational: RelationalPort,
    private val annotations: AnnotationPort,
    private val notebooks: NotebookPort,
    private val transactor: Transactor,
) {
    fun unit(
        id: Long,
        scope: ReadScope,
    ): UnitView =
        transactor.read {
            val allowed = allowedSources(scope)
            val unit =
                relational.getUnit(id)?.takeIf { visible(it.sourceId, allowed) }
                    ?: throw NotVisibleException("unit/not-found", "$id")
            UnitView(unit, relational.childIds(id))
        }

    /**
     * A source's whole tree in document order, with the source and its mart as [sourcesOfDocument] answers them: a docproc subject step knows each member only by its source id, and reads its subject from
     * `Source.metadata.subjectId`, which split writes there and not on the DOCUMENT unit.
     */
    fun sourceTree(
        sourceId: Long,
        scope: ReadScope,
    ): SourceTree =
        transactor.read {
            val allowed = allowedSources(scope)
            val source =
                relational.getSource(sourceId)?.takeIf { visible(sourceId, allowed) }
                    ?: throw NotVisibleException("source_not_found", "$sourceId")
            SourceTree(martSources(listOf(source), scope).single(), relational.unitsOfSource(sourceId))
        }

    /**
     * The versions of a document the caller may see, newest `recordedAt` first (for `diff`), each with its
     * mart (docproc's `link` scopes its kNN by it). A mart caller sees only its own mart's sources, so that
     * mart is theirs. For the service identity it is the source's one SOURCE membership: a load binds a new source into
     * exactly one mart, and a source in none or in several answers "" (no mart to scope by — never a guess).
     */
    fun sourcesOfDocument(
        documentId: String,
        version: String?,
        scope: ReadScope,
    ): List<MartSource> =
        transactor.read {
            val allowed = allowedSources(scope)
            martSources(relational.sourcesOfDocument(documentId, version).filter { visible(it.id, allowed) }, scope)
        }

    /**
     * SC K-3 — one page of the mart's sources after [after]: at most [MartLists.limitOf] of [limit], in title
     * · id order, each with the mart, and the key the next page resumes after (null on the last). No unit is read. A
     * mart that does not exist is [NotebookNotFoundException].
     */
    fun sourcesOfMart(
        notebookId: String,
        after: SourceKey?,
        limit: Int,
    ): SourceListing =
        transactor.read {
            if (notebooks.get(notebookId) == null) throw NotebookNotFoundException(notebookId)
            val n = MartLists.limitOf(limit)
            val got = relational.sourcesOfMart(notebookId, after, n + 1)
            val page = got.take(n)
            SourceListing(
                page.map { MartSource(it, notebookId) },
                if (got.size > n) page.last().let { SourceKey(it.title, it.id) } else null,
            )
        }

    /** Each source with its mart: a mart caller's own; for the service identity its one SOURCE membership, else "". */
    private fun martSources(
        sources: List<SourceRecord>,
        scope: ReadScope,
    ): List<MartSource> =
        when (scope) {
            is ReadScope.Mart -> sources.map { MartSource(it, scope.notebookId) }
            ReadScope.Service -> {
                val marts = notebooks.martsOfSources(sources.map { it.id }.toSet())
                sources.map { MartSource(it, marts[it.id]?.singleOrNull().orEmpty()) }
            }
        }

    fun listAnnotations(
        q: AnnotationQuery,
        scope: ReadScope,
    ): AnnotationPage =
        transactor.read {
            val allowed = allowedSources(scope)
            q.unitId?.let { id ->
                if (relational.getUnit(id)?.let { visible(it.sourceId, allowed) } !=
                    true
                ) {
                    throw NotVisibleException("unit/not-found", "$id")
                }
            }
            q.sourceId?.let { id ->
                if (relational.getSource(id) == null ||
                    !visible(id, allowed)
                ) {
                    throw NotVisibleException("source_not_found", "$id")
                }
            }
            val declared = annotations.typeKeys()
            annotations.list(
                AnnotationFilter(
                    allowedSourceIds = allowed,
                    sourceId = q.sourceId,
                    unitId = q.unitId,
                    types = q.types.map { selector(it, declared) },
                    producers = q.producers,
                    runId = q.runId,
                    activeOnly = q.activeOnly,
                    generation = q.generation,
                    generationProducers = q.generationProducers.toSet(),
                ),
                q.afterId,
                pageSizeOf(q.pageSize),
            )
        }

    fun annotation(
        id: Long,
        scope: ReadScope,
    ): AnnotationRecord =
        transactor.read {
            val allowed = allowedSources(scope)
            annotations.get(id)?.takeIf { a ->
                relational.getUnit(a.unitId)?.let { visible(it.sourceId, allowed) } ==
                    true
            }
                ?: throw NotVisibleException("annotation/not-found", "$id")
        }

    /** The mart's member sources; null = every source (the service identity). */
    private fun allowedSources(scope: ReadScope): Set<Long>? =
        when (scope) {
            ReadScope.Service -> null
            is ReadScope.Mart -> {
                if (notebooks.get(scope.notebookId) == null) throw NotebookNotFoundException(scope.notebookId)
                notebooks.memberSourceIds(scope.notebookId)
            }
        }

    private fun visible(
        sourceId: Long,
        allowed: Set<Long>?,
    ): Boolean = allowed == null || sourceId in allowed

    companion object {
        const val DEFAULT_PAGE_SIZE = 50
        const val MAX_PAGE_SIZE = 500

        private val SELECTOR = Regex("^([A-Z][A-Za-z]*)\\[([a-z_][a-z0-9_]*)]$")

        fun pageSizeOf(requested: Int): Int =
            if (requested <=
                0
            ) {
                DEFAULT_PAGE_SIZE
            } else {
                requested.coerceAtMost(MAX_PAGE_SIZE)
            }

        /**
         * A `types` entry: a declared registry key is a type (`Statement[review]`); an undeclared `T[x]` whose `T` is
         * declared is a selector — `T` with payload `kind = x` (`Mention[item]`); anything else names itself
         * and matches nothing.
         */
        fun selector(
            entry: String,
            declared: Set<String>,
        ): TypeSelector {
            if (entry in declared) return TypeSelector(entry)
            val m = SELECTOR.matchEntire(entry) ?: return TypeSelector(entry)
            val (type, kind) = m.destructured
            return if (type in declared) TypeSelector(type, kind) else TypeSelector(entry)
        }
    }
}
