// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.tools

import com.google.protobuf.kotlin.toByteString
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.metadata.grpc.MetadataServiceImpl
import org.tatrman.metadata.grpc.PackageIndex
import org.tatrman.query.mcp.mcp.ToolRegistry
import org.tatrman.query.mcp.mcp.installQueryMcp
import org.tatrman.query.mcp.upstream.GrpcMetadataClient
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.model.ModelVersion
import org.tatrman.ttr.metadata.registry.MetadataRegistry
import shared.ktor.mcp.McpKtorConfig
import shared.ktor.mcp.installMcpKtorBase
import shared.ktor.mcp.installMcpRequestHeaders
import shared.logging.OtelContextServerInterceptor
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.grpc.QueryServiceImpl
import org.tatrman.query.mcp.QueryMcpConfig
import org.tatrman.mcp.identity.IdentitySource
import org.tatrman.mcp.identity.UserIdentity
import org.tatrman.query.mcp.mcp.InstrumentedTool
import org.tatrman.query.mcp.upstream.MetadataServiceClient
import org.tatrman.query.mcp.upstream.QueryRunnerClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import shared.formatter.core.ColumnDecoration
import java.io.ByteArrayOutputStream
import java.nio.channels.Channels
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fork Stage 4.1 T3 — observability. Proves the `run_query` chain emits **one
 * trace with properly-nested spans** in-process: query-mcp's tool boundary is
 * the root, Query's orchestration spans nest under it, and each downstream
 * stage (Translate parse/detect, Validate validate, Dispatch dispatch) is a child of
 * `query.run`.
 *
 * Both the query-mcp [InstrumentedTool] root span and the in-process
 * [QueryServiceImpl] orchestration spans export to the **same** SDK (an
 * in-memory exporter), so the in-process seam is captured end-to-end. Across
 * pods the same nesting is delivered by gRPC auto-instrumentation, verified in
 * the separate integration-test suite (planning-conventions §4).
 */
