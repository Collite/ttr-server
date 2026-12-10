// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import com.google.protobuf.ByteString
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.IntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.bundle.*
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.ledger.RunProtocol
import org.tatrman.automation.ledger.Runs
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ValuesNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language
import org.tatrman.worker.v1.ResultBatch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.sql.ResultSetMetaData
import java.sql.Types
import java.time.Clock
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val fixtureRoot = Path.of("src/componentTest/resources/foreign-v4")
private val bundlePath = Path.of("automation/inspect/inspect.bundle")
private val readingColumns = listOf("reading_id", "sampled", "expected").map { ManifestColumn(it, "int") }
private val readingRows = listOf(listOf(101L, 3L, 4L), listOf(202L, 1L, 4L))
private val scoreColumns = listOf(ManifestColumn("reading_id", "int"), ManifestColumn("ratio", "float"))
private val scoreRows = listOf(listOf(101L, 0.75), listOf(202L, null))

class ForeignDryRuntimeSpec :
    StringSpec({
        LedgerTestDb.ready()
        val realm = TestRealm()

        fun owner() = realm.person(username = "inspector", roles = listOf("sample-inspection"))
        beforeEach { LedgerTestDb.reset() }
        afterSpec { realm.close() }

        "approved served v4 pins its bytes, applies the caller grant, runs once and seals a dry close" {
            val root = tempdir().toPath()
            fixtureRoot.toFile().copyRecursively(root.toFile(), overwrite = true)
            val bundle = loadForeign(root)
            val bodyPath = root.resolve(bundlePath).resolve("islands/score.results.py")
            val body = bodyPath.readText()
            val f = DryForeignFixture(bundle, tempdir().toPath(), realm)
            f.approve()
            f.useRuntime(
                ForeignDryWorker { input, output, actualBody, bytes ->
                    input shouldBe "rows"
                    output shouldBe "results"
                    actualBody shouldBe body
                    RootAllocator().use { allocator ->
                        ArrowStreamReader(ByteArrayInputStream(bytes), allocator).use { reader ->
                            val fields = reader.vectorSchemaRoot.schema.fields
                            fields.map { it.name } shouldBe readingColumns.map { it.name }
                            fields.map { it.type } shouldBe List(3) { ArrowType.Int(64, true) }
                            fields.map { it.isNullable } shouldBe listOf(false, true, true)
                        }
                    }
                    ArrowTables.decode(listOf(bytes), readingColumns).rows.toSet() shouldBe readingRows.toSet()
                    ArrowTables.encode(Table(scoreColumns, scoreRows), setOf("reading_id"))
                },
            ) { runtime ->
                routeApi(runtime, realm) {
                    val token = owner()
                    val path = openForeign(token)
                    bodyPath.writeText("modified after open")
                    repeat(2) {
                        val (status, value) = postForeign("$path/evaluate", token)
                        withClue(value) { status shouldBe HttpStatusCode.OK }
                        value
                            .getValue("verdict")
                            .jsonObject
                            .getValue("routes")
                            .jsonObject.keys shouldBe
                            setOf("investigate", "accept")
                    }
                    val investigate = client.get("$path/routes/investigate") { bearerAuth(token) }.bodyAsText()
                    val accept = client.get("$path/routes/accept") { bearerAuth(token) }.bodyAsText()
                    Json.parseToJsonElement(investigate).jsonObject.getValue("rows").jsonArray.single().jsonObject.let {
                        it["reading_id"] shouldBe JsonPrimitive(101)
                        it["verdict_reason"] shouldBe JsonPrimitive("ratio 0.7500 exceeds limit")
                    }
                    Json.parseToJsonElement(accept).jsonObject.getValue("rows").jsonArray.single().jsonObject.let {
                        it["reading_id"] shouldBe JsonPrimitive(202)
                        it["verdict_reason"] shouldBe JsonPrimitive("within limit (ratio: )")
                    }
                    val (close, result) = postForeign("$path/close", token)
                    withClue(result) { close shouldBe HttpStatusCode.OK }
                    result["status"] shouldBe JsonPrimitive("closed")
                    result.getValue("batch").jsonObject["state"] shouldBe JsonPrimitive("preview")
                }
                transaction {
                    val protocol =
                        RunProtocol.selectAll().map {
                            it[RunProtocol.section] to
                                it[RunProtocol.payload].jsonObject
                        }
                    protocol.count { (_, payload) -> payload["sealed"] == JsonPrimitive(true) } shouldBe 1
                    val closed =
                        protocol
                            .single { (section, payload) ->
                                section == "writes" && payload["event"] == JsonPrimitive("closed")
                            }.second
                    closed["applied"] shouldBe JsonPrimitive(0)
                }
                f.reads.get() shouldBe 1
                f.calls.get() shouldBe 1
                f.writes.get() shouldBe 0
            }
        }

        "disabled, preview, altered bytes, labels and model evidence refuse load" {
            val authors = AuthorMap(emptyMap())
            shouldThrow<BundleInvalidException> { BundleLoader(authors).load(checkout(fixtureRoot), BundleKind.SERVED) }
            shouldThrow<BundleInvalidException> {
                BundleLoader(authors, foreignDryEnabled = true).load(checkout(fixtureRoot), BundleKind.PREVIEW)
            }
            val edits =
                listOf(
                    bundlePath.resolve("islands/score.results.py") to ("pl.col" to "changed"),
                    bundlePath.resolve("islands/outcome.investigate.sql") to ("> 0.6" to "> 0.7"),
                    bundlePath.resolve(
                        "manifest.json",
                    ) to ("ratio {ratio} exceeds limit" to "changed published reason"),
                    Path.of("model/sample/automation/sensor.ttrm") to ("unclassified" to "altered"),
                    Path.of("model/sample/worlds/local.ttrm") to
                        ("measurements { type: postgres" to "measurements { type: postgres, version: \"18\""),
                )
            for ((file, edit) in edits) {
                val root = tempdir().toPath()
                fixtureRoot.toFile().copyRecursively(root.toFile(), overwrite = true)
                val path = root.resolve(file)
                val before = path.readText()
                val after = before.replaceFirst(edit.first, edit.second)
                check(after != before)
                path.writeText(after)
                shouldThrow<BundleInvalidException> { loadForeign(root) }
            }
        }

        "ungranted, wet, stale and workerless opens leave no claim or dispatch" {
            val f = DryForeignFixture(loadForeign(fixtureRoot), tempdir().toPath(), realm)
            f.approve(stale = true)
            val never = ForeignDryWorker { _, _, _, _ -> error("foreclosed") }
            f.useRuntime(never) { runtime ->
                routeApi(runtime, realm) {
                    val (denied, _) = postForeign(OPEN, realm.person(roles = emptyList()), openBody())
                    denied shouldBe HttpStatusCode.Forbidden
                    val (wet, _) = postForeign(OPEN, owner(), openBody(false))
                    wet shouldBe HttpStatusCode.BadRequest
                    val (stale, value) = postForeign(OPEN, owner(), openBody())
                    stale shouldBe HttpStatusCode.Conflict
                    value.code() shouldBe "recipe-stale"
                }
            }
            f.approve()
            f.useRuntime(null) { runtime ->
                routeApi(runtime, realm) {
                    postForeign(OPEN, owner(), openBody()).first shouldBe HttpStatusCode.BadRequest
                }
            }
            transaction { Runs.selectAll().count() } shouldBe 0
            f.reads.get() shouldBe 0
            f.calls.get() shouldBe 0
            f.writes.get() shouldBe 0
        }

        "a PostgreSQL Int32 source fails before dispatch" {
            val f =
                DryForeignFixture(
                    loadForeign(fixtureRoot),
                    tempdir().toPath(),
                    realm,
                    sourceWidth = SourceWidth.INTEGER,
                )
            f.approve()
            f.useRuntime(ForeignDryWorker { _, _, _, _ -> error("foreclosed") }) { runtime ->
                routeApi(runtime, realm) {
                    val path = openForeign(owner())
                    val (status, result) = postForeign("$path/evaluate", owner())
                    withClue(result) { status shouldBe HttpStatusCode.BadGateway }
                    result.code() shouldBe "door-refused"
                }
            }
            f.reads.get() shouldBe 1
            f.calls.get() shouldBe 0
            f.writes.get() shouldBe 0
        }

        "a wrong worker frame and a key outside the candidate set never publish a decision" {
            val wrongWidth =
                ArrowTables.encode(
                    Table(
                        scoreColumns.map {
                            it.copy(type = "int")
                        },
                        listOf(listOf(101L, 1L)),
                    ),
                    setOf("reading_id"),
                )
            val foreignKey = ArrowTables.encode(Table(scoreColumns, listOf(listOf(303L, 0.75))), setOf("reading_id"))
            val missingKey = ArrowTables.encode(Table(scoreColumns, scoreRows.take(1)), setOf("reading_id"))
            val duplicateKey =
                ArrowTables.encode(
                    Table(scoreColumns, listOf(scoreRows[0], scoreRows[0])),
                    setOf("reading_id"),
                )
            val f = DryForeignFixture(loadForeign(fixtureRoot), tempdir().toPath(), realm)
            f.approve()
            for (bad in listOf(wrongWidth, foreignKey, missingKey, duplicateKey)) {
                f.useRuntime(ForeignDryWorker { _, _, _, _ -> bad }) { runtime ->
                    routeApi(runtime, realm) {
                        val path = openForeign(owner())
                        repeat(2) {
                            val (status, result) = postForeign("$path/evaluate", owner())
                            withClue(result) { status shouldBe HttpStatusCode.BadGateway }
                            result.code() shouldBe "door-refused"
                        }
                        postForeign("$path/close", owner()).first shouldBe HttpStatusCode.Conflict
                    }
                }
            }
            f.calls.get() shouldBe 4
            f.writes.get() shouldBe 0
        }

        "the run deadline cancels the fake worker and refuses close" {
            val f = DryForeignFixture(loadForeign(fixtureRoot), tempdir().toPath(), realm, budget = "4s")
            val cancelled = AtomicInteger()
            f.approve()
            f.useRuntime(
                ForeignDryWorker { _, _, _, _ ->
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.incrementAndGet()
                    }
                },
            ) { runtime ->
                routeApi(runtime, realm) {
                    val path = openForeign(owner())
                    val (status, result) = postForeign("$path/evaluate", owner())
                    withClue(result) { status shouldBe HttpStatusCode.GatewayTimeout }
                    result.code() shouldBe "budget"
                    postForeign("$path/close", owner()).first shouldBe HttpStatusCode.Conflict
                }
            }
            f.calls.get() shouldBe 1
            cancelled.get() shouldBe 1
            f.writes.get() shouldBe 0
        }
    })

