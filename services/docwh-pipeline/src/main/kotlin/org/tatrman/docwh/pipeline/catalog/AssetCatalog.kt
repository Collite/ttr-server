// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.catalog

import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.docwh.store.v1.Annotation

/**
 * The asset catalogue — what raw asset was staged, where (`assetRef`), and which
 * logical feed it belongs to (the feed binds the pipeline). The
 * write path's provenance root: asset → run → corpus entries.
 *
 * It also holds each registered document version ([CatalogDocument]): the durable
 * truth the disposable `pipeline` DB is rebuilt from, so the deploy path is [PostgresAssetCatalog] on its own
 * `docwh_catalogue` database. [InMemoryAssetCatalog] is the spec double and the no-database profile.
 */
data class AssetRecord(
    val id: String,
    val assetRef: String,
    val sourceFeed: String,
    val mimeType: String,
    val originalName: String,
    val stagedAt: String = "",
)

/**
 * A registered document version: its identity and context ([document], the connector's `SourceDocument`), the asset
 * holding its bytes, their SHA-256 (the idempotency check: the same version with the same bytes is the same
 * registration), and the connector's recorded facts as it sent them (spans over the raw text, before `split`).
 */
data class CatalogDocument(
    val document: SourceDocument,
    val assetId: String,
    val contentSha256: String,
    val initialBundle: List<Annotation> = emptyList(),
    val registeredAt: java.time.Instant? = null,
)

/**
 * One run of an asset's lineage: which step of which generation it answered, and how — with the version hash
 * and the visibility it ran with (null and empty on rows written before them).
 */
data class LineageRun(
    val runId: String,
    val stepId: String,
    val family: String,
    val generation: String,
    val status: String,
    val versionHash: String? = null,
    val visibility: String = "",
)

/**
 * An operator's withdrawal of [documentId], every version at once (`document_withdrawals`): [state] [PENDING] from the
 * moment the catalogue says `withdrawn` until the warehouse has removed the document, then [DONE] with the Store's
 * answer ([storeCounts], its JSON). Never undone: the catalogue rows and the staged bytes stay. [statusBefore] is
 * each version's status as the connector had set it (`{"<version>": "<status>"}`), written once with the row.
 */
data class DocumentWithdrawal(
    val documentId: String,
    val state: String,
    val reason: String,
    val withdrawnBy: String,
    val requestedAt: java.time.Instant,
    val doneAt: java.time.Instant? = null,
    val storeCounts: String? = null,
    val statusBefore: String? = null,
    val rebuildJobId: String? = null,
) {
    companion object {
        const val PENDING = "pending"
        const val DONE = "done"

        /** The status every catalogued version of a withdrawn document carries. */
        const val WITHDRAWN = "withdrawn"
    }
}

/** A world row a `record-etl` run wrote. */
data class RecordRowRef(
    val entity: String,
    val rowId: String,
    val consolidationRun: String,
)

/** Lineage v2 of one asset, ids only. */
data class CatalogLineage(
    val runs: List<LineageRun> = emptyList(),
    val unitIds: List<Long> = emptyList(),
    val annotationIds: List<Long> = emptyList(),
    val pageIds: List<Long> = emptyList(),
    val rows: List<RecordRowRef> = emptyList(),
)

interface AssetCatalog {
    fun record(asset: AssetRecord): AssetRecord

    fun get(id: String): AssetRecord?

    /**
     * The asset staged under [assetRef] (the form a reader holding a store `Source` uses — `Source.assetRef` is
     * this key), or null. Keys are content-addressed and carry the asset id, so at most one asset holds one.
     */
    fun byRef(assetRef: String): AssetRecord?

    fun list(sourceFeed: String? = null): List<AssetRecord>

    fun document(
        documentId: String,
        version: String,
    ): CatalogDocument?

    /**
     * Records [asset] and [doc] together; false — and nothing written — when [doc]'s `(document_id, version)` is
     * already catalogued (a concurrent registration of the same version won; the caller re-reads it).
     * The existing document, including its context/marts, is never replaced; exact-version reads are immutable.
     */
    fun register(
        asset: AssetRecord,
        doc: CatalogDocument,
    ): Boolean

