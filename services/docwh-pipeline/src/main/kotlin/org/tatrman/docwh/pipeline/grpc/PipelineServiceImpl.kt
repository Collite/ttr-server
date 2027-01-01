// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.grpc

import io.grpc.Status
import io.grpc.stub.StreamObserver
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.errorNumber
import org.tatrman.docwh.pipeline.operator.Caller
import org.tatrman.docwh.pipeline.operator.OperationException
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.unexpectedError
import org.tatrman.docwh.pipeline.v1.AffectedSet
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.v1.EvaluateJobRequest
import org.tatrman.docwh.pipeline.v1.GetCatalogueRequest
import org.tatrman.docwh.pipeline.v1.GetCatalogueResponse
import org.tatrman.docwh.pipeline.v1.GetGraphRequest
import org.tatrman.docwh.pipeline.v1.GetLineageRequest
import org.tatrman.docwh.pipeline.v1.GetPlanRequest
import org.tatrman.docwh.pipeline.v1.GetRunRequest
import org.tatrman.docwh.pipeline.v1.Graph
import org.tatrman.docwh.pipeline.v1.JobRequest
import org.tatrman.docwh.pipeline.v1.Lineage
import org.tatrman.docwh.pipeline.v1.ListAssetsRequest
import org.tatrman.docwh.pipeline.v1.ListAssetsResponse
import org.tatrman.docwh.pipeline.v1.ListJobsRequest
import org.tatrman.docwh.pipeline.v1.ListJobsResponse
import org.tatrman.docwh.pipeline.v1.ListProcessorsRequest
import org.tatrman.docwh.pipeline.v1.ListProcessorsResponse
import org.tatrman.docwh.pipeline.v1.ListRunsRequest
import org.tatrman.docwh.pipeline.v1.ListRunsResponse
import org.tatrman.docwh.pipeline.v1.PipelineServiceGrpc
import org.tatrman.docwh.pipeline.v1.Plan
import org.tatrman.docwh.pipeline.v1.PromoteJobRequest
import org.tatrman.docwh.pipeline.v1.PromoteRunRequest
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.docwh.pipeline.v1.ReprocessRequest
import org.tatrman.docwh.pipeline.v1.ReprocessingJob
import org.tatrman.docwh.pipeline.v1.RetryPlanRequest
import org.tatrman.docwh.pipeline.v1.RetryStepRequest
import org.tatrman.docwh.pipeline.v1.Run

/**
 * The PipelineService gRPC surface — the cluster-internal door (connectors, docproc, the operator's port-forward):
 * every rpc is [Operations]' (the operator REST mirror calls the same), with the caller [Caller.INTERNAL]. The
 * lifecycle writes — `Reprocess`, `ApproveJob`, `EvaluateJob`, `PromoteJob`, `AbortJob`, `PromoteRun`, `RetryStep`,
 * `RetryPlan` — need the service token ([ServiceTokenInterceptor]): `UNAUTHENTICATED`
 * `auth/service-token` without it. The reads and `RegisterAsset` stay open. The v1
 * `RunPipeline`/`ListPipelines`/`GetPipeline` are gone (the feed's graph runs on `RegisterAsset`;
 * `Reprocess` is the explicit re-run).
 */