private fun checkout(path: Path) =
    Checkout(path, "master", "1111111111111111111111111111111111111111", "fixture", "fixture@example.org")

private fun loadForeign(path: Path): Bundle =
    BundleLoader(AuthorMap(emptyMap()), foreignDryEnabled = true).load(checkout(path), BundleKind.SERVED)

private const val OPEN = "/automation/recipes/inspect/runs"

private fun openBody(dry: Boolean = true) =
    buildJsonObject {
        put("deployment", "inspection")
        putJsonObject("port") { put("none", true) }
        put("dryRun", dry)
    }

private suspend fun ApplicationTestBuilder.openForeign(token: String): String {
    val (status, response) = postForeign(OPEN, token, openBody())
    withClue(response) { status shouldBe HttpStatusCode.Created }
    response["dryRun"] shouldBe JsonPrimitive(true)
    return "/automation/runs/" + response.getValue("runId").jsonPrimitive.content
}

private suspend fun ApplicationTestBuilder.postForeign(
    path: String,
    token: String,
    body: JsonObject? = null,
): Pair<HttpStatusCode, JsonObject> {
    val response =
        client.post(path) {
            bearerAuth(token)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        }
    return response.status to Json.parseToJsonElement(response.bodyAsText()).jsonObject
}

private fun JsonObject.code(): String =
    getValue("error")
        .jsonObject
        .getValue("code")
        .jsonPrimitive.content

