// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.operator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import io.grpc.Status
import org.slf4j.LoggerFactory
import com.google.protobuf.util.JsonFormat
import org.tatrman.docwh.pipeline.artefacts.ArtefactSweeper
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.catalog.AssetRecord
import org.tatrman.docwh.pipeline.catalog.CatalogDocument
import kotlinx.serialization.json.add
import org.tatrman.docwh.pipeline.catalog.DocumentWithdrawal
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.clients.StoreWithdrawn
import org.tatrman.docwh.pipeline.state.DocumentState
import org.tatrman.docwh.pipeline.dispatch.WorkItemDispatcher
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.v1.CatalogueDocument
import org.tatrman.docwh.pipeline.v1.CatalogueFeed
import org.tatrman.docwh.pipeline.v1.CatalogueVersion
import org.tatrman.docwh.pipeline.v1.GetCatalogueRequest
import org.tatrman.docwh.pipeline.v1.GetCatalogueResponse
import org.tatrman.docwh.pipeline.v1.GetLineageRequest
import org.tatrman.docwh.pipeline.v1.Lineage
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.Processor
import org.tatrman.docwh.pipeline.v1.RecordRowRef
import org.tatrman.docwh.pipeline.v1.RetryPlanRequest
import org.tatrman.docwh.pipeline.v1.RetryStepRequest
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.docwh.pipeline.catalog.AssetRefusedException
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.grpc.PackProtos
import org.tatrman.docwh.pipeline.grpc.PlanProtos
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.runs.JOB_ABORTED
import org.tatrman.docwh.pipeline.runs.LifecycleException
import org.tatrman.docwh.pipeline.runs.RunLifecycle
import org.tatrman.docwh.pipeline.runs.abortedJobOf
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.ChangeRow
import org.tatrman.docwh.pipeline.state.JobRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.RunQuery
import org.tatrman.docwh.pipeline.v1.AffectedSet
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.v1.EvaluateJobRequest
import org.tatrman.docwh.pipeline.v1.GetGraphRequest
import org.tatrman.docwh.pipeline.v1.GetPlanRequest
import org.tatrman.docwh.pipeline.v1.GetRunRequest
import org.tatrman.docwh.pipeline.v1.Graph
import org.tatrman.docwh.pipeline.v1.JobRequest
import org.tatrman.docwh.pipeline.v1.ListJobsRequest
import org.tatrman.docwh.pipeline.v1.ListJobsResponse
import org.tatrman.docwh.pipeline.v1.ListProcessorsRequest
import org.tatrman.docwh.pipeline.v1.ListProcessorsResponse
import org.tatrman.docwh.pipeline.v1.ListRunsRequest
import org.tatrman.docwh.pipeline.v1.ListRunsResponse
import org.tatrman.docwh.pipeline.v1.Plan
import org.tatrman.docwh.pipeline.v1.PromoteJobRequest
import org.tatrman.docwh.pipeline.v1.PromoteRunRequest
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.docwh.pipeline.v1.ReprocessRequest
import org.tatrman.docwh.pipeline.v1.ReprocessingJob
import org.tatrman.docwh.pipeline.v1.Run
import org.tatrman.docwh.store.v1.RunVisibility

/** What a withdrawal keeps, as its answer names it: never read "withdrawn" as "erased". */
val WITHDRAWAL_KEPT =
    listOf(
        "catalogue row",
        "staged bytes",
        "run history",
        "subject outputs until the subject's next round (its consolidated Record annotations, world-database rows)",
    )

private val StoreJson = Json { encodeDefaults = true }

/**
 * An operation refused: [code] is its gRPC status (the REST mirror maps it to HTTP), [slug] the answer. [http], when
 * set, is the REST status where no gRPC code has the right twin (502: the warehouse behind the pipeline failed).
 */
class OperationException(
    val code: Status.Code,
    val slug: String,
    detail: String,
    val http: Int? = null,
) : RuntimeException("$slug: $detail")

/**
 * Who asks. A document is visible iff the caller sees one of its `Context.marts` ([mart]:
 * the mart's ACL — its owner, or one of its visibility roles, as docwh-mcp's RLS reads it); [mart] null = every mart
 * (the service identity and the cluster-internal gRPC port: connectors, docproc — the pipeline's own traffic).
 * [operator] = the role `docwh-operator`: the writes (`RegisterAsset`, `Reprocess`, the job verbs, `PromoteRun`, the
 * retries) and job reads need it; job reads also require visibility of every affected document and subject member. [service] = the pipeline's service identity, the only one
 * the staged bundles are served to.
 */
class Caller(
    val subject: String,
    val operator: Boolean,
    private val mart: ((String) -> Boolean)?,
    val service: Boolean = false,
) {
    /** Whether the caller sees every mart (no filter). */
    val all: Boolean get() = mart == null

    fun sees(documentMarts: Collection<String>): Boolean = mart == null || documentMarts.any(mart)

    companion object {
        val INTERNAL = Caller("internal", operator = true, mart = null, service = true)
    }
}

/** An asset [Operations.readableAsset] let a caller read: its catalogue [record], and the type and name to serve it by. */
data class ReadableAsset(
    val record: AssetRecord,
    val mimeType: String,
    val originalName: String,
)

/**
 * The PipelineService operations, proto in and proto out, behind both doors: the gRPC service
 * ([org.tatrman.docwh.pipeline.grpc.PipelineServiceImpl]) and the operator REST mirror (`http/OperatorRoutes.kt`, the
 * same shapes as JSON) call these, so the two never answer differently. A refusal is an [OperationException].
 */
