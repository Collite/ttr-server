// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.grpc

import io.grpc.ManagedChannel
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.mockk
import org.tatrman.docwh.pipeline.manifest.PackRefusedException
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.v1.GetGraphRequest
import org.tatrman.docwh.pipeline.v1.GraphEdge
import org.tatrman.docwh.pipeline.v1.ListProcessorsRequest
import org.tatrman.docwh.pipeline.v1.PipelineServiceGrpc
import org.tatrman.docwh.pipeline.v1.ProcessorRole

/** `ListProcessors` and `GetGraph` served from the loaded pack, in process (nothing else mocked). */
class PipelineServiceGraphSpec :
    StringSpec({
        fun stub(pack: PackState): Pair<PipelineServiceGrpc.PipelineServiceBlockingStub, ManagedChannel> {
            val name = InProcessServerBuilder.generateName()
            InProcessServerBuilder
                .forName(name)
                .directExecutor()
                .addService(PipelineServiceImpl(Operations(pack, mockk(), null, null, null)))
                .build()
                .start()
            val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
            return PipelineServiceGrpc.newBlockingStub(channel) to channel
        }

        val loaded = PackState.Loaded(TestPack.pack)

        "GetGraph(mini-extract) returns the render-plan golden, the edges and the registry version" {
            val (s, ch) = stub(loaded)
            val graph = s.getGraph(GetGraphRequest.newBuilder().setFeed("mini-extract").build())
            graph.renderPlan shouldBe javaClass.getResource("/golden/mini-extract.render-plan.txt")!!.readText()
            graph.registryVersion shouldBe TestPack.pack.registry.version
            graph.processorsList.map { it.family }.first() shouldBe "split"
            graph.edgesList shouldContain
                GraphEdge
                    .newBuilder()
                    .setFromFamily(
                        "cz-mentions",
                    ).setToFamily("link-mentions")
                    .setType("Mention[item]")
                    .build()
            graph.messagesList shouldBe emptyList()
            ch.shutdownNow()
        }

        "a Processor carries its manifest text, version hash and role" {
            val (s, ch) = stub(loaded)
            val all = s.listProcessors(ListProcessorsRequest.getDefaultInstance()).processorsList
            all.size shouldBe 19
            val mentor = all.single { it.family == "llm-mentions" }
            mentor.role shouldBe ProcessorRole.ROLE_MENTOR
            mentor.host shouldBe "docproc-llm"
            mentor.version shouldBe "1"
            mentor.versionHash shouldStartWith "sha256:"
            mentor.manifestYaml shouldBe
                TestPack.dir
                    .resolve("processors/llm-mentions.yaml")
                    .toFile()
                    .readText()
            all.single { it.family == "cz-mentions" }.mirrorOf shouldBe "llm-mentions"
            all.single { it.family == "split" }.hasMirrorOf() shouldBe false
            s.listProcessors(ListProcessorsRequest.newBuilder().setFeed("mini-rag").build()).processorsList.map {
                it.family
            } shouldContainExactly
                listOf(
                    "split",
                    "chunk-recursive",
                    "chunk-sentence",
                    "lemmatize",
                    "embed-chunks",
                    "classify-sheet",
                    "sheet-mentions",
                    "link-sheet",
                    "sheet-item",
                )
            ch.shutdownNow()
        }

        "no pack is FAILED_PRECONDITION, a refused pack UNAVAILABLE, an unknown feed NOT_FOUND" {
            val (none, c1) = stub(PackState.None)
            shouldThrow<StatusRuntimeException> {
                none.getGraph(
                    GetGraphRequest.newBuilder().setFeed("mini-rag").build(),
                )
            }.status.code shouldBe Status.Code.FAILED_PRECONDITION
            val (refused, c2) =
                stub(
                    PackState.Refused("/packs/x", PackRefusedException("graph/cycle", null, "a → b → a")),
                )
            shouldThrow<StatusRuntimeException> { refused.listProcessors(ListProcessorsRequest.getDefaultInstance()) }
                .status
                .also {
                    it.code shouldBe Status.Code.UNAVAILABLE
                    it.description!! shouldContain "graph/cycle"
                }
            val (s, c3) = stub(loaded)
            shouldThrow<StatusRuntimeException> {
                s.getGraph(
                    GetGraphRequest.newBuilder().setFeed("mini-wiki").build(),
                )
            }.status.code shouldBe Status.Code.NOT_FOUND
            listOf(c1, c2, c3).forEach { it.shutdownNow() }
        }

        "a lifecycle write needs the service token as metadata; the reads stay open" {
            val h1 =
                org.tatrman.docwh.pipeline
                    .Harness()
            org.tatrman.docwh.pipeline.runs.Reprocessing
                .sheets(h1)
            val h =
                org.tatrman.docwh.pipeline.Harness(
                    org.tatrman.docwh.pipeline.runs.Reprocessing.chunkV2,
                    shared = h1,
                )
            val job = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId)
            h.runToEnd()
            val name = InProcessServerBuilder.generateName()
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .addService(
                        io.grpc.ServerInterceptors.intercept(
                            PipelineServiceImpl(h.operations),
                            ServiceTokenInterceptor("svc-token"),
                        ),
                    ).build()
                    .start()
            val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
            val open = PipelineServiceGrpc.newBlockingStub(channel)

            fun bearer(token: String): PipelineServiceGrpc.PipelineServiceBlockingStub {
                val md = io.grpc.Metadata()
                md.put(
                    io.grpc.Metadata.Key
                        .of("authorization", io.grpc.Metadata.ASCII_STRING_MARSHALLER),
                    "Bearer $token",
                )
                return open.withInterceptors(
                    io.grpc.stub.MetadataUtils
                        .newAttachHeadersInterceptor(md),
                )
            }
            val promote =
                org.tatrman.docwh.pipeline.v1.PromoteJobRequest
                    .newBuilder()
                    .setJobId(job.jobId)
                    .build()
            for (stub in listOf(open, bearer("not-the-token"))) {
                io.kotest.assertions.throwables
                    .shouldThrow<io.grpc.StatusRuntimeException> {
                        stub.promoteJob(
                            promote,
                        )
                    }.let {
                        it.status.code shouldBe io.grpc.Status.Code.UNAUTHENTICATED
                        it.status.description!! shouldContain "auth/service-token"
                    }
            }
            h.lifecycle.job(job.jobId).status shouldBe org.tatrman.docwh.pipeline.v1.JobStatus.JOB_RUNNING
            bearer("svc-token").promoteJob(promote).status shouldBe org.tatrman.docwh.pipeline.v1.JobStatus.JOB_PROMOTED
            open.listProcessors(ListProcessorsRequest.getDefaultInstance()).processorsCount shouldBe
                h.pack.processors.size
            channel.shutdownNow()
            server.shutdownNow()
        }

        "with no service token configured every lifecycle write is refused (fail closed)" {
            val name = InProcessServerBuilder.generateName()
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .addService(
                        io.grpc.ServerInterceptors.intercept(
                            PipelineServiceImpl(Operations(loaded, mockk(), null, null, null)),
                            ServiceTokenInterceptor(""),
                        ),
                    ).build()
                    .start()
            val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
            val md = io.grpc.Metadata()
            md.put(
                io.grpc.Metadata.Key
                    .of("authorization", io.grpc.Metadata.ASCII_STRING_MARSHALLER),
                "Bearer ",
            )
            val stub =
                PipelineServiceGrpc
                    .newBlockingStub(channel)
                    .withInterceptors(
                        io.grpc.stub.MetadataUtils
                            .newAttachHeadersInterceptor(md),
                    )
            io.kotest.assertions.throwables
                .shouldThrow<io.grpc.StatusRuntimeException> {
                    stub.abortJob(
                        org.tatrman.docwh.pipeline.v1.JobRequest
                            .newBuilder()
                            .setJobId("job-1")
                            .build(),
                    )
                }.status.code shouldBe io.grpc.Status.Code.UNAUTHENTICATED
            channel.shutdownNow()
            server.shutdownNow()
        }
    })