private enum class SourceWidth(
    val sqlType: String,
) {
    BIGINT("bigint"),
    INTEGER("integer"),
}

/** Run the emitted SQL against the two fixture rows. Match the PostgreSQL worker's integer widths from JDBC. */
private fun postgresSource(
    sql: String,
    width: SourceWidth,
): ResultBatch =
    LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { db ->
        db.createStatement().use { statement ->
            val type = width.sqlType
            statement.execute(
                "CREATE TEMP TABLE measurement (reading_id $type PRIMARY KEY, sampled $type, expected $type)",
            )
            statement.execute("INSERT INTO measurement VALUES (101, 3, 4), (202, 1, 4)")
            statement.executeQuery(sql).use { rows ->
                val metadata = rows.metaData
                val fields =
                    (1..metadata.columnCount).map { index ->
                        val bitWidth =
                            when (metadata.getColumnType(index)) {
                                Types.BIGINT -> 64
                                Types.INTEGER -> 32
                                else -> error("unexpected PostgreSQL result type")
                            }
                        val nullable = metadata.isNullable(index) != ResultSetMetaData.columnNoNulls
                        Field(
                            metadata.getColumnLabel(index),
                            FieldType(nullable, ArrowType.Int(bitWidth, true), null),
                            null,
                        )
                    }
                RootAllocator().use { allocator ->
                    VectorSchemaRoot.create(Schema(fields), allocator).use { root ->
                        root.allocateNew()
                        var row = 0
                        while (rows.next()) {
                            root.fieldVectors.forEachIndexed { index, vector ->
                                val value = rows.getLong(index + 1)
                                when {
                                    rows.wasNull() -> vector.setNull(row)
                                    vector is BigIntVector -> vector.setSafe(row, value)
                                    vector is IntVector -> vector.setSafe(row, Math.toIntExact(value))
                                    else -> error("unexpected PostgreSQL result vector")
                                }
                            }
                            row++
                        }
                        root.rowCount = row
                        val bytes = ByteArrayOutputStream()
                        ArrowStreamWriter(root, null, bytes).use { writer ->
                            writer.start()
                            writer.writeBatch()
                            writer.end()
                        }
                        ResultBatch
                            .newBuilder()
                            .setBatchRowCount(row.toLong())
                            .setArrowIpc(ByteString.copyFrom(bytes.toByteArray()))
                            .build()
                    }
                }
            }
        }
    }

