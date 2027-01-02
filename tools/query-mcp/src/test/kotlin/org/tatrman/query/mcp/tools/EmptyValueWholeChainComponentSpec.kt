// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.tools

import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.tatrman.dispatch.client.WorkerClient
import org.tatrman.dispatch.grpc.DispatchServiceImpl
import org.tatrman.dispatch.registry.WorkerEntry
import org.tatrman.dispatch.registry.WorkerRegistry
import org.tatrman.dispatch.sticky.StickyRegistry
import org.tatrman.dispatch.v1.WorkerHealthStatus
import org.tatrman.dispatch.world.WorldConfig
import org.tatrman.mcp.identity.IdentitySource
import org.tatrman.mcp.identity.UserIdentity
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.grpc.QueryServiceImpl
import org.tatrman.query.mcp.QueryMcpConfig
import org.tatrman.query.mcp.upstream.MetadataServiceClient
import org.tatrman.query.mcp.upstream.QueryRunnerClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.testkit.containers.Containers
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.worker.postgres.connection.ConnectionConfig
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.postgres.pipeline.ExecutePipeline
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.GetCapabilitiesResponse
import org.tatrman.worker.v1.ResultBatch
import shared.formatter.core.ColumnDecoration
import java.sql.DriverManager
import java.time.Duration
import org.tatrman.worker.postgres.client.TranslatorClient as WorkersTranslate

/**
 * An empty value from the tool `query` to the rows. The tool, `query`, `translate`, `dispatch` and the worker are real,
 * and so is the PostgreSQL: it decides by the type of an empty value whether the value can stand beside a column.
 */
