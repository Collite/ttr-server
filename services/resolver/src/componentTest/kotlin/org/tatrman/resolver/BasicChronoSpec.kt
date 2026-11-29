// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.slf4j.LoggerFactory
import org.tatrman.chrono.discover.ColumnRef
import org.tatrman.chrono.discover.SemanticDiscovery
import org.tatrman.chrono.grpc.ChronoGroundingService
import org.tatrman.chrono.recognize.DateTarget
import org.tatrman.fuzzy.v1.BatchMatchRequest
import org.tatrman.fuzzy.v1.BatchMatchResponse
import org.tatrman.fuzzy.v1.FuzzyMatchResponse
import org.tatrman.fuzzy.v1.FuzzyStatusResponse
import org.tatrman.grounding.v1.GetStatusRequest
import org.tatrman.grounding.v1.GroundRequest
import org.tatrman.grounding.v1.GroundingContext
import org.tatrman.grounding.v1.GroundingServiceGrpcKt
import org.tatrman.grounding.v1.ScanRequest
import org.tatrman.grounding.v1.ScanResponse
import org.tatrman.nlp.v1.AnalyzeRequest
import org.tatrman.nlp.v1.AnalyzeResponse
import org.tatrman.nlp.v1.Capability
import org.tatrman.nlp.v1.NerEntity
import org.tatrman.nlp.v1.NlpOp
import org.tatrman.nlp.v1.StatusResponse
import org.tatrman.nlp.v1.Token
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.resolver.client.FuzzyClient
import org.tatrman.resolver.client.GroundingClient
import org.tatrman.resolver.client.NlpClient
import org.tatrman.resolver.model.ResolverThresholds
import org.tatrman.resolver.pipeline.ResolverPipeline
import org.tatrman.resolver.registry.DeclaredVocabulary
import org.tatrman.resolver.registry.SnapshotRegistry
import org.tatrman.resolver.registry.StubRegistrySource
import org.tatrman.resolver.token.ResumeTokenCodec
import org.tatrman.resolver.v1.FreshQuestion
import org.tatrman.resolver.v1.GapKind
import org.tatrman.resolver.v1.ResolveContext
import org.tatrman.resolver.v1.ResolveRequest
import org.tatrman.resolver.v1.ValueKind