    /** Lineage: the pages compile run [runId] wrote for [assetId] (idempotent). */
    fun recordPages(
        assetId: String,
        pageIds: List<Long>,
        runId: String = "",
    )

    /** The pages compiled for [assetId], by id. */
    fun pages(assetId: String): List<Long>

    /** The pages run [runId] wrote (a redelivered compile answers them instead of writing twice). */
    fun pagesOfRun(runId: String): List<Long>

    // ── Lineage v2: written as completions apply, insert-only ──────────────────────────────────────────

    fun recordRun(
        assetId: String,
        run: LineageRun,
    )

    fun recordUnits(
        assetId: String,
        unitIds: List<Long>,
    )

    fun recordAnnotations(
        assetId: String,
        runId: String,
        annotationIds: List<Long>,
    )

    fun recordRows(
        assetId: String,
        rows: List<RecordRowRef>,
    )

    fun lineage(assetId: String): CatalogLineage

    /** The document catalogued with [assetId] (an asset is one document version). */
    fun documentOfAsset(assetId: String): CatalogDocument?

    /** Every catalogued document version (the operator's catalogue, recovery), by document id and registration. */
    fun documents(): List<CatalogDocument>

    /** Every catalogued version of [documentId], oldest registration first. */
    fun versionsOf(documentId: String): List<CatalogDocument> =
        documents().filter {
            it.document.documentId ==
                documentId
        }

    /** [documentId]'s withdrawal, or null: one was ever requested iff this is not null. */
    fun withdrawal(documentId: String): DocumentWithdrawal?

    /**
     * In one transaction: [documentId]'s withdrawal row, [DocumentWithdrawal.PENDING] (kept as it is when one is
     * there: the first request's reason, person and [DocumentWithdrawal.statusBefore] stay), and the status
     * `withdrawn` on every catalogued version.
     * Answers the row as it now is.
     */
    fun beginWithdrawal(
        documentId: String,
        reason: String,
        withdrawnBy: String,
        at: java.time.Instant,
    ): DocumentWithdrawal

    /** The rebuild job a done withdrawal prepared ([DocumentWithdrawal.rebuildJobId]), written once: a set one stays. */
    fun recordRebuild(
        documentId: String,
        jobId: String,
    ): DocumentWithdrawal

    /** A pending withdrawal turns [DocumentWithdrawal.DONE] with the Store's answer; a done one stays as it is. */
    fun finishWithdrawal(
        documentId: String,
        storeCounts: String,
        at: java.time.Instant,
    ): DocumentWithdrawal
}

class InMemoryAssetCatalog : AssetCatalog {
    private val assets = linkedMapOf<String, AssetRecord>()
    private val documents = linkedMapOf<Pair<String, String>, CatalogDocument>()
    private val pages = linkedMapOf<String, MutableSet<Long>>()
    private val pagesByRun = linkedMapOf<String, MutableSet<Long>>()

    @Synchronized
    override fun recordPages(
        assetId: String,
        pageIds: List<Long>,
        runId: String,
    ) {
        pages.getOrPut(assetId) { linkedSetOf() } += pageIds
        if (runId.isNotEmpty()) pagesByRun.getOrPut(runId) { linkedSetOf() } += pageIds
    }

    @Synchronized
    override fun pages(assetId: String): List<Long> = pages[assetId].orEmpty().sorted()

    @Synchronized
    override fun pagesOfRun(runId: String): List<Long> = pagesByRun[runId].orEmpty().sorted()

    private val runs = linkedMapOf<String, LinkedHashMap<String, LineageRun>>()
    private val units = linkedMapOf<String, MutableSet<Long>>()
    private val annotations = linkedMapOf<String, MutableSet<Long>>()
    private val rows = linkedMapOf<String, LinkedHashMap<Pair<String, String>, RecordRowRef>>()

    @Synchronized
    override fun recordRun(
        assetId: String,
        run: LineageRun,
    ) {
        runs.getOrPut(assetId) { linkedMapOf() }.putIfAbsent(run.runId, run)
    }

    @Synchronized
    override fun recordUnits(
        assetId: String,
        unitIds: List<Long>,
    ) {
        units.getOrPut(assetId) { linkedSetOf() } += unitIds
    }

