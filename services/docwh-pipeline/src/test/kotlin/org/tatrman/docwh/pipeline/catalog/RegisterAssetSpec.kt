// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.catalog

import com.google.protobuf.ByteString
import com.google.protobuf.util.JsonFormat
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.grpc.PipelineServiceImpl
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.http.OperatorAuth
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import io.ktor.client.request.header
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.module
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.v1.Context
import org.tatrman.docwh.pipeline.v1.GetPlanRequest
import org.tatrman.docwh.pipeline.v1.GetRunRequest
import org.tatrman.docwh.pipeline.v1.ListRunsRequest
import org.tatrman.docwh.pipeline.v1.PipelineServiceGrpc
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.docwh.store.v1.Annotation
import org.tatrman.docwh.store.v1.Span
import java.security.MessageDigest
import java.util.HexFormat

/**
 * `RegisterAsset` v2: document identity, idempotency, version conflicts, the content and bundle rules;
 * the same handler behind gRPC and the REST mirror (`POST /v1/assets`, multipart); T8 — `GetPlan`, `ListRuns`,
 * `GetRun` served from the processing state.
 */
class RegisterAssetSpec :
    StringSpec({
        fun refused(
            h: Harness,
            req: RegisterAssetRequest,
        ): AssetRefusedException = shouldThrow { h.register(req) }

        "document_id and version are required; the feed must be a feed of the loaded pack; one mart" {
            val h = Harness()
            refused(
                h,
                Registrations.of("sheet-001.en") { document = document.toBuilder().clearVersion().build() },
            ).slug shouldBe
                "asset/document-required"
            refused(h, Registrations.of("sheet-001.en") { clearDocument() }).slug shouldBe "asset/document-required"
            refused(
                h,
                Registrations.of("sheet-001.en") { document = document.toBuilder().setFeed("mini-nope").build() },
            ).let {
                it.slug shouldBe "asset/unknown-feed"
                it.message!! shouldContain "mini-rag"
            }
            refused(
                h,
                Registrations.of("sheet-001.en") {
                    document =
                        document.toBuilder().setContext(document.context.toBuilder().addMarts("other")).build()
                },
            ).slug shouldBe
                "asset/marts"
            h.catalog.list() shouldHaveSize 0
            h.stage.objects.size shouldBe 0
        }

        "the same version with the same bytes is the same Asset: idempotent, one plan" {
            val h = Harness()
            val first = h.register(Registrations.of("sheet-001.en"))
            val again = h.register(Registrations.of("sheet-001.en"))
            again.id shouldBe first.id
            again.planId shouldBe first.planId
            // Rule 6: the second answer says it is the existing asset
            first.messagesList shouldBe emptyList()
            again.messagesList.map { it.code } shouldBe listOf("asset/existing")
            first.planId shouldStartWith "p-"
            h.catalog.list() shouldHaveSize 1
            h.queued("split") shouldHaveSize 1 // the second registration dispatched nothing
            h.queued("split").single().priority shouldBe "hi" // registration traffic rides the hi lane
            first.document.documentId shouldBe "sheet:HL-1001:en"
        }

        "while the warehouse lacks the pack's types, a feed producing them answers asset/registry-pending" {
            val h = Harness(registryReady = { false })
            val review = h.register(Registrations.of("review-001.en"))
            review.messagesList.single().let {
                it.code shouldBe "asset/registry-pending"
                it.severity shouldBe org.tatrman.common.v1.Severity.WARNING
                it.humanMessage shouldContain "normalize-review"
            }
            // mini-rag produces no pack type: nothing is held, nothing to say
            h.register(Registrations.of("sheet-001.en")).messagesList shouldBe emptyList()
        }

        "other bytes for the same version are a conflict; a new version is a new asset and plan, the old untouched" {
            val h = Harness()
            val v1 = h.register(Registrations.of("sheet-001.en"))
            refused(
                h,
                Registrations.of("sheet-001.en") { content = ByteString.copyFromUtf8("<html>changed</html>") },
            ).let {
                it.slug shouldBe "asset/version-conflict"
                it.status shouldBe Status.Code.ALREADY_EXISTS
            }
            val v2 =
                h.register(
                    Registrations.of("sheet-001.en") {
                        content = ByteString.copyFromUtf8("<html><body><h1>T</h1><p>changed</p></body></html>")
                        document = document.toBuilder().setVersion("2").build()
                    },
                )
            v2.id shouldNotBe v1.id
            v2.planId shouldNotBe v1.planId
            h.plan(v1.planId).version shouldBe "1"
            h.catalog.list() shouldHaveSize 2
        }

        val reviewText = "Portable fixture."
        val reviewJson = """{"body":"$reviewText"}"""
        val factStart = reviewJson.indexOf(reviewText)
        val frozenRequest =
            RegisterAssetRequest
                .newBuilder()
                .setDocument(
                    SourceDocument
                        .newBuilder()
                        .setDocumentId("synthetic:review")
                        .setVersion("1")
                        .setStatus("final")
                        .setSubjectId("synthetic-subject")
                        .setFeed("mini-extract")
                        .setMimeType("application/json")
                        .setOriginalName("synthetic-review.json")
                        .setLang("en")
                        .setContext(
                            Context.newBuilder().setLegalEntity("synthetic-entity").addMarts("hartland-public"),
                        ),
                ).setContent(ByteString.copyFromUtf8(reviewJson))
                .addInitialBundle(
                    Annotation
                        .newBuilder()
                        .setType("Import.review")
                        .setProducer("import:json-reviews@1")
                        .setPayloadJson("""{"rating":4}""")
                        .addSpans(
                            Span
                                .newBuilder()
                                .setUnitId(-1)
                                .setStart(factStart)
                                .setEnd(factStart + reviewText.length),
                        ),
                ).build()
        val frozenPack by lazy {
            val feed = frozenRequest.document.feed
            val graph = TestPack.pack.feeds.getValue(feed)
            val families = graph.processors.joinToString { it.family }
            val root =
                TestPack.withFile(
                    "pack.yaml",
                    """
                    name: portable-frozen
                    version: 1
                    frozen_registration: true
                    feeds:
                      $feed: [$families]
                    """.trimIndent(),
                )
            root.resolve("frozen-registration.json").toFile().writeText(JsonFormat.printer().print(frozenRequest))
            PackLoader.load(root).also { it.frozenRegistration shouldBe frozenRequest }
        }

        "the exact frozen registration stores its bytes and fact and queues one split" {
            val h = Harness(frozenPack)
            val asset = h.register(frozenRequest)
            val document = frozenRequest.document
            val bytes = frozenRequest.content.toByteArray()
            asset.document shouldBe document
            h.catalog.list() shouldHaveSize 1
            h.stage.objects.size shouldBe 1
            h.stage.get(asset.assetRef).toList() shouldBe bytes.toList()
            val recorded = h.catalog.document(document.documentId, document.version)!!
            recorded.document shouldBe document
            recorded.initialBundle shouldBe frozenRequest.initialBundleList
            recorded.contentSha256 shouldBe HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            h.state.tx { documents().single().planId } shouldBe asset.planId
            h.plan(asset.planId).feed shouldBe document.feed
            h.queued("split").single().planId shouldBe asset.planId
        }

        "changed bytes, subject or fact are refused before staging a frozen registration" {
            val variants =
                mapOf(
                    "content" to
                        frozenRequest
                            .toBuilder()
                            .setContent(ByteString.copyFromUtf8("""{"body":"Alternate fixture."}"""))
                            .build(),
                    "subject" to
                        frozenRequest
                            .toBuilder()
                            .apply { documentBuilder.setSubjectId("different-subject") }
                            .build(),
                    "fact" to
                        frozenRequest
                            .toBuilder()
                            .apply { getInitialBundleBuilder(0).setPayloadJson("""{"rating":5}""") }
                            .build(),
                )
            for ((field, request) in variants) {
                withClue(field) {
                    val h = Harness(frozenPack)
                    val error = refused(h, request)
                    error.slug shouldBe "asset/frozen-registration"
                    error.status shouldBe Status.Code.INVALID_ARGUMENT
                    h.stage.objects.size shouldBe 0
                    h.catalog.list() shouldHaveSize 0
                    h.state.tx { documents() } shouldHaveSize 0
                    val document = request.document
                    val planId = Planner.documentPlanId(document.documentId, document.version, Planner.LIVE_GENERATION)
                    h.state.tx { plan(planId) } shouldBe null
                    h.queued("split") shouldHaveSize 0
                }
            }
        }

        "content XOR content_ref; a content_ref must be a staged key" {
            val h = Harness()
            refused(h, Registrations.of("sheet-001.en") { clearContent() }).slug shouldBe "asset/content"
            refused(h, Registrations.of("sheet-001.en") { contentRef = "mini-rag/x" }).slug shouldBe "asset/content"
            refused(
                h,
                Registrations.of("sheet-001.en") { clearContent().contentRef = "mini-rag/missing" },
            ).slug shouldBe
                "asset/content-ref-missing"
            val bytes = Registrations.of("sheet-001.en").content.toByteArray()
            val ref = h.stage.put("mini-rag", "pre", "sheet.html", "text/html", bytes)
            val asset = h.register(Registrations.of("sheet-001.en") { clearContent().contentRef = ref })
            asset.assetRef shouldBe ref
        }

        "the initial bundle: import:<connector>@<version>, an Import.* or Section type, raw spans" {
            val h = Harness()

            fun bundle(a: Annotation.Builder.() -> Unit) =
                Registrations.of("review-001.en") {
                    clearInitialBundle()
                    addInitialBundle(
                        Annotation
                            .newBuilder()
                            .setType("Import.review")
                            .setProducer("import:json-reviews@1")
                            .setPayloadJson("{}")
                            .addSpans(
                                Span
                                    .newBuilder()
                                    .setUnitId(-1)
                                    .setStart(0)
                                    .setEnd(4),
                            ).apply(a),
                    )
                }
            refused(h, bundle { producer = "json-reviews" }).slug shouldBe "asset/bundle-invalid"
            refused(h, bundle { type = "Mention" }).slug shouldBe "asset/bundle-invalid"
            refused(h, bundle { type = "Nope.thing" }).slug shouldBe "asset/bundle-invalid"
            refused(
                h,
                bundle {
                    setSpans(
                        0,
                        Span
                            .newBuilder()
                            .setUnitId(7)
                            .setStart(0)
                            .setEnd(4),
                    )
                },
            ).slug shouldBe
                "asset/bundle-invalid"
            refused(
                h,
                bundle {
                    setSpans(
                        0,
                        Span
                            .newBuilder()
                            .setUnitId(-1)
                            .setStart(4)
                            .setEnd(4),
                    )
                },
            ).slug shouldBe
                "asset/bundle-invalid"
            h.register(bundle { type = "Section" }).planId shouldStartWith "p-"
        }

        "no pack, no pipeline DB, a feed this release cannot plan: refused before anything is staged" {
            val h = Harness()
            val req = Registrations.of("sheet-001.en")
            shouldThrow<AssetRefusedException> {
                RegisterAssetService(PackState.None, h.catalog, h.stage, h.state, h.planner, h.dispatcher).register(req)
            }.slug shouldBe
                "asset/no-pack"
            shouldThrow<AssetRefusedException> {
                RegisterAssetService(
                    PackState.Loaded(TestPack.pack),
                    h.catalog,
                    h.stage,
                    null,
                    null,
                    null,
                ).register(req)
            }.slug shouldBe "asset/no-pipeline-db"
            val chunkUnit =
                PackLoader.load(
                    TestPack.with("processors/lemmatize.yaml") {
                        it.replace("unit: section", "unit: chunk")
                    },
                )
            val c = Harness(chunkUnit)
            shouldThrow<AssetRefusedException> { c.register(req) }.slug shouldBe "plan/unplannable"
            h.stage.objects.size + c.stage.objects.size shouldBe 0
        }

        "gRPC: RegisterAsset, then GetPlan (by id and by document + version), ListRuns and GetRun" {
            val h = Harness()
            val name = InProcessServerBuilder.generateName()
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .addService(
                        PipelineServiceImpl(h.operations),
                    ).build()
                    .start()
            val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
            val stub = PipelineServiceGrpc.newBlockingStub(channel)
            val asset = stub.registerAsset(Registrations.of("sheet-001.en"))
            h.drainHosted()
            val plan = stub.getPlan(GetPlanRequest.newBuilder().setPlanId(asset.planId).build())
            plan.status shouldBe PlanStatus.PLAN_RUNNING
            plan.registryVersion shouldBe h.pack.registry.version
            plan.stepsList.first().family shouldBe "split" // graph order
            plan.stepsList.first().state shouldBe StepState.STEP_DONE
            plan.stepsList.count { it.family == "chunk-recursive" } shouldBe 8 // sheet-001's sections
            stub
                .getPlan(
                    GetPlanRequest
                        .newBuilder()
                        .setDocumentId("sheet:HL-1001:en")
                        .setVersion("1")
                        .build(),
                ).planId shouldBe
                asset.planId
            val runs =
                stub.listRuns(
                    ListRunsRequest
                        .newBuilder()
                        .setDocumentId("sheet:HL-1001:en")
                        .setPageSize(5)
                        .build(),
                )
            runs.runsList shouldHaveSize 5
            runs.nextPageToken shouldNotBe ""
            val rest =
                stub.listRuns(
                    ListRunsRequest
                        .newBuilder()
                        .setDocumentId(
                            "sheet:HL-1001:en",
                        ).setPageToken(runs.nextPageToken)
                        .setPageSize(100)
                        .build(),
                )
            (runs.runsCount + rest.runsCount) shouldBe 1 + 8 * 3 // split + the three section families dispatched
            val split =
                stub.getRun(
                    GetRunRequest
                        .newBuilder()
                        .setRunId(
                            "${Planner.stepId(asset.planId, "split", StepRow.DOCUMENT)}/1",
                        ).build(),
                )
            split.status.name shouldBe "SUCCEEDED"
            split.worker shouldBe "pipeline"
            shouldThrow<StatusRuntimeException> {
                stub.getRun(GetRunRequest.newBuilder().setRunId("nope/1").build())
            }.status.code shouldBe
                Status.Code.NOT_FOUND
            shouldThrow<StatusRuntimeException> {
                stub.registerAsset(
                    Registrations.of("sheet-001.en") {
                        document =
                            document.toBuilder().setFeed("x").build()
                    },
                )
            }.status.let {
                it.code shouldBe Status.Code.INVALID_ARGUMENT
                it.description!! shouldStartWith "asset/unknown-feed"
            }
            channel.shutdownNow()
            server.shutdownNow()
        }

        "REST POST /v1/assets: the registration JSON part + the content part → 201 Asset; a refusal → its slug" {
            val h = Harness()
            val req = Registrations.of("review-001.en")
            val documentPart = JsonFormat.printer().print(req.toBuilder().clearContent().build())
            testApplication {
                application {
                    module(
                        PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
                        PackState.Loaded(h.pack),
                        operations = h.operations,
                        auth = OperatorAuth("svc-token", BearerAuthenticator(verifySignature = false), h.store),
                    )
                }
                // a write of the operator surface — no bearer is a 401
                client
                    .submitFormWithBinaryData(
                        "/v1/assets",
                        formData { append("document", documentPart) },
                    ).status shouldBe
                    HttpStatusCode.Unauthorized
                val ok =
                    client.submitFormWithBinaryData(
                        "/v1/assets",
                        formData {
                            append("document", documentPart)
                            append(
                                "content",
                                req.content.toByteArray(),
                                Headers.build {
                                    append(
                                        HttpHeaders.ContentDisposition,
                                        "filename=\"review-001.en.json\"",
                                    )
                                },
                            )
                        },
                    ) { header(HttpHeaders.Authorization, "Bearer svc-token") }
                ok.status shouldBe HttpStatusCode.Created
                val asset = Asset.newBuilder().also { JsonFormat.parser().merge(ok.bodyAsText(), it) }.build()
                asset.document.subjectId shouldBe "HL-1001"
                h.catalog.document(asset.document.documentId, "1")!!.initialBundle shouldHaveSize 2
                val bad =
                    client.submitFormWithBinaryData("/v1/assets", formData { append("content", "x") }) {
                        header(HttpHeaders.Authorization, "Bearer svc-token")
                    }
                bad.status shouldBe HttpStatusCode.BadRequest
                bad.bodyAsText() shouldContain "asset/document-required"
            }
        }
    })