class Operations(
    private val pack: PackState,
    private val catalog: AssetCatalog,
    private val registration: RegisterAssetService?,
    private val state: ProcessingState?,
    private val lifecycle: RunLifecycle?,
    private val planner: Planner? = null,
    private val dispatcher: WorkItemDispatcher? = null,
    private val artefacts: ArtefactSweeper? = null,
    private val store: StoreClient? = null,
) {
    private val log = LoggerFactory.getLogger(Operations::class.java)

    // ── the pack ──────────────────────────────────────────────────────────────────────────────────────────────────

    /** Every processor of the pack (`feed` = ""), or a feed's in its graph's order. */
    fun listProcessors(req: ListProcessorsRequest): ListProcessorsResponse {
        val loaded = loaded()
        val processors =
            if (req.feed.isEmpty()) {
                loaded.processors.values.sortedBy { it.family }
            } else {
                (loaded.feeds[req.feed] ?: throw unknownFeed(req.feed, loaded)).processors
            }
        return ListProcessorsResponse
            .newBuilder()
            .addAllProcessors(processors.map(PackProtos::processor))
            .addAllMessages(PackProtos.messages(loaded))
            .build()
    }

    fun getGraph(req: GetGraphRequest): Graph {
        val loaded = loaded()
        val graph = loaded.feeds[req.feed] ?: throw unknownFeed(req.feed, loaded)
        return PackProtos.graph(loaded, graph)
    }

    // ── documents in ──────────────────────────────────────────────────────────────────────────────────────────────

    fun registerAsset(
        caller: Caller,
        req: RegisterAssetRequest,
    ): Asset {
        requireOperator(caller, "RegisterAsset")
        val service =
            registration
                ?: throw OperationException(Status.Code.FAILED_PRECONDITION, "asset/no-pack", "no pack is loaded")
        return try {
            service.register(req)
        } catch (e: AssetRefusedException) {
            throw OperationException(e.status, e.slug, e.message.orEmpty())
        }
    }

    /**
     * The assets [caller] may see ("reads filtered by the caller's marts"): those whose
     * catalogued document's `context.marts` the caller sees; an asset with no catalogued document (a v1 asset, or one
     * not catalogued yet) only to a caller who sees every mart. Filtered before the limit, so a page is never short.
     */
    fun listAssets(
        caller: Caller,
        req: org.tatrman.docwh.pipeline.v1.ListAssetsRequest,
    ): org.tatrman.docwh.pipeline.v1.ListAssetsResponse {
        val assets =
            catalog
                .list(req.sourceFeed.takeIf { it.isNotBlank() })
                .asSequence()
                .map { it to catalog.documentOfAsset(it.id) }
                .filter { (_, doc) -> sees(caller, doc) }
                .let { if (req.limit > 0) it.take(req.limit) else it }
                .toList()
                .map { (it, doc) ->
                    // a v2 asset joins its catalogued document (id, version, the current plan)
                    Asset
                        .newBuilder()
                        .setId(it.id)
                        .setAssetRef(it.assetRef)
                        .setStagedAt(it.stagedAt)
                        .setDocument(
                            doc?.document ?: org.tatrman.docwh.pipeline.v1.SourceDocument
                                .newBuilder()
                                .setFeed(it.sourceFeed)
                                .setMimeType(it.mimeType)
                                .setOriginalName(it.originalName)
                                .build(),
                        ).setPlanId(
                            doc
                                ?.let { d ->
                                    state?.tx { document(d.document.documentId, d.document.version)?.planId }
                                }.orEmpty(),
                        ).build()
                }
        return org.tatrman.docwh.pipeline.v1.ListAssetsResponse
            .newBuilder()
            .addAllAssets(assets)
            .build()
    }

    // ── plans and runs ────────────────────────────────────────────────────────────────────────────────────────────

    /** A plan by id, or a document version's current plan (the promoted generation's, else g0); steps in graph order. */
    fun getPlan(
        caller: Caller,
        req: GetPlanRequest,
    ): Plan {
        val st = state()
        val planId =
            req.planId.ifEmpty {
                if (req.documentId.isEmpty() || req.version.isEmpty()) {
                    throw OperationException(
                        Status.Code.INVALID_ARGUMENT,
                        "plan/request",
                        "plan_id, or document_id + version",
                    )
                }
                st.tx { document(req.documentId, req.version)?.planId }
                    ?: throw OperationException(
                        Status.Code.NOT_FOUND,
                        "plan/not-found",
                        "${req.documentId}@${req.version}",
                    )
            }
        val (plan, steps) =
            st.tx { plan(planId)?.let { it to steps(planId) } }
                ?: throw OperationException(Status.Code.NOT_FOUND, "plan/not-found", planId)
        if (!visible(caller, plan)) throw OperationException(Status.Code.NOT_FOUND, "plan/not-found", planId)
        val order =
            (pack as? PackState.Loaded)
                ?.pack
                ?.feeds
                ?.get(plan.feed)
                ?.processors
                ?.withIndex()
                ?.associate { (i, p) -> p.family to i }
                .orEmpty()
        val sorted =
            steps.sortedWith(
                compareBy({ order[it.family] ?: Int.MAX_VALUE }, { it.unitId ?: -1 }, { it.stepId }),
            )
        return PlanProtos.plan(plan, sorted)
    }

    /** Runs by document / family / visibility, by run id, a page at a time (`page_token` = the last run id). */
    fun listRuns(
        caller: Caller,
        req: ListRunsRequest,
    ): ListRunsResponse {
        val st = state()
        val size = if (req.pageSize in 1..1000) req.pageSize else 100
        val visibility =
            req.visibility
                .takeIf { it != RunVisibility.RUN_VISIBILITY_UNSPECIFIED && it != RunVisibility.UNRECOGNIZED }
                ?.name
        val out = mutableListOf<org.tatrman.docwh.pipeline.state.RunRow>()
        var after = req.pageToken.ifEmpty { null }
        var exhausted = false
        // the mart filter drops rows after the read: read on until a page's worth (and one more) is visible
        while (out.size <= size && !exhausted) {
            val batch =
                st.tx {
                    runs(
                        RunQuery(
                            req.documentId.ifEmpty { null },
                            null,
                            req.family.ifEmpty { null },
                            visibility,
                            after,
                            size + 1,
                        ),
                    )
                }
            exhausted = batch.size <= size
            out +=
                if (caller.all) {
                    batch
                } else {
                    batch.filter { r -> st.tx { plan(r.planId) }?.let { visible(caller, it) } == true }
                }
            after = batch.lastOrNull()?.runId
        }
        val page = out.take(size)
        return ListRunsResponse
            .newBuilder()
            .addAllRuns(page.map(PlanProtos::run))
            .setNextPageToken(if (out.size > size) page.last().runId else "")
            .build()
    }

    fun getRun(
        caller: Caller,
        req: GetRunRequest,
    ): Run {
        val st = state()
        val run =
            st.tx { run(req.runId) } ?: throw OperationException(Status.Code.NOT_FOUND, "run/not-found", req.runId)
        val plan = st.tx { plan(run.planId) }
        if (plan == null ||
            !visible(caller, plan)
        ) {
            throw OperationException(Status.Code.NOT_FOUND, "run/not-found", req.runId)
        }
        return PlanProtos.run(run)
    }

    // ── the runs lifecycle ──────────────────────────────────────────────────────────────────────────────

    fun reprocess(
        caller: Caller,
        req: ReprocessRequest,
    ): ReprocessingJob {
        requireOperator(caller, "Reprocess")
        return job { reprocess(req.family, req.version, if (req.hasScopeJson()) req.scopeJson else null, req.priority) }
    }

    /**
     * `POST /v1/subjects/retire-earlier` `{dryRun, subjectIds?}` ([RunLifecycle.retireEarlierRounds]): a person with
     * docwh-operator only; the service identity is refused (`auth/person-required`). [dryRun] is required, a boolean.
     * Answers `{dryRun, retired: [{subjectId, family, round, runId, by}]}`.
     */
    fun retireEarlierRounds(
        caller: Caller,
        body: String,
    ): String {
        requireOperator(caller, "RetireEarlierRounds")
        if (caller.service) {
            log.info("RetireEarlierRounds refused: the service identity")
            throw OperationException(
                Status.Code.PERMISSION_DENIED,
                "auth/person-required",
                "a retirement is a person's act: the service identity cannot retire earlier rounds",
            )
        }
        val json = runCatching { Json.parseToJsonElement(body.ifBlank { "{}" }) as? JsonObject }.getOrNull()
        val dryRun = (json?.get("dryRun") as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
        val ids = json?.get("subjectIds")
        val subjectIds =
            when (ids) {
                null -> null
                is JsonArray -> ids.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                else -> listOf(null)
            }
        if (json == null || dryRun == null || subjectIds?.any { it.isNullOrEmpty() } == true) {
            throw OperationException(
                Status.Code.INVALID_ARGUMENT,
                "retire-earlier/request",
                "dryRun is required (true or false); subjectIds, if given, is a list of subject ids",
            )
        }
        val lc = lifecycle()
        val retired = lifecycled { lc.retireEarlierRounds(subjectIds?.filterNotNull(), dryRun) }
        log.info("RetireEarlierRounds by {} (dryRun {}): {} run(s)", caller.subject, dryRun, retired.size)
        return buildJsonObject {
            put("dryRun", dryRun)
            putJsonArray("retired") {
                retired.forEach { r ->
                    addJsonObject {
                        put("subjectId", r.subjectId)
                        put("family", r.family)
                        put("round", r.round)
                        put("runId", r.runId)
                        put("by", r.by)
                    }
                }
            }
        }.toString()
    }

    fun approveJob(
        caller: Caller,
        req: JobRequest,
    ): ReprocessingJob {
        requireOperator(caller, "ApproveJob")
        requireVisibleJob(caller, req.jobId)
        return job { approve(req.jobId) }
    }

    fun evaluateJob(
        caller: Caller,
        req: EvaluateJobRequest,
    ): ReprocessingJob {
        requireOperator(caller, "EvaluateJob")
        requireVisibleJob(caller, req.jobId)
        return job { evaluate(req.jobId, req.verdict, req.reportRef) }
    }

    fun promoteJob(
        caller: Caller,
        req: PromoteJobRequest,
    ): ReprocessingJob {
        requireOperator(caller, "PromoteJob")
        requireVisibleJob(caller, req.jobId)
        return job { promoteJob(req.jobId) }
    }

    fun abortJob(
        caller: Caller,
        req: JobRequest,
    ): ReprocessingJob {
        requireOperator(caller, "AbortJob")
        requireVisibleJob(caller, req.jobId)
        return job { abort(req.jobId) }
    }

    fun getJob(
        caller: Caller,
        req: JobRequest,
    ): ReprocessingJob {
        requireOperator(caller, "GetJob")
        val read = readJob(caller, req.jobId, includeAffected = false)
        return PlanProtos.job(read.job, read.change.familiesTransitive)
    }

    fun listJobs(
        caller: Caller,
        req: ListJobsRequest,
    ): ListJobsResponse {
        requireOperator(caller, "ListJobs")
        val limit = if (req.limit in 1..1000) req.limit else 100
        if (caller.all) {
            val rows = state().readSnapshot { jobs(limit) }
            return ListJobsResponse.newBuilder().addAllJobs(rows.map { PlanProtos.job(it) }).build()
        }
        val access = JobReadAccess(caller)
        val visible = mutableListOf<ReprocessingJob>()
        val pageSize = minOf(limit, 100)
        var before: JobRow? = null
        while (visible.size < limit) {
            // Each bounded page captures its jobs, changes, affected rows and subject members together. Release
            // the pipeline connection before catalogue queries or store ACL HTTP calls; neither belongs to this DB.
            val page =
                state().readSnapshot {
                    jobs(pageSize, before).map { row -> row to jobRead(row, caller, includeAffected = true) }
                }
            if (page.isEmpty()) break
            for ((_, read) in page) {
                if (read != null && access.visible(read)) visible += PlanProtos.job(read.job)
                if (visible.size == limit) break
            }
            if (page.size < pageSize) break
            before = page.last().first
        }
        return ListJobsResponse.newBuilder().addAllJobs(visible).build()
    }

    fun getAffectedSet(
        caller: Caller,
        req: JobRequest,
    ): AffectedSet {
        requireOperator(caller, "GetAffectedSet")
        val read = readJob(caller, req.jobId, includeAffected = true)
        return PlanProtos.affectedSet(read.change, read.affected)
    }

    fun promoteRun(
        caller: Caller,
        req: PromoteRunRequest,
    ): Run {
        requireOperator(caller, "PromoteRun")
        val lc = lifecycle()
        return PlanProtos.run(lifecycled { lc.promoteRun(req.runId) })
    }

    /**
     * The catalogued asset [caller] may read the bytes of, by [assetId] or by its stage key [assetRef]
     * (exactly one is given): its record, and the name and type its document was registered with. An unknown id, an
     * unknown key and an asset out of every mart the caller sees are one refusal with one body — `asset/not-found`
     * names neither the id nor the key, so a 404 says nothing about which of the three it was.
     */
    fun readableAsset(
        caller: Caller,
        assetId: String?,
        assetRef: String?,
    ): ReadableAsset {
        val record = assetId?.let { catalog.get(it) } ?: assetRef?.let { catalog.byRef(it) }
        if (record == null || !assetVisible(caller, record)) {
            throw OperationException(Status.Code.NOT_FOUND, "asset/not-found", "no such asset")
        }
        val doc = catalog.documentOfAsset(record.id)?.document
        return ReadableAsset(
            record,
            mimeType = doc?.mimeType?.ifBlank { null } ?: record.mimeType,
            originalName = doc?.originalName?.ifBlank { null } ?: record.originalName,
        )
    }

    /** Whether [caller] sees the asset [record] — its document's marts; a v1 asset with no document, every mart only. */
    fun assetVisible(
        caller: Caller,
        record: AssetRecord,
    ): Boolean = sees(caller, catalog.documentOfAsset(record.id))

    // ── the operator's views and the hosts' reads ───────────────────────────────────────────────────────

    /**
     * Lineage v2 of one asset, from the durable catalogue; the asset's document's marts gate it, and
     * an asset with no catalogued document answers only a caller who sees every mart.
     */
    fun getLineage(
        caller: Caller,
        req: GetLineageRequest,
    ): Lineage {
        val doc = catalog.documentOfAsset(req.assetId)
        if (catalog.get(req.assetId) == null || !sees(caller, doc)) {
            throw OperationException(Status.Code.NOT_FOUND, "lineage/not-found", req.assetId)
        }
        val l = catalog.lineage(req.assetId)
        val sources =
            doc
                ?.let { d ->
                    state?.tx { document(d.document.documentId, d.document.version)?.let { plan(it.planId)?.sourceId } }
                }
        return Lineage
            .newBuilder()
            .setAssetId(req.assetId)
            .addAllRunIds(l.runs.map { it.runId })
            .addAllSourceIds(listOfNotNull(sources))
            .addAllPageIds(l.pageIds)
            .addAllUnitIds(l.unitIds)
            .addAllAnnotationIds(l.annotationIds)
            .addAllRecordRows(
                l.rows.map {
                    RecordRowRef
                        .newBuilder()
                        .setEntity(
                            it.entity,
                        ).setRowId(it.rowId)
                        .setConsolidationRun(it.consolidationRun)
                        .build()
                },
            ).also { b -> doc?.let { b.document = it.document } }
            .build()
    }

    /** Feeds → documents → versions → their current plan's state, the caller's marts only. */
    fun getCatalogue(
        caller: Caller,
        req: GetCatalogueRequest,
    ): GetCatalogueResponse {
        val limit = if (req.limit in 1..10_000) req.limit else 1000
        val docs =
            catalog
                .documents()
                .filter { req.feed.isEmpty() || it.document.feed == req.feed }
                .filter { caller.sees(it.document.context.martsList) }
        val byDocument = docs.groupBy { it.document.documentId }.entries.take(limit)
        val feeds =
            byDocument
                .groupBy { (_, versions) ->
                    versions.first().document.feed
                }.toSortedMap()
                .map { (feed, entries) ->
                    CatalogueFeed
                        .newBuilder()
                        .setFeed(feed)
                        .addAllDocuments(
                            entries.map { (id, versions) ->
                                CatalogueDocument
                                    .newBuilder()
                                    .setDocumentId(id)
                                    .setSubjectId(versions.first().document.subjectId)
                                    .addAllVersions(versions.map(::catalogueVersion))
                                    .build()
                            },
                        ).build()
                }
        return GetCatalogueResponse.newBuilder().addAllFeeds(feeds).build()
    }

    private fun catalogueVersion(d: CatalogDocument): CatalogueVersion {
        val current =
            state?.tx {
                document(d.document.documentId, d.document.version)?.let { plan(it.planId) }
            }
        return CatalogueVersion
            .newBuilder()
            .setVersion(d.document.version)
            .setAssetId(d.assetId)
            .setRegisteredAt(d.registeredAt?.toString().orEmpty())
            .setStatus(d.document.status)
            .setPlanId(current?.planId.orEmpty())
            .setPlanStatus(current?.status ?: PlanStatus.PLAN_STATUS_UNSPECIFIED)
            .setGeneration(current?.generation.orEmpty())
            .addAllMarts(d.document.context.martsList)
            .build()
    }

    /** a FAILED step runs again as its next attempt (docwh-operator); answers its plan. */
    fun retryStep(
        caller: Caller,
        req: RetryStepRequest,
    ): Plan {
        requireOperator(caller, "RetryStep")
        val (pl, d) = planning()
        val planId =
            state().tx {
                step(req.stepId)?.let { s -> plan(s.planId) }?.let {
                    refuseWithdrawn(this, it.documentId)
                    refuseAborted(this, it)
                }
                val ready =
                    pl.retry(this, req.stepId)
                        ?: throw OperationException(Status.Code.FAILED_PRECONDITION, "step/not-failed", req.stepId)
                d.dispatch(this, ready)
                step(req.stepId)!!.planId
            }
        return getPlan(caller, GetPlanRequest.newBuilder().setPlanId(planId).build())
    }

    /** Every FAILED step of a plan runs again (docwh-operator). */
    fun retryPlan(
        caller: Caller,
        req: RetryPlanRequest,
    ): Plan {
        requireOperator(caller, "RetryPlan")
        val (pl, d) = planning()
        state().tx {
            val plan = plan(req.planId) ?: throw OperationException(Status.Code.NOT_FOUND, "plan/not-found", req.planId)
            refuseWithdrawn(this, plan.documentId)
            refuseAborted(this, plan)
            steps(req.planId).filter { it.state == StepState.STEP_FAILED }.forEach { s ->
                pl.retry(this, s.stepId)?.let { d.dispatch(this, it) }
            }
        }
        return getPlan(caller, GetPlanRequest.newBuilder().setPlanId(req.planId).build())
    }

    // ── withdrawal ────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Withdraws every version of [documentId] (REST only, `POST /v1/documents/{id}/withdraw`): a person with
     * docwh-operator who sees the document; the service identity is refused (`auth/person-required`).
     *
     * The order, every step safe to repeat: (1) under the document's row lock in the pipeline DB, refuse while a run
     * of it is in flight (409 `document/runs-in-flight`), else write the withdrawal `pending` and the status
     * `withdrawn` in the catalogue, then the status in the pipeline DB, which commits with the lock; a run start reads
     * the status under that lock ([WorkItemDispatcher]). (2) The Store removes the document; when it fails the answer
     * is 502 `store/unavailable`, the withdrawal stays `pending`, and the same request finishes it. (3) The
     * withdrawal turns `done` with the Store's counts. A request on a `done` one answers its record,
     * `alreadyWithdrawn: true`, without calling the Store.
     *
     * The answer says what stays (`kept`) and that it is not undone (`reversible: false`).
     */
    fun withdrawDocument(
        caller: Caller,
        documentId: String,
        reason: String,
        prepareRebuild: Boolean = true,
    ): String {
        requireOperator(caller, "WithdrawDocument")
        if (caller.service) {
            log.info("WithdrawDocument {} refused: the service identity", documentId)
            throw OperationException(
                Status.Code.PERMISSION_DENIED,
                "auth/person-required",
                "a withdrawal is a person's act: the service identity cannot withdraw a document",
            )
        }
        if (reason.isBlank()) {
            throw OperationException(
                Status.Code.INVALID_ARGUMENT,
                "withdraw/reason-required",
                "a non-blank reason is required",
            )
        }
        val versions = catalog.versionsOf(documentId)
        if (versions.isEmpty()) throw OperationException(Status.Code.NOT_FOUND, "document/not-found", documentId)
        if (!versions.all { sees(caller, it) }) {
            throw OperationException(Status.Code.PERMISSION_DENIED, "document/not-visible", documentId)
        }
        val store =
            store
                ?: throw OperationException(Status.Code.FAILED_PRECONDITION, "store/not-configured", "no store client")
        catalog.withdrawal(documentId)?.takeIf { it.state == DocumentWithdrawal.DONE }?.let {
            val subjects = subjectsOf(null, versions, documentId)
            val rebuild =
                when {
                    it.rebuildJobId != null -> rebuildJson(it.rebuildJobId, subjects)
                    subjects.isEmpty() -> skippedJson("no subjects", subjects)
                    else -> skippedJson("already withdrawn", subjects)
                }
            return withdrawalJson(it, versions, alreadyWithdrawn = true, rebuild)
        }
        val now = java.time.Instant.now()
        state().tx {
            lockDocument(documentId)
            val inFlight = inFlightRuns(documentId) + inFlightSubjectRuns(subjectsOf(this, versions, documentId))
            if (inFlight.isNotEmpty()) {
                throw OperationException(
                    Status.Code.FAILED_PRECONDITION,
                    "document/runs-in-flight",
                    "$documentId has runs in flight (its own, or its subject's): ${inFlight.joinToString()}; " +
                        "withdraw it once they have ended",
                )
            }
            catalog.beginWithdrawal(documentId, reason.trim(), caller.subject, now)
            documentsOf(documentId).forEach { putDocument(it.copy(status = DocumentState.WITHDRAWN)) }
        }
        log.info("WithdrawDocument {} by {}: pending, calling the store", documentId, caller.subject)
        val removed =
            try {
                store.withdraw(documentId)
            } catch (e: StoreException) {
                log.warn("WithdrawDocument {}: the store failed ({}); the withdrawal stays pending", documentId, e.slug)
                throw OperationException(
                    Status.Code.UNAVAILABLE,
                    "store/unavailable",
                    "the warehouse did not remove $documentId (${e.slug}); the withdrawal stays pending: " +
                        "send the same request again",
                    http = 502,
                )
            }
        val done =
            catalog.finishWithdrawal(
                documentId,
                StoreJson.encodeToString(StoreWithdrawn.serializer(), removed),
                java.time.Instant.now(),
            )
        log.info("WithdrawDocument {}: done ({} sources)", documentId, removed.sourceIds.size)
        val rebuild = prepareRebuild(caller, done, subjectsOf(null, versions, documentId), prepareRebuild)
        return withdrawalJson(catalog.withdrawal(documentId) ?: done, versions, alreadyWithdrawn = false, rebuild)
    }

    /**
     * After a withdrawal is `done`, never inside its lock: ONE job over every subject of the document,
     * `JOB_ESTIMATED` ([RunLifecycle.prepareRebuild]), its id kept on the withdrawal row. Never undone and never failed
     * by a rebuild that could not be prepared: a refusal (`job/overlap`, naming the open jobs that hold one of the
     * subjects' documents) answers `refused` with the subjects still to rebuild.
     */
    private fun prepareRebuild(
        caller: Caller,
        w: DocumentWithdrawal,
        subjects: List<String>,
        prepare: Boolean,
    ): JsonObject {
        if (subjects.isEmpty()) return skippedJson("no subjects", subjects)
        if (!prepare) return skippedJson("prepareRebuild=false", subjects)
        val job =
            try {
                lifecycle().prepareRebuild(subjects)
            } catch (e: LifecycleException) {
                log.info("WithdrawDocument {}: no rebuild prepared ({}: {})", w.documentId, e.slug, e.jobs)
                return buildJsonObject {
                    put("refused", e.slug)
                    putJsonArray("openJobs") { e.jobs.forEach { add(it) } }
                    putJsonArray("pendingSubjects") { subjects.forEach { add(it) } }
                }
            } catch (e: OperationException) {
                log.info("WithdrawDocument {}: no rebuild prepared ({})", w.documentId, e.slug)
                return buildJsonObject {
                    put("refused", e.slug)
                    putJsonArray("openJobs") {}
                    putJsonArray("pendingSubjects") { subjects.forEach { add(it) } }
                }
            }
        catalog.recordRebuild(w.documentId, job.jobId)
        log.info(
            "WithdrawDocument {} by {}: rebuild job {} prepared ({}) for {}",
            w.documentId,
            caller.subject,
            job.jobId,
            job.status.name,
            subjects,
        )
        return rebuildJson(job.jobId, subjects)
    }

    /** The rebuild job [jobId] as it stands now: its status, the subjects, its estimate. */
    private fun rebuildJson(
        jobId: String,
        subjects: List<String>,
    ): JsonObject {
        val lc = lifecycle()
        val job = state().tx { job(jobId) }
        return buildJsonObject {
            put("jobId", jobId)
            job?.let { put("status", it.status.name) }
            putJsonArray("subjects") { subjects.forEach { add(it) } }
            if (job != null) {
                putJsonObject("estimate") {
                    put("documents", job.documents)
                    put("costEstimateUsd", job.costEstimateUsd)
                    job.detail?.let { put("detail", it) }
                    putJsonArray("families") {
                        lifecycled { lc.affectedSet(jobId).first.familiesTransitive }.forEach { add(it) }
                    }
                }
            }
        }
    }

    private fun skippedJson(
        why: String,
        subjects: List<String>,
    ): JsonObject =
        buildJsonObject {
            put("skipped", why)
            if (subjects.isNotEmpty()) putJsonArray("pendingSubjects") { subjects.forEach { add(it) } }
        }

    /** The subjects [documentId] is a member of: its catalogued versions', and the pipeline's when [tx] is given. */
    private fun subjectsOf(
        tx: StateTx?,
        versions: List<CatalogDocument>,
        documentId: String,
    ): List<String> =
        (versions.map { it.document.subjectId } + tx?.documentsOf(documentId).orEmpty().map { it.subjectId })
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()

    private fun withdrawalJson(
        w: DocumentWithdrawal,
        versions: List<CatalogDocument>,
        alreadyWithdrawn: Boolean,
        rebuild: JsonObject,
    ): String =
        buildJsonObject {
            put("documentId", w.documentId)
            putJsonArray("versions") { versions.forEach { add(it.document.version) } }
            putJsonArray("subjects") { subjectsOf(null, versions, w.documentId).forEach { add(it) } }
            put("state", w.state)
            put("alreadyWithdrawn", alreadyWithdrawn)
            put("reason", w.reason)
            put("withdrawnBy", w.withdrawnBy)
            put("requestedAt", w.requestedAt.toString())
            w.doneAt?.let { put("doneAt", it.toString()) }
            w.statusBefore?.let { put("statusBefore", StoreJson.parseToJsonElement(it)) }
            w.storeCounts?.let { put("removed", StoreJson.parseToJsonElement(it)) }
            putJsonArray("kept") { WITHDRAWAL_KEPT.forEach { add(it) } }
            put("reversible", false)
            put("rebuild", rebuild)
        }.toString()

    /**
     * One manifest by its hash — the version a queued step carries, not only the loaded one (what
     * docproc's `processor(family, versionHash)` reads).
     */
    fun processor(
        family: String,
        versionHash: String,
    ): Processor {
        state?.tx { processorVersion(family, versionHash) }?.let { json ->
            return Processor.newBuilder().also { JsonFormat.parser().ignoringUnknownFields().merge(json, it) }.build()
        }
        val def = (pack as? PackState.Loaded)?.pack?.processors?.get(family)
        if (def != null && (versionHash.isEmpty() || def.versionHash == versionHash)) return PackProtos.processor(def)
        throw OperationException(Status.Code.NOT_FOUND, "processor/version-unknown", "$family @ $versionHash")
    }

    /** The resolved type registry of [version] (engine + pack) as JSON; an older plan's stays servable. */
    fun registry(version: String): String {
        state?.tx { registryVersion(version) }?.let { return it }
        val loaded = (pack as? PackState.Loaded)?.pack
        if (loaded != null && loaded.registry.version == version) return PackProtos.registryJson(loaded.registry)
        throw OperationException(Status.Code.NOT_FOUND, "registry/version-unknown", version)
    }

    /** The Graph a plan pinned: its steps' processors at their hashes, the registry version it was made with. */
    fun planGraph(
        caller: Caller,
        planId: String,
    ): Graph {
        val (plan, steps) =
            state().tx { plan(planId)?.let { it to steps(planId) } }
                ?: throw OperationException(Status.Code.NOT_FOUND, "plan/not-found", planId)
        if (!visible(caller, plan)) throw OperationException(Status.Code.NOT_FOUND, "plan/not-found", planId)
        val loaded = (pack as? PackState.Loaded)?.pack
        val graph = loaded?.feeds?.get(plan.feed)
        val order =
            graph
                ?.processors
                ?.withIndex()
                ?.associate { (i, p) -> p.family to i }
                .orEmpty()
        val processors =
            steps
                .map { it.family to it.versionHash }
                .distinct()
                .sortedWith(compareBy({ order[it.first] ?: Int.MAX_VALUE }, { it.first }))
                .map { (f, h) -> processor(f, h) }
        val families = processors.map { it.family }.toSet()
        val b =
            Graph
                .newBuilder()
                .setFeed(plan.feed)
                .addAllProcessors(processors)
                .setRegistryVersion(plan.registryVersion)
        if (loaded != null && graph != null) {
            PackProtos.graph(loaded, graph).let { g ->
                b.addAllEdges(g.edgesList.filter { it.fromFamily in families && it.toFamily in families })
                if (g.registryVersion == plan.registryVersion) b.renderPlan = g.renderPlan
            }
        }
        return b.build()
    }

    /** A staged initial bundle (`{annotations: […]}`, split's re-anchoring) — the pipeline's service identity only. */
    fun bundle(
        caller: Caller,
        ref: String,
    ): String {
        if (!caller.service) {
            throw OperationException(
                Status.Code.PERMISSION_DENIED,
                "auth/service-required",
                "a bundle is the pipeline's own traffic",
            )
        }
        return state().tx { bundle(ref) } ?: throw OperationException(Status.Code.NOT_FOUND, "bundle/not-found", ref)
    }

    /** A run's artefact (hot or cold). Its document's marts gate it. */
    fun artefact(
        caller: Caller,
        runId: String,
    ): String {
        getRun(caller, GetRunRequest.newBuilder().setRunId(runId).build())
        return (artefacts?.read(runId) ?: state().tx { artefact(runId) })
            ?: throw OperationException(Status.Code.NOT_FOUND, "artefact/not-found", runId)
    }

    private fun planning(): Pair<Planner, WorkItemDispatcher> =
        (planner ?: throw noDb()) to (dispatcher ?: throw noDb())

    private fun noDb() =
        OperationException(
            Status.Code.FAILED_PRECONDITION,
            "pipeline/no-db",
            "no pipeline DB: docwh.pipeline.pipeline.db.url is not set",
        )

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** Whether [caller] sees [plan]: a document plan through its document's marts, a subject plan through any member's. */
    fun visible(
        caller: Caller,
        plan: PlanRow,
    ): Boolean {
        if (caller.all) return true
        val docs =
            if (plan.kind == PlanRow.KIND_DOCUMENT) {
                listOf(plan.documentId to plan.version)
            } else {
                state()
                    .tx {
                        org.tatrman.docwh.pipeline.plan.Planner
                            .membersOf(this, plan)
                    }.map { it.documentId to it.version }
            }
        return docs.any { (d, v) -> catalog.document(d, v)?.let { caller.sees(it.document.context.martsList) } == true }
    }

    private data class JobRead(
        val job: JobRow,
        val change: ChangeRow,
        val affected: List<AffectedRow>,
        // Null means unresolved membership; empty affected sets are also unresolved for scoped readers.
        val documents: Set<Pair<String, String>>?,
    )

    private fun readJob(
        caller: Caller,
        id: String,
        includeAffected: Boolean,
    ): JobRead {
        val read =
            state().readSnapshot {
                job(id)?.let { jobRead(it, caller, includeAffected) }
            } ?: jobNotFound()
        if (!JobReadAccess(caller).visible(read)) jobNotFound()
        return read
    }

    /**
     * Capture only pipeline-owned state in one snapshot, including every affected subject's members.
     * Catalogue document versions are immutable (AssetCatalog.register refuses replacements) and resolved by the
     * captured exact keys after this transaction closes. Store ACLs are checked separately; there is no shared
     * database/ACL snapshot or cross-database transaction.
     */
    private fun StateTx.jobRead(
        row: JobRow,
        caller: Caller,
        includeAffected: Boolean,
    ): JobRead? {
        val change = change(row.changeId) ?: return null
        if (caller.all && !includeAffected) return JobRead(row, change, emptyList(), null)
        val rows = affected(row.changeId)
        val documents = if (caller.all) null else documentVersions(row, rows)
        return JobRead(row, change, rows, documents)
    }

    private fun StateTx.documentVersions(
        row: JobRow,
        rows: List<AffectedRow>,
    ): Set<Pair<String, String>>? {
        if (rows.isEmpty()) return null
        val documents = mutableSetOf<Pair<String, String>>()
        for (affected in rows) {
            if (affected.isSubject) {
                val subject = affected.planId?.let { plan(it) } ?: return null
                if (subject.kind != PlanRow.KIND_SUBJECT ||
                    subject.subjectId != affected.subjectId ||
                    subject.generation != row.generation
                ) {
                    return null
                }
                val members = Planner.membersOf(this, subject)
                if (members.isEmpty()) return null
                documents.addAll(members.map { it.documentId to it.version })
            } else {
                documents += affected.documentId to affected.version
            }
        }
        return documents.takeIf { keys -> keys.all { (id, version) -> id.isNotBlank() && version.isNotBlank() } }
    }

    /** A request's exact-version and mart decisions, including missing documents and failed ACL lookups. */
    private inner class JobReadAccess(
        caller: Caller,
    ) {
        private val marts = mutableMapOf<String, Boolean>()
        private val documents = mutableMapOf<Pair<String, String>, Boolean>()
        private val reader =
            if (caller.all) {
                caller
            } else {
                Caller(
                    caller.subject,
                    caller.operator,
                    mart = { mart -> marts.getOrPut(mart) { caller.sees(listOf(mart)) } },
                )
            }

        fun visible(read: JobRead): Boolean =
            reader.all ||
                read.documents?.all { key ->
                    documents.getOrPut(key) { sees(reader, catalog.document(key.first, key.second)) }
                } == true
    }

    /**
     * An existing-job write (approve, evaluate, promote, abort) needs the whole-job visibility of the
     * direct read, checked before the lifecycle validates an argument, moves the job or answers with it. A scoped
     * operator gets the one [jobNotFound] for a hidden, unresolved or absent job; an all-mart caller (admin+operator,
     * the internal service) keeps the lifecycle's own answers, so its absent-job refusal is unchanged.
     */
    private fun requireVisibleJob(
        caller: Caller,
        id: String,
    ) {
        if (!caller.all) readJob(caller, id, includeAffected = true)
    }

    // Denied and absent point reads deliberately share both slug and detail; no supplied id is reflected.
    private fun jobNotFound(): Nothing =
        throw OperationException(Status.Code.NOT_FOUND, "job/not-found", "job not found")

    private fun job(block: RunLifecycle.() -> org.tatrman.docwh.pipeline.state.JobRow): ReprocessingJob {
        val lc = lifecycle()
        val j = lifecycled { lc.block() }
        val families = lifecycled { lc.affectedSet(j.jobId).first.familiesTransitive }
        return PlanProtos.job(j, families)
    }

    private fun <T> lifecycled(block: () -> T): T =
        try {
            block()
        } catch (e: LifecycleException) {
            val code =
                when (e.kind) {
                    LifecycleException.Kind.NOT_FOUND -> Status.Code.NOT_FOUND
                    LifecycleException.Kind.INVALID -> Status.Code.INVALID_ARGUMENT
                    LifecycleException.Kind.PRECONDITION -> Status.Code.FAILED_PRECONDITION
                    LifecycleException.Kind.UNAVAILABLE -> Status.Code.UNAVAILABLE
                }
            throw OperationException(code, e.slug, e.message.orEmpty())
        }

    /** A step of a withdrawn document never runs again (409 `document/withdrawn`); a subject plan has no document. */
    private fun refuseWithdrawn(
        tx: StateTx,
        documentId: String,
    ) {
        if (documentId.isNotEmpty() && tx.documentsOf(documentId).any { it.status == DocumentState.WITHDRAWN }) {
            throw OperationException(Status.Code.FAILED_PRECONDITION, "document/withdrawn", "$documentId was withdrawn")
        }
    }

    /** A cancelled step does not come back: the way on is a new reprocess. */
    private fun refuseAborted(
        tx: StateTx,
        plan: PlanRow,
    ) {
        tx.abortedJobOf(plan)?.let {
            throw OperationException(
                Status.Code.FAILED_PRECONDITION,
                JOB_ABORTED,
                "${plan.planId} is of ${it.jobId}, which was aborted; Reprocess starts it again",
            )
        }
    }

    /** Whether [caller] sees the asset of [doc]: its marts; with no catalogued document, every mart only. */
    private fun sees(
        caller: Caller,
        doc: CatalogDocument?,
    ): Boolean = if (doc == null) caller.all else caller.sees(doc.document.context.martsList)

    private fun requireOperator(
        caller: Caller,
        what: String,
    ) {
        if (!caller.operator) {
            log.info("{} refused for {}: not docwh-operator", what, caller.subject)
            throw OperationException(
                Status.Code.PERMISSION_DENIED,
                "auth/operator-required",
                "$what needs the role docwh-operator",
            )
        }
    }

    private fun loaded(): Pack =
        when (pack) {
            is PackState.Loaded -> pack.pack
            PackState.None ->
                throw OperationException(
                    Status.Code.FAILED_PRECONDITION,
                    "pack/none",
                    "no pack is loaded (docwh.pipeline.pack.path is not set)",
                )
            is PackState.Refused ->
                throw OperationException(
                    Status.Code.UNAVAILABLE,
                    pack.refusal.slug,
                    "the pack at ${pack.path} was refused: ${pack.refusal.message}",
                )
        }

    private fun state(): ProcessingState =
        state ?: throw OperationException(
            Status.Code.FAILED_PRECONDITION,
            "pipeline/no-db",
            "no pipeline DB: docwh.pipeline.pipeline.db.url is not set",
        )

    private fun lifecycle(): RunLifecycle =
        lifecycle ?: throw OperationException(
            Status.Code.FAILED_PRECONDITION,
            "pipeline/no-db",
            "no pipeline DB: docwh.pipeline.pipeline.db.url is not set",
        )

    private fun unknownFeed(
        feed: String,
        loaded: Pack,
    ) = OperationException(
        Status.Code.NOT_FOUND,
        "graph/unknown-feed",
        "feed '$feed' is not a feed of pack ${loaded.name} (${loaded.feeds.keys})",
    )
}