class PipelineServiceImpl(
    private val ops: Operations,
) : PipelineServiceGrpc.PipelineServiceImplBase() {
    private val log = LoggerFactory.getLogger(PipelineServiceImpl::class.java)
    private val caller = Caller.INTERNAL

    override fun listProcessors(
        request: ListProcessorsRequest,
        responseObserver: StreamObserver<ListProcessorsResponse>,
    ) = answer(responseObserver) { ops.listProcessors(request) }

    override fun getGraph(
        request: GetGraphRequest,
        responseObserver: StreamObserver<Graph>,
    ) = answer(responseObserver) { ops.getGraph(request) }

    override fun registerAsset(
        request: RegisterAssetRequest,
        responseObserver: StreamObserver<Asset>,
    ) = answer(responseObserver) { ops.registerAsset(caller, request) }

    override fun listAssets(
        request: ListAssetsRequest,
        responseObserver: StreamObserver<ListAssetsResponse>,
    ) = answer(responseObserver) { ops.listAssets(Caller.INTERNAL, request) }

    override fun getPlan(
        request: GetPlanRequest,
        responseObserver: StreamObserver<Plan>,
    ) = answer(responseObserver) { ops.getPlan(caller, request) }

    override fun listRuns(
        request: ListRunsRequest,
        responseObserver: StreamObserver<ListRunsResponse>,
    ) = answer(responseObserver) { ops.listRuns(caller, request) }

    override fun getRun(
        request: GetRunRequest,
        responseObserver: StreamObserver<Run>,
    ) = answer(responseObserver) { ops.getRun(caller, request) }

    override fun reprocess(
        request: ReprocessRequest,
        responseObserver: StreamObserver<ReprocessingJob>,
    ) = write(responseObserver, "Reprocess") { ops.reprocess(caller, request) }

    override fun approveJob(
        request: JobRequest,
        responseObserver: StreamObserver<ReprocessingJob>,
    ) = write(responseObserver, "ApproveJob") { ops.approveJob(caller, request) }

    override fun evaluateJob(
        request: EvaluateJobRequest,
        responseObserver: StreamObserver<ReprocessingJob>,
    ) = write(responseObserver, "EvaluateJob") { ops.evaluateJob(caller, request) }

    override fun promoteJob(
        request: PromoteJobRequest,
        responseObserver: StreamObserver<ReprocessingJob>,
    ) = write(responseObserver, "PromoteJob") { ops.promoteJob(caller, request) }

    override fun abortJob(
        request: JobRequest,
        responseObserver: StreamObserver<ReprocessingJob>,
    ) = write(responseObserver, "AbortJob") { ops.abortJob(caller, request) }

    override fun getJob(
        request: JobRequest,
        responseObserver: StreamObserver<ReprocessingJob>,
    ) = answer(responseObserver) { ops.getJob(caller, request) }

    override fun listJobs(
        request: ListJobsRequest,
        responseObserver: StreamObserver<ListJobsResponse>,
    ) = answer(responseObserver) { ops.listJobs(caller, request) }

    override fun getAffectedSet(
        request: JobRequest,
        responseObserver: StreamObserver<AffectedSet>,
    ) = answer(responseObserver) { ops.getAffectedSet(caller, request) }

    override fun promoteRun(
        request: PromoteRunRequest,
        responseObserver: StreamObserver<Run>,
    ) = write(responseObserver, "PromoteRun") { ops.promoteRun(caller, request) }

    /** A lifecycle write: [block] under [answer] when the call carries the service token, else UNAUTHENTICATED. */
    private fun <T> write(
        observer: StreamObserver<T>,
        rpc: String,
        block: () -> T,
    ) = answer(observer) {
        if (!ServiceTokenInterceptor.SERVICE.get()) {
            throw OperationException(
                Status.Code.UNAUTHENTICATED,
                "auth/service-token",
                "$rpc needs the pipeline's service token as `authorization: Bearer …` metadata",
            )
        }
        block()
    }

    /** [block]'s answer, or its refusal as a status (the slug leads the description). */
    private fun <T> answer(
        observer: StreamObserver<T>,
        block: () -> T,
    ) {
        val value =
            try {
                block()
            } catch (e: OperationException) {
                observer.onError(Status.fromCode(e.code).withDescription(e.message).asException())
                return
            } catch (e: Exception) {
                val number = errorNumber()
                log.error("PipelineService call failed (number {})", number, e)
                observer.onError(Status.INTERNAL.withDescription(unexpectedError(number)).asException())
                return
            }
        observer.onNext(value)
        observer.onCompleted()
    }

    override fun getLineage(
        request: GetLineageRequest,
        responseObserver: StreamObserver<Lineage>,
    ) = answer(responseObserver) { ops.getLineage(caller, request) }

    override fun getCatalogue(
        request: GetCatalogueRequest,
        responseObserver: StreamObserver<GetCatalogueResponse>,
    ) = answer(responseObserver) { ops.getCatalogue(caller, request) }

    override fun retryStep(
        request: RetryStepRequest,
        responseObserver: StreamObserver<Plan>,
    ) = write(responseObserver, "RetryStep") { ops.retryStep(caller, request) }

    override fun retryPlan(
        request: RetryPlanRequest,
        responseObserver: StreamObserver<Plan>,
    ) = write(responseObserver, "RetryPlan") { ops.retryPlan(caller, request) }
}
