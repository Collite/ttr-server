// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.catalog

import com.google.protobuf.util.JsonFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import org.jetbrains.exposed.v1.json.jsonb
import org.tatrman.docwh.pipeline.v1.Context
import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.docwh.store.v1.Annotation
import java.time.OffsetDateTime

/** `db/catalog/V1__assets.sql` (moved unchanged from `db/migration/`). */
internal object Assets : Table("assets") {
    val id = text("id")
    val assetRef = text("asset_ref")
    val sourceFeed = text("source_feed")
    val mimeType = text("mime_type")
    val originalName = text("original_name")
    val stagedAt = timestampWithTimeZone("staged_at")
    override val primaryKey = PrimaryKey(id)
}

/** `db/catalog/V2__documents.sql`. */
internal object LineagePages : Table("lineage_pages") {
    val assetId = text("asset_id")
    val pageId = long("page_id")
    val runId = text("run_id")
    override val primaryKey = PrimaryKey(assetId, pageId)
}

internal object LineageRuns : Table("lineage_runs") {
    val assetId = text("asset_id")
    val runId = text("run_id")
    val stepId = text("step_id")
    val family = text("family")
    val generation = text("generation")
    val status = text("status")
    val versionHash = text("version_hash").nullable()
    val visibility = text("visibility")
    override val primaryKey = PrimaryKey(assetId, runId)
}

internal object LineageUnits : Table("lineage_units") {
    val assetId = text("asset_id")
    val unitId = long("unit_id")
    override val primaryKey = PrimaryKey(assetId, unitId)
}

internal object LineageAnnotations : Table("lineage_annotations") {
    val assetId = text("asset_id")
    val annotationId = long("annotation_id")
    val runId = text("run_id")
    override val primaryKey = PrimaryKey(assetId, annotationId)
}

internal object LineageRecords : Table("lineage_records") {
    val assetId = text("asset_id")
    val entity = text("entity")
    val rowId = text("row_id")
    val consolidationRun = text("consolidation_run")
    override val primaryKey = PrimaryKey(assetId, entity, rowId)
}

internal object CatalogDocuments : Table("documents") {
    val documentId = text("document_id")
    val version = text("version")
    val status = text("status")
    val createdAt = text("created_at")
    val recordedAt = text("recorded_at")
    val receivedAt = text("received_at")
    val subjectId = text("subject_id")
    val feed = text("feed")
    val mimeType = text("mime_type")
    val originalName = text("original_name")
    val lang = text("lang")
    val context = jsonb("context", { it }, { it })
    val assetId = text("asset_id")
    val contentSha256 = text("content_sha256")
    val initialBundle = jsonb("initial_bundle", { it }, { it })
    val registeredAt = timestampWithTimeZone("registered_at")
    override val primaryKey = PrimaryKey(documentId, version)
}

internal object DocumentWithdrawals : Table("document_withdrawals") {
    val documentId = text("document_id")
    val state = text("state")
    val reason = text("reason")
    val withdrawnBy = text("withdrawn_by")
    val requestedAt = timestampWithTimeZone("requested_at")
    val doneAt = timestampWithTimeZone("done_at").nullable()
    val storeCounts = jsonb("store_counts", { it }, { it }).nullable()
    val statusBefore = jsonb("status_before", { it }, { it }).nullable()
    val rebuildJobId = text("rebuild_job_id").nullable()
    override val primaryKey = PrimaryKey(documentId)
}

/**
 * The catalogue on `docwh_catalogue` (docwh-pg, durable). [register] writes the
 * asset and the document in one transaction; the document's primary key `(document_id, version)` decides a race of
 * two registrations of one version (`INSERT … ON CONFLICT DO NOTHING`, the loser writes nothing). `context` and
 * `initial_bundle` are the proto messages' JSON (`JsonFormat`), so a re-plan reads back exactly what was sent.
 */