private class DryForeignFixture(
    private val bundle: Bundle,
    private val staging: Path,
    private val realm: TestRealm,
    sourceWidth: SourceWidth = SourceWidth.BIGINT,
    budget: String = "12s",
) {
    val reads = AtomicInteger()
    val calls = AtomicInteger()
    val writes = AtomicInteger()
    private val clock = Clock.systemUTC()
    private val book = LedgerBundles()
    private val config =
        AutomationConfig.load(
            ConfigFactory
                .parseString(
                    """
                    automation.db.host = "unused"
                    automation.door.queryUrl = "unused"
                    automation.door.metadataUrl = "unused"
                    automation.door.routes = "local/readings_db=synthetic"
                    automation.door.writeRoutes = "local/readings_db=synthetic"
                    automation.auth.jwksUrl = "http://unused/certs"
                    automation.auth.issuer = "unused"
                    automation.budgets.syncDefault = 15s
                    automation.budgets.batchDefault = $budget
                    """.trimIndent(),
                ).withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve(),
            emptyMap(),
        )
    private val query =
        object : QueryRun {
            override suspend fun compile(request: RunRequest): CompileResponse =
                CompileResponse
                    .newBuilder()
                    .setPlan(PlanNode.newBuilder().setValues(ValuesNode.getDefaultInstance()))
                    .setErReads(ErReadScope.newBuilder().addObjects("er.entity.measurement"))
                    .build()

            override fun run(request: RunRequest) =
                flow {
                    if (request.sourceLanguage == Language.REL_NODE) {
                        writes.incrementAndGet()
                        error("a v4 dry run tried to write")
                    }
                    request.context.userId shouldBe "sample-reader"
                    request.context.authRolesList shouldBe listOf("read-measurements")
                    request.world shouldBe "synthetic"
                    request.source.contains("FROM \"measurement\"") shouldBe true
                    request.allowedErReads.objectsList shouldBe listOf("er.entity.measurement")
                    val result = withContext(Dispatchers.IO) { postgresSource(request.source, sourceWidth) }
                    reads.incrementAndGet()
                    emit(result)
                }
        }

    fun approve(stale: Boolean = false) {
        val fps =
            bundle.recipes
                .getValue("inspect")
                .recipe.fingerprints
        val text = if (stale) "sha256:" + "0".repeat(64) else fps.text
        val approvals =
            listOf(
                Triple("recipe", "inspect", ApprovalFps(text, fps.values)),
                Triple("values", "inspect", ApprovalFps(fps.text, fps.values)),
                Triple("program", "inspect_readings", ApprovalFps(fp = bundle.programFps.getValue("inspect_readings"))),
                Triple("deployment", "inspection", ApprovalFps(fp = bundle.deploymentFps.getValue("inspection"))),
            )
        for ((kind, name, fingerprints) in approvals) {
            book.approve(
                ApprovalRecord(
                    UUID.randomUUID().toString(),
                    if (kind == "values") "recipe" else kind,
                    name,
                    kind,
                    fingerprints,
                    "fixture-approver",
                    clock.instant().toString(),
                ),
            )
        }
    }

    suspend fun useRuntime(
        worker: ForeignDryWorker?,
        block: suspend (RunRuntime) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runtime =
            RunRuntime(
                config,
                { bundle },
                book,
                ServiceTokens(mapOf("SAMPLE_READER" to "sample-reader:fixture-only"), { credential ->
                    realm.service(clientId = credential.clientId, roles = listOf("read-measurements"))
                }),
                Ledger(config.budgets.batchDefault, clock),
                scope,
                clock,
                query,
                LocalStagingStore(staging),
                foreignWorker =
                    worker?.let { delegate ->
                        ForeignDryWorker { input, output, body, bytes ->
                            calls.incrementAndGet()
                            delegate.evaluate(input, output, body, bytes)
                        }
                    },
            )
        try {
            block(runtime)
        } finally {
            runtime.shutdown()
            scope.cancel()
        }
    }
}
