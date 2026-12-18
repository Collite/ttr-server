// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.operator

import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.catalog.AssetRecord
import org.tatrman.docwh.pipeline.catalog.CatalogDocument
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.ChangeRow
import org.tatrman.docwh.pipeline.state.JobRow
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.v1.Context
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.SourceDocument
import java.time.Instant

/** Small durable rows: reads must preserve even the counters, report and detail a denied job could leak. */
class JobReadFixture(
    val state: ProcessingState,
    val catalog: AssetCatalog,
) {
    val epoch: Instant = Instant.parse("2026-11-19T12:00:00Z")

    fun document(
        id: String,
        mart: String,
        version: String = "v1",
    ) {
        catalog.register(
            AssetRecord("$id-$version", "$id/$version", "feed", "text/plain", "$id.txt"),
            CatalogDocument(
                SourceDocument
                    .newBuilder()
                    .setDocumentId(id)
                    .setVersion(version)
                    .setContext(Context.newBuilder().addMarts(mart))
                    .build(),
                "$id-$version",
                "hash-$id-$version",
            ),
        )
    }

    fun plan(
        id: String,
        doc: String,
        version: String = "v1",
        subject: String = "s",
        kind: String = PlanRow.KIND_DOCUMENT,
    ): PlanRow =
        PlanRow(
            id,
            kind,
            doc,
            version,
            subject,
            "feed",
            "g1",
            1,
            PlanStatus.PLAN_COMPLETE,
            "registry",
            "hash",
            createdAt = epoch,
        ).also { state.tx { putPlan(it) } }

    fun job(
        id: String,
        docs: List<Pair<String, String>>,
        newer: Long = 0,
        subjectPlan: String? = null,
    ): JobRow {
        val change = ChangeRow("change-$id", "family", "hash", "CANDIDATE", listOf("family", "downstream"), epoch)
        val job =
            JobRow(
                id,
                "family",
                "hash",
                "g1",
                null,
                73,
                19,
                12.5,
                JobStatus.JOB_EVALUATED,
                change.changeId,
                "high",
                "go",
                "private-report-$id",
                epoch.plusSeconds(newer),
                epoch,
                "private-detail-$id",
            )
        state.tx {
            putChange(change)
            docs.forEach { (doc, version) -> putAffected(AffectedRow(change.changeId, "family", "hash", doc, version)) }
            subjectPlan?.let {
                putAffected(
                    AffectedRow(change.changeId, "family", "hash", "subject:s", "", planId = it, subjectId = "s"),
                )
            }
            putJob(job)
        }
        return job
    }
}
