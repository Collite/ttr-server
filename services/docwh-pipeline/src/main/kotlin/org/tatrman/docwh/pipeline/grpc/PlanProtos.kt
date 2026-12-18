// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.grpc

import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.ChangeRow
import org.tatrman.docwh.pipeline.state.JobRow
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.AffectedSet
import org.tatrman.docwh.pipeline.v1.Plan
import org.tatrman.docwh.pipeline.v1.ReprocessingJob
import org.tatrman.docwh.pipeline.v1.Run
import org.tatrman.docwh.pipeline.v1.Step
import org.tatrman.docwh.pipeline.v1.Usage
import org.tatrman.docwh.store.v1.RunVisibility
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.docwh.pipeline.v1.CompletionStatus as ProtoCompletionStatus

/** The `pipeline` DB rows as `pipeline.proto` messages. */
object PlanProtos {
    /** [steps] in the order given (the service sorts them by the graph's topological order). */
    fun plan(
        p: PlanRow,
        steps: List<StepRow>,
    ): Plan =
        Plan
            .newBuilder()
            .setPlanId(p.planId)
            .setDocumentId(p.documentId)
            .setVersion(p.version)
            .setPlanHash(p.planHash)
            .setGeneration(p.generation)
            .setStatus(p.status)
            .setKind(p.kind)
            .setSubjectId(p.subjectId)
            .setFeed(p.feed)
            .setRegistryVersion(p.registryVersion)
            .addAllRerun(p.rerun)
            .addAllSteps(steps.map(::step))
            .build()

    fun step(s: StepRow): Step =
        Step
            .newBuilder()
            .setStepId(s.stepId)
            .setFamily(s.family)
            .setVersionHash(s.versionHash)
            .setUnitScope(s.unitScope)
            .setState(s.state)
            .addAllDependsOn(s.dependsOn)
            .setRemaining(s.remaining)
            .setWhen(s.whenExpr)
            .setAttempt(s.attempt)
            .setVisibility(RunVisibility.valueOf(s.visibility))
            .setNotBefore(s.notBefore?.toString().orEmpty())
            .setReused(s.reused)
            .also { b -> s.runId?.let { b.runId = it } }
            .build()

    fun run(r: RunRow): Run =
        Run
            .newBuilder()
            .setRunId(r.runId)
            .setStepId(r.stepId)
            .setPlanId(r.planId)
            .setFamily(r.family)
            .setVersionHash(r.versionHash)
            .setDocumentId(r.documentId)
            .setVisibility(RunVisibility.valueOf(r.visibility))
            .setStatus(
                r.status?.let { ProtoCompletionStatus.valueOf(it.name) }
                    ?: ProtoCompletionStatus.COMPLETION_STATUS_UNSPECIFIED,
            ).setWorker(r.worker)
            .setStartedAt(r.startedAt.toString())
            .setFinishedAt(r.finishedAt?.toString().orEmpty())
            .setArtefactRef(r.artefactRef)
            .setAnnotations(r.annotations)
            .setGeneration(r.generation)
            .also { b ->
                r.error?.let { b.error = it }
                r.supersededBy?.let { b.supersededBy = it }
                r.usage?.let { u ->
                    b.usage =
                        Usage
                            .newBuilder()
                            .setLatencyMs(u.latencyMs)
                            .setTokensIn(u.tokensIn)
                            .setTokensOut(u.tokensOut)
                            .setCostUsd(u.costUsd)
                            .setModelEcho(u.modelEcho)
                            .setLlmCalls(u.llmCalls)
                            .setNlpCalls(u.nlpCalls)
                            .build()
                }
            }.build()

    fun job(
        j: JobRow,
        families: List<String> = emptyList(),
    ): ReprocessingJob =
        ReprocessingJob
            .newBuilder()
            .setJobId(j.jobId)
            .setFamily(j.family)
            .setVersionHash(j.versionHash)
            .setGeneration(j.generation)
            .setDocuments(j.documents)
            .setDone(j.done)
            .setCostEstimateUsd(j.costEstimateUsd)
            .setStatus(j.status)
            .setChangeId(j.changeId)
            .setCreatedAt(j.createdAt.toString())
            .setVerdict(j.verdict.orEmpty())
            .setReportRef(j.reportRef.orEmpty())
            .setPriority(j.priority)
            .addAllFamilies(families)
            .apply {
                j.detail?.let {
                    addMessages(
                        ResponseMessage
                            .newBuilder()
                            .setSeverity(Severity.INFO)
                            .setCode("job/detail")
                            .setHumanMessage(it),
                    )
                }
            }.build()

    fun affectedSet(
        c: ChangeRow,
        rows: List<AffectedRow>,
    ): AffectedSet =
        AffectedSet
            .newBuilder()
            .setChangeId(c.changeId)
            .setFamily(c.family)
            .setVersionHash(c.versionHash)
            .addAllDocumentIds(rows.filter { !it.isSubject }.map { it.documentId })
            .addAllFamiliesTransitive(c.familiesTransitive)
            .build()
}