class RunQueryTracingComponentSpec :
    StringSpec({

        val cfg =
            QueryMcpConfig(
                serverPort = 7307,
                mcpTransport = "streamable-http",
                mcpPath = "/mcp",
                upstream =
                    QueryMcpConfig.Upstream(
                        queryRunner = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                        translator = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                        validator = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                        metadata = QueryMcpConfig.GrpcEndpoint("h", 1, 30),
                    ),
                limits =
                    QueryMcpConfig.Limits(
                        rowLimitDefault = 500,
                        rowLimitMax = 5000,
                        requestTimeoutSeconds = 120,
                        maxMessageBytes = 32 * 1024 * 1024,
                    ),
                security = QueryMcpConfig.Security(requireIdentity = true),
                toolTimeoutsMs = mapOf("query" to 120_000L, "compile" to 60_000L),
            )
        val fakeMetadata =
            object : MetadataServiceClient {
                override suspend fun attributeDecorationsByLocalName(): Map<String, ColumnDecoration> = emptyMap()
            }

        fun arrowIdColumn(values: LongArray): ByteArray {
            val field = Field("id", FieldType.notNullable(ArrowType.Int(64, true)), null)
            val out = ByteArrayOutputStream()
            RootAllocator(Long.MAX_VALUE).use { alloc ->
                VectorSchemaRoot.create(Schema(listOf(field)), alloc).use { root ->
                    val vec = root.getVector("id") as BigIntVector
                    vec.allocateNew(values.size)
                    values.forEachIndexed { i, v -> vec.set(i, v) }
                    root.setRowCount(values.size)
                    ArrowStreamWriter(root, null, Channels.newChannel(out)).use { w ->
                        w.start()
                        w.writeBatch()
                        w.end()
                    }
                }
            }
            return out.toByteArray()
        }

        fun dbPlan(): PlanNode =
            PlanNode
                .newBuilder()
                .setTableScan(
                    TableScanNode.newBuilder().setTable(
                        QualifiedName
                            .newBuilder()
                            .setSchemaCode(SchemaCode.DB)
                            .setNamespace("dbo")
                            .setName("customers"),
                    ),
                ).build()

        fun query(sdk: OpenTelemetrySdk): QueryServiceImpl {
            val detect =
                TranslatorDetectClient {
                    org.tatrman.translate.v1.DetectSchemaResponse
                        .newBuilder()
                        .setDecision(org.tatrman.translate.v1.SchemaDecision.CONFIRMED)
                        .setEffectiveSchema(SchemaCode.DB)
                        .build()
                }
            val parse =
                TranslatorClient { req ->
                    org.tatrman.translate.v1.ParseResponse
                        .newBuilder()
                        .setPlan(dbPlan())
                        .setContext(req.context)
                        .build()
                }
            val translate =
                TranslatorTranslateClient { req ->
                    org.tatrman.translate.v1.TranslateResponse
                        .newBuilder()
                        .setOutput("SELECT id FROM customers")
                        .setContext(req.context)
                        .build()
                }
            val validate =
                ValidatorClient { req ->
                    org.tatrman.validate.v1.ValidateResponse
                        .newBuilder()
                        .setPlan(req.plan)
                        .setContext(req.context)
                        .build()
                }
            val dispatch =
                DispatcherClient { _ ->
                    flowOf(
                        ResultBatch
                            .newBuilder()
                            .setIsFirst(true)
                            .setIsLast(true)
                            .setArrowIpc(arrowIdColumn(longArrayOf(1, 2)).toByteString())
                            .setContext(PipelineContext.getDefaultInstance())
                            .build(),
                    )
                }
            return QueryServiceImpl(
                parse,
                detect,
                translate,
                validate,
                dispatch,
                CompiledPlanCache(100, java.time.Duration.ofMinutes(60)),
                RetryPolicy(maxAttempts = 2, initialBackoffMillis = 1, multiplier = 1.0, jitterPercent = 0),
                sdk,
            )
        }

        fun runnerOver(query: QueryServiceImpl): QueryRunnerClient =
            object : QueryRunnerClient {
                override fun run(request: RunRequest): Flow<ResultBatch> = query.run(request)

                override suspend fun compile(request: RunRequest): CompileResponse = query.compile(request)
            }

        fun callToolRequest(args: Map<String, String>): CallToolRequest =
            CallToolRequest(
                params =
                    CallToolRequestParams(
                        name = "query",
                        arguments =
                            buildJsonObject {
                                args.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
                            },
                    ),
            )

        "run_query emits one trace nesting mcp.tool.query → query.run → parse/detect/validate/dispatch" {
            val exporter = InMemorySpanExporter.create()
            val sdk =
                OpenTelemetrySdk
                    .builder()
                    .setTracerProvider(
                        SdkTracerProvider
                            .builder()
                            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                            .build(),
                    ).build()

            runBlocking {
                // The tool is wrapped in InstrumentedTool exactly as in production wiring,
                // sharing the SDK with the in-process Query.
                val tool =
                    InstrumentedTool(
                        QueryTool(cfg, runnerOver(query(sdk)), fakeMetadata),
                        AtomicInteger(0),
                        SimpleMeterRegistry(),
                        sdk,
                    )
                val identity = UserIdentity(id = "alice", roles = setOf("analyst"), source = IdentitySource.TOKEN)

                val res =
                    tool.execute(
                        callToolRequest(mapOf("source" to "SELECT id FROM customers", "source_language" to "sql")),
                        identity = identity,
                    )
                res.isError shouldBe false
            }

            val spans = exporter.finishedSpanItems.associateBy { it.name }
            val root = spans.getValue("mcp.tool.query")
            val queryRun = spans.getValue("query.run")

            // Single trace across the whole in-process chain.
            exporter.finishedSpanItems.map { it.traceId }.toSet() shouldBe setOf(root.traceId)

            // Root is the tool boundary; query.run nests under it.
            root.parentSpanContext.isValid shouldBe false
            queryRun.parentSpanId shouldBe root.spanId

            // The orchestration stages are children of query.run.
            val stages = listOf("query.detect_schema", "query.parse", "query.validate", "query.dispatch")
            spans.keys shouldContainAll stages
            stages.forEach { name ->
                spans.getValue(name).parentSpanId shouldBe queryRun.spanId
            }
        }
        "HTTP tool calls parent successful Metadata GetSnapshot spans on distinct traces" {
            val exporter = InMemorySpanExporter.create()
            val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
            val sdk =
                OpenTelemetrySdk
                    .builder()
                    .setTracerProvider(provider)
                    .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                    .build()
            val model =
                Model(
                    descriptor = ModelDescriptor(id = "trace-fixture", name = "Trace fixture"),
                    version = ModelVersion(value = "v1", swappedAt = Instant.EPOCH),
                    schemas = emptyMap(),
                    mappings = emptyList(),
                    queries = emptyMap(),
                )
            val registry = MetadataRegistry().apply { swap(model, ModelGraph.build(model)) }
            val metadataServer =
                NettyServerBuilder
                    .forAddress(InetSocketAddress("127.0.0.1", 0))
                    .addService(
                        MetadataServiceImpl(
                            registry,
                            tracer = sdk.getTracer("metadata-fixture"),
                            packageIndex = PackageIndex(),
                        ),
                    ).intercept(OtelContextServerInterceptor(sdk))
                    .build()
                    .start()
            val endpoint = QueryMcpConfig.GrpcEndpoint("127.0.0.1", metadataServer.port, 10)
            val requestConfig = cfg.copy(security = QueryMcpConfig.Security(requireIdentity = false))
            val traceIds = listOf("1".repeat(32), "2".repeat(32))
            val parentId = "3".repeat(16)
            val metrics = SimpleMeterRegistry()
            try {
                GrpcMetadataClient(
                    endpoint,
                    cfg.limits.maxMessageBytes,
                    cacheTtl = Duration.ZERO,
                    openTelemetry = sdk,
                ).use { metadata ->
                    val tool =
                        InstrumentedTool(
                            QueryTool(requestConfig, runnerOver(query(sdk)), metadata),
                            AtomicInteger(0),
                            metrics,
                            sdk,
                        )
                    val mcpServer =
                        embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                            installMcpRequestHeaders()
                            installMcpKtorBase(McpKtorConfig(serviceName = "query-mcp-fixture", serverPort = 0), sdk)
                            installQueryMcp(requestConfig, ToolRegistry(listOf(tool)))
                        }.start(wait = false)
                    try {
                        val port =
                            mcpServer.engine
                                .resolvedConnectors()
                                .single()
                                .port
                        val url = "http://127.0.0.1:$port/mcp"
                        HttpClient(ClientCIO).use { client ->
                            val initialized =
                                client.post(url) {
                                    header("Accept", "application/json, text/event-stream")
                                    contentType(ContentType.Application.Json)
                                    setBody(
                                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"fixture","version":"0"}}}""",
                                    )
                                }
                            initialized.status shouldBe HttpStatusCode.OK
                            val sessionId = requireNotNull(initialized.headers["Mcp-Session-Id"])
                            coroutineScope {
                                traceIds
                                    .mapIndexed { index, traceId ->
                                        async {
                                            val response =
                                                client.post(url) {
                                                    header("Accept", "application/json, text/event-stream")
                                                    header("Mcp-Session-Id", sessionId)
                                                    header("traceparent", "00-$traceId-$parentId-01")
                                                    contentType(ContentType.Application.Json)
                                                    setBody(
                                                        """
                                                        {"jsonrpc":"2.0","id":${index + 2},"method":"tools/call",
                                                         "params":{"name":"query","arguments":{"source":"SELECT id FROM customers","source_language":"sql"}}}
                                                        """.trimIndent(),
                                                    )
                                                }
                                            response.status shouldBe HttpStatusCode.OK
                                            val result =
                                                Json
                                                    .parseToJsonElement(
                                                        response.bodyAsText(),
                                                    ).jsonObject
                                                    .getValue("result")
                                                    .jsonObject
                                            result
                                                .getValue(
                                                    "structuredContent",
                                                ).jsonObject
                                                .getValue("rowCount")
                                                .jsonPrimitive.content shouldBe
                                                "2"
                                        }
                                    }.forEach { it.await() }
                            }
                        }
                    } finally {
                        mcpServer.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
                    }
                }
                val allSpans = exporter.finishedSpanItems
                val snapshots = allSpans.filter { it.name == "metadata.get_snapshot" && it.kind == SpanKind.SERVER }
                snapshots.map { it.traceId }.toSet() shouldBe traceIds.toSet()
                for (traceId in traceIds) {
                    val spans = allSpans.filter { it.traceId == traceId }
                    val snapshot = snapshots.single { it.traceId == traceId }
                    val tool = spans.single { it.name == "mcp.tool.query" }
                    val http = spans.single { it.spanId == tool.parentSpanId }
                    http.kind shouldBe SpanKind.SERVER
                    http.parentSpanId shouldBe parentId
                    snapshot.parentSpanId shouldBe tool.spanId
                    snapshot.status.statusCode shouldBe StatusCode.UNSET
                }
            } finally {
                metadataServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
                metrics.close()
                sdk.close()
            }
        }
    })