/** OL W3 S3 T4: run the resolver over basic chrono's real grounding RPCs. */
class BasicChronoSpec :
    StringSpec({
        "basic chrono keeps the year grounded and leaves the relative phrase as a gap without a Scan call" {
            val name = InProcessServerBuilder.generateName()
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .addService(ChronoGroundingService(EventDate, llmFallback = null))
                    .build()
                    .start()
            val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
            val logger = LoggerFactory.getLogger("org.tatrman.resolver") as Logger
            val log = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(log)
            try {
                val stub = GroundingServiceGrpcKt.GroundingServiceCoroutineStub(channel)
                val grounder = BasicGrounder(stub)
                val status = grounder.getStatus()
                status.ready shouldBe true
                status.capabilitiesMap.containsKey("scan") shouldBe false
                shouldThrow<StatusException> { stub.scan(ScanRequest.getDefaultInstance()) }
                    .status.code shouldBe Status.Code.UNIMPLEMENTED

                val pipeline =
                    ResolverPipeline(
                        CzechParse,
                        EmptyMatches,
                        SnapshotRegistry(
                            StubRegistrySource(DeclaredVocabulary(), "basic-chrono"),
                            ResolverThresholds.LIVE,
                        ),
                        emptyMap(),
                        ResumeTokenCodec(mapOf("k1" to ByteArray(32) { it.toByte() }), "k1"),
                        grounding = grounder,
                        defaultPackage = "sales",
                    )

                val absolute = pipeline.resolve(question(ABSOLUTE)).resolutionState
                val year = absolute.valuesList.single { it.span.text == "2025" }
                year.kind shouldBe ValueKind.VALUE_KIND_GROUNDED
                year.grounding.normalizedValue shouldBe "2025-01-01T00:00:00Z/2026-01-01T00:00:00Z"
                year.attributionsList.single().attributeRef shouldBe "er.entity.sales.ordered_at"

                val relative = pipeline.resolve(question(RELATIVE)).resolutionState
                val gap = relative.gapsList.single { it.span.text == "minulý měsíc" }
                gap.kind shouldBe GapKind.GAP_KIND_G1_UNBOUND
                relative.valuesList
                    .filter { it.span.start < gap.span.end && it.span.end > gap.span.start }
                    .shouldBeEmpty()

                grounder.scanCalls shouldBe 0
                grounder.groundedSpans shouldBe listOf("2025")
                (absolute.rungLogList + relative.rungLogList).filter { it.action == "scan_failed" }.shouldBeEmpty()
                log.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.shouldBeEmpty()
            } finally {
                logger.detachAppender(log)
                log.stop()
                channel.shutdownNow()
                server.shutdownNow()
            }
        }
    }) {
    private companion object {
        const val ABSOLUTE = "Zobraz tržby za rok 2025"
        const val RELATIVE = "Zobraz tržby za minulý měsíc"

        fun question(text: String): ResolveRequest =
            ResolveRequest
                .newBuilder()
                .setFresh(FreshQuestion.newBuilder().setText(text).setLocale("cs"))
                .setContext(ResolveContext.newBuilder().setReferenceDatetime("2026-11-29T12:00:00Z"))
                .build()

        fun token(
            question: String,
            text: String,
            upos: String,
            head: Int,
            relation: String,
        ): Token =
            Token
                .newBuilder()
                .setText(text)
                .setLemma(text)
                .setUpos(upos)
                .setCharStart(question.indexOf(text))
                .setCharEnd(question.indexOf(text) + text.length)
                .setDepHead(head)
                .setDepRelation(relation)
                .build()
    }

    private object CzechParse : NlpClient {
        override suspend fun analyze(request: AnalyzeRequest): AnalyzeResponse {
            val text = request.text
            val parse =
                AnalyzeResponse
                    .newBuilder()
                    .setLanguage("cs")
                    .setDetectedLanguage("cs")
                    .addTokens(token(text, "Zobraz", "VERB", 0, "root"))
                    .addTokens(token(text, "tržby", "NOUN", 1, "obj"))
            when (text) {
                ABSOLUTE -> {
                    parse
                        .addTokens(token(text, "za", "ADP", 4, "case"))
                        .addTokens(token(text, "rok", "NOUN", 1, "obl"))
                        .addTokens(token(text, "2025", "NUM", 4, "nummod"))
                        .addEntities(
                            NerEntity
                                .newBuilder()
                                .setText("2025")
                                .setLabel("DATE")
                                .setSourceEngine("nametag3")
                                .setCharStart(text.indexOf("2025"))
                                .setCharEnd(text.length),
                        )
                }

                RELATIVE -> {
                    parse
                        .addTokens(token(text, "za", "ADP", 5, "case"))
                        .addTokens(token(text, "minulý", "ADJ", 5, "amod"))
                        .addTokens(token(text, "měsíc", "NOUN", 1, "obl"))
                }

                else -> error("Unexpected question: $text")
            }
            return parse.build()
        }

        override suspend fun getStatus(): StatusResponse =
            StatusResponse
                .newBuilder()
                .setReady(true)
                .addCapabilities(Capability.newBuilder().setLanguage("cs").setOp(NlpOp.NER))
                .addCapabilities(Capability.newBuilder().setLanguage("cs").setOp(NlpOp.DEP_PARSE))
                .build()
    }

    private object EmptyMatches : FuzzyClient {
        override suspend fun batchMatch(request: BatchMatchRequest): BatchMatchResponse =
            BatchMatchResponse
                .newBuilder()
                .addAllResults(List(request.spansCount) { FuzzyMatchResponse.getDefaultInstance() })
                .build()

        override suspend fun getStatus(): FuzzyStatusResponse = FuzzyStatusResponse.getDefaultInstance()
    }

    private object EventDate : SemanticDiscovery {
        override suspend fun periodTable(pkg: String) = null

        override suspend fun anchorColumn(
            pkg: String,
            target: DateTarget?,
        ): ColumnRef =
            ColumnRef(
                QualifiedName
                    .newBuilder()
                    .setPackage(pkg)
                    .setSchemaCode(SchemaCode.ER)
                    .setNamespace("entity")
                    .setName("sales.ordered_at")
                    .build(),
                entityName = "sales",
                columnName = "ordered_at",
            )

        override suspend fun probeReady(): Boolean = true
    }

    private class BasicGrounder(
        private val stub: GroundingServiceGrpcKt.GroundingServiceCoroutineStub,
    ) : GroundingClient {
        var scanCalls = 0
            private set
        val groundedSpans = mutableListOf<String>()

        override suspend fun scan(
            text: String,
            context: GroundingContext,
            pkg: String,
        ): ScanResponse {
            scanCalls++
            return stub.scan(
                ScanRequest
                    .newBuilder()
                    .setText(text)
                    .setContext(context)
                    .setPackage(pkg)
                    .build(),
            )
        }

        override suspend fun ground(request: GroundRequest) = stub.ground(request.also { groundedSpans += it.spanText })

        override suspend fun getStatus() = stub.getStatus(GetStatusRequest.getDefaultInstance())
    }
}