@Tags("component")
class EmptyValueWholeChainComponentSpec :
    StringSpec({
        val pg = Containers.postgres()
        lateinit var pool: ConnectionPoolManager
        lateinit var tool: QueryTool

        beforeSpec {
            pg.start()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use {
                    it.execute("CREATE TABLE line (${columns.entries.joinToString { (name, type) -> "$name $type" }})")
                    it.execute(
                        "INSERT INTO line VALUES (1, 3, $LONG, 1.5, 'a', true, '2026-09-18'), " +
                            "(2, 7, 0.1, 2.5, 'b', false, '2026-12-01')",
                    )
                }
            }
            val shop = ConnectionConfig("shop", pg.jdbcUrl, pg.username, pg.password, pg.databaseName)
            pool = ConnectionPoolManager(mapOf("shop" to shop))
            tool = toolOver(pool)
        }
        afterSpec {
            pool.close()
            pg.stop()
        }

        /** The last column of the rows, or what the tool says went wrong. */
        suspend fun ask(
            sql: String,
            p: JsonElement,
        ): List<String> {
            val arguments =
                buildJsonObject {
                    put("source", JsonPrimitive(sql))
                    put("source_language", JsonPrimitive("sql"))
                    put("source_schema", JsonPrimitive("db"))
                    put("format", JsonPrimitive("csv"))
                    put("parameters", JsonObject(mapOf("p" to p)))
                }
            val result =
                tool.execute(
                    CallToolRequest(CallToolRequestParams(name = "query", arguments = arguments)),
                    identity = UserIdentity(id = "ann", roles = setOf("analyst"), source = IdentitySource.TOKEN),
                )
            val text = (result.content.single() as TextContent).text
            if (result.isError == true) return listOf("ERROR", "${result.structuredContent ?: text}")
            return text
                .trim()
                .lines()
                .drop(1)
                .map { it.substringAfterLast(',') }
        }

        mapOf(
            "qty" to ("int" to JsonPrimitive(7)),
            "amount" to ("decimal" to JsonPrimitive(0.1)),
            "price" to ("float" to JsonPrimitive(2.5)),
            "name" to ("varchar" to JsonPrimitive("b")),
            "ok" to ("bool" to JsonPrimitive(false)),
        ).forEach { (column, typed) ->
            val (type, value) = typed
            "a filter on $column that is left empty gives every row, and one with a value its own" {
                val filter = "SELECT id FROM line WHERE {p} IS NULL OR $column = {p} ORDER BY id"
                for (empty in listOf(JsonNull, declared("", JsonNull), declared(type, JsonNull))) {
                    withClue("$empty") {
                        ask(filter, empty) shouldBe listOf("1", "2")
                        ask("SELECT id FROM line WHERE $column = {p} ORDER BY id", empty) shouldBe emptyList()
                    }
                }
                for (given in listOf(value, declared(type, value))) {
                    withClue("$given") { ask(filter, given) shouldBe listOf("2") }
                }
            }
        }

        "a date that is left empty needs its type in an optional filter; with it, every row comes" {
            val filter = "SELECT id FROM line WHERE {p} IS NULL OR sold_on = {p} ORDER BY id"
            val day = JsonPrimitive("2026-12-01")
            ask(filter, declared("date", JsonNull)) shouldBe listOf("1", "2")
            ask(filter, declared("date", day)) shouldBe listOf("2")
            ask(filter, day) shouldBe listOf("2")
            ask("SELECT id FROM line WHERE sold_on = {p} ORDER BY id", JsonNull) shouldBe emptyList()
            // The plan names no type at the check, and PostgreSQL cannot tell one there.
            ask(filter, JsonNull).first() shouldBe "ERROR"
        }

        fun choice(column: String) =
            "SELECT id, CASE WHEN {p} IS NOT NULL THEN {p} ELSE $column END AS r FROM line ORDER BY id"

        "an empty value in a choice gives the column as it is, and cuts no digit of an exact number" {
            ask(choice("amount"), JsonNull) shouldBe listOf(LONG, "0.1000")
            ask(choice("price"), JsonNull) shouldBe listOf("1.5", "2.5")
            ask(choice("qty"), JsonNull) shouldBe listOf("3", "7")
            ask(choice("ok"), JsonNull) shouldBe listOf("true", "false")
            ask("SELECT id, NULLIF(ok, {p}) AS r FROM line ORDER BY id", JsonNull) shouldBe listOf("true", "false")
        }

        "COALESCE with an empty value gives the column; nothing in it names a type, so the caller declares it" {
            fun first(column: String) = "SELECT id, COALESCE({p}, $column) AS r FROM line ORDER BY id"
            ask(first("amount"), declared("decimal", JsonNull)) shouldBe listOf(LONG, "0.1000")
            ask(first("qty"), declared("int", JsonNull)) shouldBe listOf("3", "7")
            ask(first("price"), declared("float", JsonNull)) shouldBe listOf("1.5", "2.5")
            // Without a type they come as texts.
            ask(first("amount"), JsonNull) shouldBe listOf(LONG, "0.1000")
            ask(first("qty"), JsonNull) shouldBe listOf("3", "7")
            ask(first("sold_on"), JsonNull) shouldBe listOf("2026-09-18", "2026-12-01")
        }

        "one value beside two types has none: the caller declares it, and decimal stands beside all numbers" {
            fun both(column: String) = "SELECT id FROM line WHERE {p} IS NULL OR qty = {p} OR $column = {p} ORDER BY id"
            for (column in listOf("amount", "price")) {
                withClue(column) {
                    ask(both(column), JsonNull).first() shouldBe "ERROR"
                    ask(both(column), declared("decimal", JsonNull)) shouldBe listOf("1", "2")
                }
            }
        }

        "a choice between a whole number and 4.7 keeps the 4.7" {
            val sql = "SELECT id, CASE WHEN qty > {p} THEN qty ELSE 4.7 END AS r FROM line ORDER BY id"
            ask(sql, JsonPrimitive(5)).map { it.toBigDecimal().stripTrailingZeros().toPlainString() } shouldBe
                listOf("4.7", "7")
        }
    })

/** More digits than a `double` holds. */
private const val LONG = "12345678901234567890.1234"

private val columns =
    mapOf(
        "id" to "int",
        "qty" to "int",
        "amount" to "decimal(24,4)",
        "price" to "float",
        "name" to "varchar(20)",
        "ok" to "boolean",
        "sold_on" to "date",
    )