    @Synchronized
    override fun recordAnnotations(
        assetId: String,
        runId: String,
        annotationIds: List<Long>,
    ) {
        annotations.getOrPut(assetId) { linkedSetOf() } += annotationIds
    }

    @Synchronized
    override fun recordRows(
        assetId: String,
        rows: List<RecordRowRef>,
    ) {
        rows.forEach { this.rows.getOrPut(assetId) { linkedMapOf() }.putIfAbsent(it.entity to it.rowId, it) }
    }

    @Synchronized
    override fun lineage(assetId: String): CatalogLineage =
        CatalogLineage(
            runs[assetId]?.values?.sortedBy { it.runId }.orEmpty(),
            units[assetId].orEmpty().sorted(),
            annotations[assetId].orEmpty().sorted(),
            pages[assetId].orEmpty().sorted(),
            rows[assetId]?.values?.sortedWith(compareBy({ it.entity }, { it.rowId })).orEmpty(),
        )

    @Synchronized
    override fun documentOfAsset(assetId: String): CatalogDocument? =
        documents.values.firstOrNull {
            it.assetId ==
                assetId
        }

    @Synchronized
    override fun documents(): List<CatalogDocument> = documents.values.toList()

    private val withdrawals = linkedMapOf<String, DocumentWithdrawal>()

    @Synchronized
    override fun withdrawal(documentId: String): DocumentWithdrawal? = withdrawals[documentId]

    @Synchronized
    override fun beginWithdrawal(
        documentId: String,
        reason: String,
        withdrawnBy: String,
        at: java.time.Instant,
    ): DocumentWithdrawal {
        val before =
            withdrawals[documentId]?.statusBefore
                ?: statusBeforeJson(documents.values.filter { it.document.documentId == documentId })
        documents.replaceAll { (id, _), d ->
            if (id != documentId) {
                d
            } else {
                d.copy(
                    document =
                        d.document
                            .toBuilder()
                            .setStatus(DocumentWithdrawal.WITHDRAWN)
                            .build(),
                )
            }
        }
        return withdrawals.getOrPut(documentId) {
            DocumentWithdrawal(documentId, DocumentWithdrawal.PENDING, reason, withdrawnBy, at, statusBefore = before)
        }
    }

    @Synchronized
    override fun recordRebuild(
        documentId: String,
        jobId: String,
    ): DocumentWithdrawal {
        val w = withdrawals.getValue(documentId)
        if (w.rebuildJobId != null) return w
        return w.copy(rebuildJobId = jobId).also { withdrawals[documentId] = it }
    }

    @Synchronized
    override fun finishWithdrawal(
        documentId: String,
        storeCounts: String,
        at: java.time.Instant,
    ): DocumentWithdrawal {
        val w = withdrawals.getValue(documentId)
        if (w.state == DocumentWithdrawal.DONE) return w
        return w.copy(state = DocumentWithdrawal.DONE, doneAt = at, storeCounts = storeCounts).also {
            withdrawals[documentId] =
                it
        }
    }

    override fun record(asset: AssetRecord): AssetRecord {
        assets[asset.id] = asset
        return asset
    }

    override fun get(id: String): AssetRecord? = assets[id]

    override fun byRef(assetRef: String): AssetRecord? = assets.values.firstOrNull { it.assetRef == assetRef }

    override fun list(sourceFeed: String?): List<AssetRecord> =
        assets.values.filter { sourceFeed == null || it.sourceFeed == sourceFeed }.toList()

    override fun document(
        documentId: String,
        version: String,
    ): CatalogDocument? = documents[documentId to version]

    @Synchronized
    override fun register(
        asset: AssetRecord,
        doc: CatalogDocument,
    ): Boolean {
        val key = doc.document.documentId to doc.document.version
        if (key in documents) return false
        assets[asset.id] = asset
        documents[key] = doc.copy(registeredAt = doc.registeredAt ?: java.time.Instant.now())
        return true
    }
}

/** `{"<version>": "<status>"}` of [versions], as `document_withdrawals.status_before` keeps it. */
internal fun statusBeforeJson(versions: List<CatalogDocument>): String =
    kotlinx.serialization.json
        .buildJsonObject {
            versions.forEach { put(it.document.version, kotlinx.serialization.json.JsonPrimitive(it.document.status)) }
        }.toString()
