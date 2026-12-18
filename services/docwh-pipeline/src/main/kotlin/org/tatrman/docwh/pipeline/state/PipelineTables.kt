// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.state

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.json.jsonb

/** Exposed mappings of the `pipeline` DB (`db/pipeline/V1__pipeline.sql`, `V4__runs_lifecycle.sql`). JSONB is carried as its JSON text. */
internal object Documents : Table("documents") {
    val documentId = text("document_id")
    val version = text("version")
    val feed = text("feed")
    val subjectId = text("subject_id")
    val assetId = text("asset_id")
    val planId = text("plan_id")
    val planHash = text("plan_hash")
    val status = text("status")
    val registeredAt = timestampWithTimeZone("registered_at")
    override val primaryKey = PrimaryKey(documentId, version)
}

internal object Plans : Table("plans") {
    val planId = text("plan_id")
    val kind = text("kind")
    val documentId = text("document_id")
    val version = text("version")
    val subjectId = text("subject_id")
    val feed = text("feed")
    val generation = text("generation")
    val round = integer("round")
    val status = text("status")
    val registryVersion = text("registry_version")
    val planHash = text("plan_hash")
    val sourceId = long("source_id").nullable()
    val documentUnitId = long("document_unit_id").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    val rerun = array<String>("rerun")
    override val primaryKey = PrimaryKey(planId)
}

internal object Steps : Table("steps") {
    val stepId = text("step_id")
    val planId = text("plan_id")
    val family = text("family")
    val versionHash = text("version_hash")
    val unitScope = text("unit_scope")
    val unitId = long("unit_id").nullable()
    val state = text("state")
    val remaining = integer("remaining")
    val dependsOn = array<String>("depends_on")
    val whenExpr = text("when_expr")
    val runId = text("run_id").nullable()
    val attempt = integer("attempt")
    val visibility = text("visibility")
    val notBefore = timestampWithTimeZone("not_before").nullable()
    val error = text("error").nullable()
    val updatedAt = timestampWithTimeZone("updated_at")
    val reused = bool("reused")
    val errors = integer("errors")
    override val primaryKey = PrimaryKey(stepId)
}

internal object Runs : Table("runs") {
    val runId = text("run_id")
    val stepId = text("step_id")
    val planId = text("plan_id")
    val family = text("family")
    val versionHash = text("version_hash")
    val documentId = text("document_id")
    val visibility = text("visibility")
    val status = text("status")
    val worker = text("worker")
    val startedAt = timestampWithTimeZone("started_at")
    val finishedAt = timestampWithTimeZone("finished_at").nullable()
    val usage = jsonb("usage", { it }, { it }).nullable()
    val artefactRef = text("artefact_ref")
    val annotations = integer("annotations")
    val generation = text("generation")
    val error = text("error").nullable()
    val verdictIds = array<String>("verdict_ids")
    val supersededBy = text("superseded_by").nullable()
    override val primaryKey = PrimaryKey(runId)
}

internal object AppliedCompletions : Table("applied_completions") {
    val runId = text("run_id")
    override val primaryKey = PrimaryKey(runId)
}

internal object Bundles : Table("bundles") {
    val bundleRef = text("bundle_ref")
    val planId = text("plan_id")
    val body = jsonb("body", { it }, { it })
    override val primaryKey = PrimaryKey(bundleRef)
}

internal object Changes : Table("changes") {
    val changeId = text("change_id")
    val family = text("family")
    val versionHash = text("version_hash")
    val visibility = text("visibility")
    val familiesTransitive = array<String>("families_transitive")
    val createdAt = timestampWithTimeZone("created_at")
    val roots = array<String>("roots")
    override val primaryKey = PrimaryKey(changeId)
}

internal object AffectedSets : Table("affected_sets") {
    val changeId = text("change_id")
    val family = text("family")
    val versionHash = text("version_hash")
    val documentId = text("document_id")
    val version = text("version")
    val planId = text("plan_id").nullable()
    val state = text("state")
    val subjectId = text("subject_id")
    override val primaryKey = PrimaryKey(changeId, documentId)
}

internal object Jobs : Table("reprocessing_jobs") {
    val jobId = text("job_id")
    val family = text("family")
    val versionHash = text("version_hash")
    val generation = text("generation")
    val scope = jsonb("scope", { it }, { it }).nullable()
    val documents = long("documents")
    val done = long("done")
    val costEstimate = double("cost_estimate").nullable()
    val status = text("status")
    val createdAt = timestampWithTimeZone("created_at")
    val changeId = text("change_id")
    val priority = text("priority")
    val verdict = text("verdict").nullable()
    val reportRef = text("report_ref").nullable()
    val updatedAt = timestampWithTimeZone("updated_at")
    val detail = text("detail").nullable()
    override val primaryKey = PrimaryKey(jobId)
}

internal object ProcessorVersions : Table("processor_versions") {
    val family = text("family")
    val versionHash = text("version_hash")
    val processor = jsonb("processor", { it }, { it })
    override val primaryKey = PrimaryKey(family, versionHash)
}

internal object RegistryVersions : Table("registry_versions") {
    val version = text("version")
    val body = jsonb("body", { it }, { it })
    override val primaryKey = PrimaryKey(version)
}

internal object RunArtefacts : Table("run_artefacts") {
    val runId = text("run_id")
    val protocol = jsonb("protocol", { it }, { it })
    val createdAt = timestampWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(runId)
}