private fun declared(
    type: String,
    value: JsonElement,
) = JsonObject(mapOf("value" to value, "type" to JsonPrimitive(type)))

private val line: QualifiedName =
    QualifiedName
        .newBuilder()
        .setSchemaCode(SchemaCode.DB)
        .setNamespace("dbo")
        .setName("line")
        .build()

private val snapshot: GetSnapshotResponse =
    GetSnapshotResponse
        .newBuilder()
        .setEtag("e1")
        .setSnapshot(
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion("1"))
                .addObjects(
                    ObjectEntry
                        .newBuilder()
                        .setObjectDescriptor(
                            ObjectDescriptor
                                .newBuilder()
                                .setQualifiedName(line)
                                .setLocalName("line")
                                .setPackageName("shop"),
                        ).setTable(
                            DbTableDetail.newBuilder().setDbSchema("public").addAllColumns(
                                columns.map { (name, type) ->
                                    DbColumnSummary
                                        .newBuilder()
                                        .setName(name)
                                        .setDataType(type)
                                        .build()
                                },
                            ),
                        ),
                ),
        ).build()

private fun toolOver(pool: ConnectionPoolManager): QueryTool {
    val translate = TranslatorServiceImpl(MetadataServiceModelHandleProvider(getSnapshot = { snapshot }))
    val worker =
        ExecutePipeline(
            pool,
            object : WorkersTranslate {
                override suspend fun probe() = Unit

                override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                    translate.unparseFromRelNode(request)
            },
            ExecutePipeline.ExecutionLimits(100, 1_000, 30, 60, 1_048_576),
        )
    val capabilities = GetCapabilitiesResponse.newBuilder().addSupportedConnections("shop").build()
    val client =
        object : WorkerClient {
            override suspend fun getCapabilities() = capabilities

            override fun execute(request: ExecuteRequest) = worker.execute(request)

            override fun close() = Unit
        }
    val entry =
        WorkerEntry(
            endpoint = "worker:9000",
            roleHint = "postgres",
            client = client,
            capabilities = capabilities,
            health = WorkerHealthStatus.HEALTHY,
            lastPolled = null,
            consecutiveFailures = 0,
        )
    val dispatch =
        DispatchServiceImpl(
            WorkerRegistry().apply { seed(listOf(entry)) },
            StickyRegistry(),
            WorldConfig(defaultConnection = "shop", patterns = emptyList()),
        )
    val query =
        QueryServiceImpl(
            TranslatorClient { translate.parseToRelNode(it) },
            TranslatorDetectClient { translate.detectSourceSchema(it) },
            TranslatorTranslateClient { translate.translate(it) },
            ValidatorClient {
                ValidateResponse
                    .newBuilder()
                    .setPlan(it.plan)
                    .setContext(it.context)
                    .build()
            },
            DispatcherClient { dispatch.dispatch(it) },
            CompiledPlanCache(100, Duration.ofMinutes(1)),
            RetryPolicy(maxAttempts = 1),
        )
    val runner =
        object : QueryRunnerClient {
            override fun run(request: RunRequest): Flow<ResultBatch> = query.run(request)

            override suspend fun compile(request: RunRequest): CompileResponse = query.compile(request)
        }
    val metadata =
        object : MetadataServiceClient {
            override suspend fun attributeDecorationsByLocalName(): Map<String, ColumnDecoration> = emptyMap()
        }
    val nowhere = QueryMcpConfig.GrpcEndpoint("h", 1, 30)
    val config =
        QueryMcpConfig(
            serverPort = 7401,
            mcpTransport = "streamable-http",
            mcpPath = "/mcp",
            upstream = QueryMcpConfig.Upstream(nowhere, nowhere, nowhere, nowhere),
            limits = QueryMcpConfig.Limits(500, 5_000, 120, 32 * 1024 * 1024),
            security = QueryMcpConfig.Security(requireIdentity = false),
            toolTimeoutsMs = mapOf("query" to 120_000L),
        )
    return QueryTool(config, runner, metadata)
}