class PostgresAssetCatalog(
    private val database: Database,
) : AssetCatalog {
    override fun record(asset: AssetRecord): AssetRecord =
        transaction(database) {
            Assets.upsert { it.write(asset) }
            asset
        }

    override fun get(id: String): AssetRecord? =
        transaction(database) {
            Assets
                .selectAll()
                .where { Assets.id eq id }
                .singleOrNull()
                ?.toAsset()
        }

    // a read of the existing column — no index, no migration (a by-id read is the door's common form)
    override fun byRef(assetRef: String): AssetRecord? =
        transaction(database) {
            Assets
                .selectAll()
                .where { Assets.assetRef eq assetRef }
                .orderBy(Assets.stagedAt to SortOrder.ASC)
                .limit(1)
                .singleOrNull()
                ?.toAsset()
        }

    override fun list(sourceFeed: String?): List<AssetRecord> =
        transaction(database) {
            Assets
                .selectAll()
                .apply { sourceFeed?.let { f -> where { Assets.sourceFeed eq f } } }
                .orderBy(Assets.stagedAt to SortOrder.ASC)
                .map { it.toAsset() }
        }

    override fun document(
        documentId: String,
        version: String,
    ): CatalogDocument? =
        transaction(database) {
            CatalogDocuments
                .selectAll()
                .where { (CatalogDocuments.documentId eq documentId) and (CatalogDocuments.version eq version) }
                .singleOrNull()
                ?.toDocument()
        }

    override fun recordPages(
        assetId: String,
        pageIds: List<Long>,
        runId: String,
    ) {
        transaction(database) {
            pageIds.distinct().forEach { id ->
                LineagePages.insertIgnore {
                    it[LineagePages.assetId] = assetId
                    it[pageId] = id
                    it[LineagePages.runId] = runId
                }
            }
        }
    }

    override fun pagesOfRun(runId: String): List<Long> =
        transaction(database) {
            LineagePages
                .selectAll()
                .where { LineagePages.runId eq runId }
                .orderBy(LineagePages.pageId to SortOrder.ASC)
                .map { it[LineagePages.pageId] }
        }

    override fun recordRun(
        assetId: String,
        run: LineageRun,
    ) {
        transaction(database) {
            LineageRuns.insertIgnore {
                it[LineageRuns.assetId] = assetId
                it[runId] = run.runId
                it[stepId] = run.stepId
                it[family] = run.family
                it[generation] = run.generation
                it[status] = run.status
                it[versionHash] = run.versionHash
                it[visibility] = run.visibility
            }
        }
    }

    override fun recordUnits(
        assetId: String,
        unitIds: List<Long>,
    ) {
        transaction(database) {
            unitIds.distinct().forEach { id ->
                LineageUnits.insertIgnore {
                    it[LineageUnits.assetId] = assetId
                    it[unitId] = id
                }
            }
        }
    }

    override fun recordAnnotations(
        assetId: String,
        runId: String,
        annotationIds: List<Long>,
    ) {
        transaction(database) {
            annotationIds.distinct().forEach { id ->
                LineageAnnotations.insertIgnore {
                    it[LineageAnnotations.assetId] = assetId
                    it[annotationId] = id
                    it[LineageAnnotations.runId] = runId
                }
            }
        }
    }

    override fun recordRows(
        assetId: String,
        rows: List<RecordRowRef>,
    ) {
        transaction(database) {
            rows.forEach { r ->
                LineageRecords.insertIgnore {
                    it[LineageRecords.assetId] = assetId
                    it[entity] = r.entity
                    it[rowId] = r.rowId
                    it[consolidationRun] = r.consolidationRun
                }
            }
        }
    }

    override fun lineage(assetId: String): CatalogLineage =
        transaction(database) {
            CatalogLineage(
                runs =
                    LineageRuns
                        .selectAll()
                        .where { LineageRuns.assetId eq assetId }
                        .orderBy(LineageRuns.runId to SortOrder.ASC)
                        .map {
                            LineageRun(
                                it[LineageRuns.runId],
                                it[LineageRuns.stepId],
                                it[LineageRuns.family],
                                it[LineageRuns.generation],
                                it[LineageRuns.status],
                                it[LineageRuns.versionHash],
                                it[LineageRuns.visibility],
                            )
                        },
                unitIds =
                    LineageUnits
                        .selectAll()
                        .where { LineageUnits.assetId eq assetId }
                        .orderBy(LineageUnits.unitId to SortOrder.ASC)
                        .map { it[LineageUnits.unitId] },
                annotationIds =
                    LineageAnnotations
                        .selectAll()
                        .where { LineageAnnotations.assetId eq assetId }
                        .orderBy(LineageAnnotations.annotationId to SortOrder.ASC)
                        .map { it[LineageAnnotations.annotationId] },
                pageIds =
                    LineagePages
                        .selectAll()
                        .where { LineagePages.assetId eq assetId }
                        .orderBy(LineagePages.pageId to SortOrder.ASC)
                        .map { it[LineagePages.pageId] },
                rows =
                    LineageRecords
                        .selectAll()
                        .where { LineageRecords.assetId eq assetId }
                        .orderBy(LineageRecords.entity to SortOrder.ASC, LineageRecords.rowId to SortOrder.ASC)
                        .map {
                            RecordRowRef(
                                it[LineageRecords.entity],
                                it[LineageRecords.rowId],
                                it[LineageRecords.consolidationRun],
                            )
                        },
            )
        }

    override fun documentOfAsset(assetId: String): CatalogDocument? =
        transaction(database) {
            CatalogDocuments
                .selectAll()
                .where { CatalogDocuments.assetId eq assetId }
                .singleOrNull()
                ?.toDocument()
        }

    override fun documents(): List<CatalogDocument> =
        transaction(database) {
            CatalogDocuments
                .selectAll()
                .orderBy(CatalogDocuments.documentId to SortOrder.ASC, CatalogDocuments.registeredAt to SortOrder.ASC)
                .map { it.toDocument() }
        }

    override fun versionsOf(documentId: String): List<CatalogDocument> =
        transaction(database) {
            CatalogDocuments
                .selectAll()
                .where { CatalogDocuments.documentId eq documentId }
                .orderBy(CatalogDocuments.registeredAt to SortOrder.ASC)
                .map { it.toDocument() }
        }

    override fun withdrawal(documentId: String): DocumentWithdrawal? =
        transaction(database) { withdrawalRow(documentId) }

    override fun beginWithdrawal(
        documentId: String,
        reason: String,
        withdrawnBy: String,
        at: java.time.Instant,
    ): DocumentWithdrawal =
        transaction(database) {
            // read before the update below: on a first request these are the connector's statuses (insertIgnore
            // keeps a repeat's row, and its status_before, as they are)
            val before =
                statusBeforeJson(
                    CatalogDocuments
                        .selectAll()
                        .where { CatalogDocuments.documentId eq documentId }
                        .map { it.toDocument() },
                )
            DocumentWithdrawals.insertIgnore {
                it[DocumentWithdrawals.documentId] = documentId
                it[state] = DocumentWithdrawal.PENDING
                it[DocumentWithdrawals.reason] = reason
                it[DocumentWithdrawals.withdrawnBy] = withdrawnBy
                it[requestedAt] = at.atOffset(java.time.ZoneOffset.UTC)
                it[statusBefore] = before
            }
            CatalogDocuments.update({ CatalogDocuments.documentId eq documentId }) {
                it[status] = DocumentWithdrawal.WITHDRAWN
            }
            withdrawalRow(documentId)!!
        }

    override fun recordRebuild(
        documentId: String,
        jobId: String,
    ): DocumentWithdrawal =
        transaction(database) {
            DocumentWithdrawals.update({
                (DocumentWithdrawals.documentId eq documentId) and DocumentWithdrawals.rebuildJobId.isNull()
            }) {
                it[rebuildJobId] = jobId
            }
            withdrawalRow(documentId)!!
        }

    override fun finishWithdrawal(
        documentId: String,
        storeCounts: String,
        at: java.time.Instant,
    ): DocumentWithdrawal =
        transaction(database) {
            DocumentWithdrawals.update({
                (DocumentWithdrawals.documentId eq documentId) and
                    (DocumentWithdrawals.state eq DocumentWithdrawal.PENDING)
            }) {
                it[state] = DocumentWithdrawal.DONE
                it[doneAt] = at.atOffset(java.time.ZoneOffset.UTC)
                it[DocumentWithdrawals.storeCounts] = storeCounts
            }
            withdrawalRow(documentId)!!
        }

    private fun withdrawalRow(documentId: String): DocumentWithdrawal? =
        DocumentWithdrawals
            .selectAll()
            .where { DocumentWithdrawals.documentId eq documentId }
            .singleOrNull()
            ?.let {
                DocumentWithdrawal(
                    documentId = it[DocumentWithdrawals.documentId],
                    state = it[DocumentWithdrawals.state],
                    reason = it[DocumentWithdrawals.reason],
                    withdrawnBy = it[DocumentWithdrawals.withdrawnBy],
                    requestedAt = it[DocumentWithdrawals.requestedAt].toInstant(),
                    doneAt = it[DocumentWithdrawals.doneAt]?.toInstant(),
                    storeCounts = it[DocumentWithdrawals.storeCounts],
                    statusBefore = it[DocumentWithdrawals.statusBefore],
                    rebuildJobId = it[DocumentWithdrawals.rebuildJobId],
                )
            }

    override fun pages(assetId: String): List<Long> =
        transaction(database) {
            LineagePages
                .selectAll()
                .where { LineagePages.assetId eq assetId }
                .orderBy(LineagePages.pageId to SortOrder.ASC)
                .map { it[LineagePages.pageId] }
        }

    override fun register(
        asset: AssetRecord,
        doc: CatalogDocument,
    ): Boolean =
        transaction(database) {
            if (CatalogDocuments
                    .selectAll()
                    .where {
                        (CatalogDocuments.documentId eq doc.document.documentId) and
                            (CatalogDocuments.version eq doc.document.version)
                    }.any()
            ) {
                return@transaction false
            }
            Assets.insertIgnore { it.write(asset) }
            val d = doc.document
            val inserted =
                CatalogDocuments
                    .insertIgnore {
                        it[documentId] = d.documentId
                        it[version] = d.version
                        it[status] = d.status
                        it[createdAt] = d.createdAt
                        it[recordedAt] = d.recordedAt
                        it[receivedAt] = d.receivedAt
                        it[subjectId] = d.subjectId
                        it[feed] = d.feed
                        it[mimeType] = d.mimeType
                        it[originalName] = d.originalName
                        it[lang] = d.lang
                        it[context] = PRINTER.print(d.context)
                        it[assetId] = doc.assetId
                        it[contentSha256] = doc.contentSha256
                        it[initialBundle] = "[" + doc.initialBundle.joinToString(",") { a -> PRINTER.print(a) } + "]"
                        it[registeredAt] =
                            (doc.registeredAt ?: java.time.Instant.now()).atOffset(java.time.ZoneOffset.UTC)
                    }.insertedCount
            if (inserted == 0) rollback()
            inserted > 0
        }

    private fun org.jetbrains.exposed.v1.core.statements.UpdateBuilder<*>.write(asset: AssetRecord) {
        this[Assets.id] = asset.id
        this[Assets.assetRef] = asset.assetRef
        this[Assets.sourceFeed] = asset.sourceFeed
        this[Assets.mimeType] = asset.mimeType
        this[Assets.originalName] = asset.originalName
        this[Assets.stagedAt] =
            asset.stagedAt.takeIf { it.isNotEmpty() }?.let(OffsetDateTime::parse) ?: OffsetDateTime.now()
    }

    private fun ResultRow.toAsset() =
        AssetRecord(
            id = this[Assets.id],
            assetRef = this[Assets.assetRef],
            sourceFeed = this[Assets.sourceFeed],
            mimeType = this[Assets.mimeType],
            originalName = this[Assets.originalName],
            stagedAt = this[Assets.stagedAt].toString(),
        )

    private fun ResultRow.toDocument(): CatalogDocument {
        val context = Context.newBuilder().also { PARSER.merge(this[CatalogDocuments.context], it) }.build()
        val bundle =
            (Json.parseToJsonElement(this[CatalogDocuments.initialBundle]) as JsonArray).jsonArray.map { e ->
                Annotation.newBuilder().also { PARSER.merge(e.toString(), it) }.build()
            }
        return CatalogDocument(
            document =
                SourceDocument
                    .newBuilder()
                    .setDocumentId(this[CatalogDocuments.documentId])
                    .setVersion(this[CatalogDocuments.version])
                    .setStatus(this[CatalogDocuments.status])
                    .setCreatedAt(this[CatalogDocuments.createdAt])
                    .setRecordedAt(this[CatalogDocuments.recordedAt])
                    .setReceivedAt(this[CatalogDocuments.receivedAt])
                    .setSubjectId(this[CatalogDocuments.subjectId])
                    .setFeed(this[CatalogDocuments.feed])
                    .setMimeType(this[CatalogDocuments.mimeType])
                    .setOriginalName(this[CatalogDocuments.originalName])
                    .setLang(this[CatalogDocuments.lang])
                    .setContext(context)
                    .build(),
            assetId = this[CatalogDocuments.assetId],
            contentSha256 = this[CatalogDocuments.contentSha256],
            initialBundle = bundle,
            registeredAt = this[CatalogDocuments.registeredAt].toInstant(),
        )
    }

    private companion object {
        val PRINTER: JsonFormat.Printer = JsonFormat.printer().omittingInsignificantWhitespace()
        val PARSER: JsonFormat.Parser = JsonFormat.parser().ignoringUnknownFields()
    }
}
