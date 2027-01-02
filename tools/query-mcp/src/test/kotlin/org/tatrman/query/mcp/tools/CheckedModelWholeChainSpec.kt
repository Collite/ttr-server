// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.tools

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tatrman.dispatch.client.WorkerClient
import org.tatrman.dispatch.grpc.DispatchServiceImpl
import org.tatrman.dispatch.registry.WorkerEntry
import org.tatrman.dispatch.registry.WorkerRegistry
import org.tatrman.dispatch.sticky.StickyRegistry
import org.tatrman.dispatch.v1.WorkerHealthStatus
import org.tatrman.dispatch.world.WorldConfig
import org.tatrman.meta.v1.AttributeDetail
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.Er2DbAttributeMappingDetail
import org.tatrman.meta.v1.Er2DbEntityMappingDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.grpc.QueryServiceImpl
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.v1.DetectSchemaRequest
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.validate.client.LocalPolicyClient
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.policy.PolicyConfigLoader
import org.tatrman.validate.policy.PolicyEngine
import org.tatrman.validate.policy.PolicyRegistry
import org.tatrman.validate.policy.RelationPlacer
import org.tatrman.validate.stages.LlmGuard
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.SecurityApplier
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.postgres.pipeline.ExecutePipeline
import org.tatrman.worker.v1.ConnectionInfo
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.GetCapabilitiesResponse
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import org.tatrman.worker.postgres.client.TranslatorClient as WorkersTranslate

/**
 * The real `query`, `validate`, `dispatch`, worker and `translate` in one process, over a metadata whose model changes.
 * Every SQL that reaches the database is of the model that the last look of validate had. The rule here is on the
 * schema `ruled`, which every second model binds the table to.
 */
class CheckedModelWholeChainSpec :
    StringSpec({
        "a model that does not change: each way is answered, and translate asks metadata once for a question" {
            val metadata = Metadata()
            val caller = Caller(metadata)
            for ((way, request) in ways) {
                // The tables' question in SQL also with its plan kept.
                repeat(2) {
                    withClue("$way, ${it + 1}") {
                        val before = metadata.askedByTranslate.get()
                        caller.run(request)
                        caller.written().shouldNotBeEmptyAndBeIn("s1")
                        (metadata.askedByTranslate.get() - before) shouldBe 1
                    }
                }
            }
        }

        "the table comes under the rule right after the last look: the SQL is of the model that was looked at" {
            for ((way, request) in ways) {
                withClue(way) {
                    val metadata = Metadata()
                    val caller = Caller(metadata)
                    caller.afterLook = { look -> if (look == lastLook(way)) metadata.commit("ruled") }
                    caller.run(request)
                    caller.written().shouldNotBeEmptyAndBeIn("s1")
                    caller.afterLook = {}
                    caller.run(request) shouldBe listOf("relation_undecided")
                    caller.written().shouldBeEmpty()
                }
            }
        }

        "the same, and another question has brought translate the new model: refused, and no SQL reaches the database" {
            for ((way, request) in ways) {
                for (kept in listOf(false, true)) {
                    withClue("$way, asked before: $kept") {
                        val metadata = Metadata()
                        val translate = metadata.translate()
                        val caller = Caller(metadata, translate)
                        if (kept) caller.run(request)
                        caller.written()
                        caller.afterLook = { look ->
                            if (look == lastLook(way)) {
                                metadata.commit("ruled")
                                translate.detectSourceSchema(another)
                            }
                        }
                        caller.run(request) shouldBe listOf("translator_unavailable")
                        caller.written().shouldBeEmpty()
                        caller.afterLook = {}
                        // It comes again, and the rule is looked at.
                        caller.run(request) shouldBe listOf("relation_undecided")
                        caller.written().shouldBeEmpty()
                        metadata.commit("s3")
                        caller.run(request)
                        caller.written().shouldNotBeEmptyAndBeIn("s3")
                    }
                }
            }
        }

        "the table leaves the rule right before the first look: the SQL is of the new model, which was looked at" {
            for ((way, request) in ways) {
                withClue(way) {
                    val metadata = Metadata("ruled")
                    val caller = Caller(metadata)
                    caller.run(request) shouldBe listOf("relation_undecided")
                    caller.beforeLook = { look -> if (look == 1) metadata.commit("s2") }
                    caller.run(request)
                    caller.written().shouldNotBeEmptyAndBeIn("s2")
                }
            }
        }

        "many callers while the model changes all the time: no SQL is of another model than its last look" {
            val metadata = Metadata()
            val translate = metadata.translate()
            val models = ConcurrentHashMap.newKeySet<String>()
            val refused = ConcurrentHashMap<String, AtomicInteger>()

            fun enough() =
                models.size >= 20 &&
                    listOf("translator_unavailable", "relation_undecided").all { (refused[it]?.get() ?: 0) >= 5 }
            withTimeout(120.seconds) {
                withContext(Dispatchers.Default) {
                    val commits =
                        launch {
                            while (true) {
                                delay(3)
                                metadata.commit()
                            }
                        }
                    List(4) {
                        async {
                            val caller = Caller(metadata, translate)
                            while (!enough()) {
                                for ((way, request) in ways) {
                                    val codes = caller.run(request)
                                    val written = caller.written()
                                    if (written.isEmpty()) {
                                        val code = codes.single()
                                        withClue(way) {
                                            code shouldBeIn listOf("translator_unavailable", "relation_undecided")
                                        }
                                        refused.computeIfAbsent(code) { AtomicInteger() }.incrementAndGet()
                                    } else {
                                        withClue("$way: $written") {
                                            written.shouldNotBeEmptyAndBeIn(caller.lookedAt.shouldNotBeNull())
                                        }
                                        models += written.first()
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                    commits.cancel()
                }
            }
            models.none { "ruled" in it } shouldBe true
        }
    })

private fun List<String>.shouldNotBeEmptyAndBeIn(schema: String) {
    isEmpty() shouldBe false
    for (sql in this) sql shouldContain "\"$schema\".\"note\""
}

private fun name(
    schema: SchemaCode,
    namespace: String,
    name: String,
): QualifiedName =
    QualifiedName
        .newBuilder()
        .setSchemaCode(schema)
        .setNamespace(namespace)
        .setName(name)
        .build()

private val note = name(SchemaCode.DB, "dbo", "note")
private val memo = name(SchemaCode.ER, "entity", "memo")

private val row: RowWrite =
    RowWrite
        .newBuilder()
        .setTarget(note)
        .setOp(RowWriteOp.INSERT)
        .addValues(
            ColumnValue.newBuilder().setName("id").setValue(
                Expression.newBuilder().setLiteral(Literal.newBuilder().setType("text").setStringValue("1")),
            ),
        ).build()

private fun sql(
    text: String,
    lane: SchemaCode,
): RunRequest =
    RunRequest
        .newBuilder()
        .setSource(text)
        .setSourceLanguage(Language.SQL)
        .setSourceSchema(lane)
        .setContext(PipelineContext.newBuilder().setUserId("ann").setModelVersion("1"))
        .build()

private val ways: Map<String, RunRequest> =
    mapOf(
        "over tables" to sql("SELECT id FROM note", SchemaCode.DB),
        "over entities" to sql("SELECT id FROM memo", SchemaCode.ER),
        // Its plan goes through the translator library three times, and all of them have one model.
        "over tables, in TransDSL" to
            sql(
                """{"core": [{"dataObject": {"schemaCode": "DB", "namespace": "dbo", "name": "note"}}],
                    "columns": [{"name": "id"}]}""",
                SchemaCode.DB,
            ).toBuilder()
                .setSourceLanguage(Language.TRANSFORMATION_DSL)
                .build(),
        "rows written" to
            sql("", SchemaCode.DB)
                .toBuilder()
                .setSource(
                    String(
                        PlanNode
                            .newBuilder()
                            .setRowWrites(RowWrites.newBuilder().addRows(row).addRows(row))
                            .build()
                            .toByteArray(),
                        Charsets.ISO_8859_1,
                    ),
                ).setSourceLanguage(Language.REL_NODE)
                .build(),
    )

/** The first call of somebody else's question. */
private val another: DetectSchemaRequest =
    DetectSchemaRequest
        .newBuilder()
        .setSource("SELECT id FROM note")
        .setSourceLanguage(Language.SQL)
        .setStatedSchema(SchemaCode.DB)
        .build()

private fun lastLook(way: String) = if (way.startsWith("over tables")) 1 else 2

/** Metadata with one table, and an entity that is bound to it. The model of commit n binds the table to `s<n>`. */
private class Metadata(
    first: String = "s1",
) {
    private class Model(
        val number: Int,
        val noteIn: String,
    )

    @Volatile private var model = Model(1, first)
    val askedByTranslate = AtomicInteger()

    fun commit(noteIn: String? = null) {
        val next = model.number + 1
        model = Model(next, noteIn ?: if (next % 2 == 0) "ruled" else "s$next")
    }

    /** The answer, and the schema that its model binds the table to. */
    fun answer(etag: String): Pair<GetSnapshotResponse, String> {
        val now = model
        val answer = GetSnapshotResponse.newBuilder().setEtag("e${now.number}")
        if (etag == "e${now.number}") return answer.setNotModified(true).build() to now.noteIn
        val binding = name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "er2db", "memo_map")
        val snapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion("${now.number}"))
                .addObjects(
                    entry(note).setTable(
                        DbTableDetail
                            .newBuilder()
                            .setDbSchema(now.noteIn)
                            .addColumns(DbColumnSummary.newBuilder().setName("id").setDataType("int")),
                    ),
                ).addObjects(entry(memo).setEntity(EntityDetail.getDefaultInstance()))
                .addObjects(
                    entry(binding).setEr2DbEntityMapping(
                        Er2DbEntityMappingDetail.newBuilder().setEntity(memo).setTable(note),
                    ),
                ).addObjects(
                    entry(memo.member("id"))
                        .setAttribute(
                            AttributeDetail
                                .newBuilder()
                                .setEntity(memo)
                                .setType("int")
                                .setIsKey(true),
                        ),
                ).addObjects(
                    entry(binding.member("id")).setEr2DbAttributeMapping(
                        Er2DbAttributeMappingDetail
                            .newBuilder()
                            .setAttribute(memo.member("id"))
                            .setColumn(note.member("id")),
                    ),
                )
        return answer.setSnapshot(snapshot).build() to now.noteIn
    }

    fun translate() =
        TranslatorServiceImpl(
            MetadataServiceModelHandleProvider(
                getSnapshot = {
                    askedByTranslate.incrementAndGet()
                    answer(it.ifNoneMatch).first
                },
            ),
        )

    private fun entry(name: QualifiedName): ObjectEntry.Builder =
        ObjectEntry
            .newBuilder()
            .setObjectDescriptor(
                ObjectDescriptor
                    .newBuilder()
                    .setQualifiedName(name)
                    .setLocalName(name.name)
                    .setPackageName("shop"),
            )

    private fun QualifiedName.member(member: String): QualifiedName = toBuilder().setName("$name.$member").build()
}

/** One caller, who asks one question after the other: all services but translate are its own. */
private class Caller(
    metadata: Metadata,
    private val translate: TranslatorServiceImpl = metadata.translate(),
) {
    /** The schema that the table had for the last look of validate. */
    var lookedAt: String? = null
        private set
    var beforeLook: suspend (Int) -> Unit = {}
    var afterLook: suspend (Int) -> Unit = {}
    private var looks = 0
    private val statements = mutableListOf<String>()

    /** The statements that the database has got since the last call of this. */
    fun written(): List<String> = statements.toList().also { statements.clear() }

    /** Asks, and gives the codes of the errors. The database answers nothing: a statement that reaches it is enough. */
    suspend fun run(request: RunRequest): List<String> {
        looks = 0
        return query
            .run(request)
            .toList()
            .flatMap { it.messagesList }
            .map { it.code }
    }

    private val rules =
        PolicyRegistry(
            PolicyConfigLoader.load(
                ConfigFactory.parseString(
                    """
                    validate.policies = [ { id = "r"
                      match { type = "namespace", schema = "db", namespace = "ruled" }
                      predicate { type = "eq", column = "id"
                        value { kind = "literal", value = "1", literal-type = "int" } }
                    } ]
                    """,
                ),
            ),
        )

    private val validate =
        ValidateServiceImpl(
            securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(rules))),
            ruleEnforcer = RuleEnforcer(serviceDefault = 30),
            llmGuard = LlmGuard(enabled = false),
            metadataClient = StaticMetadataClient("1"),
            relationPlacer =
                RelationPlacer(rules) { etag ->
                    val (answer, noteIn) = metadata.answer(etag)
                    lookedAt = noteIn
                    answer
                },
        )

    private val database: Connection =
        fake { method, args ->
            when (method) {
                "prepareStatement" -> {
                    statements += args[0] as String
                    fake<PreparedStatement> { call, _ ->
                        if (call == "executeQuery") throw SQLException("the statement was read, and that is all")
                        null
                    }
                }
                "getAutoCommit", "isClosed", "isReadOnly" -> false
                "unwrap" -> driver(args[0] as Class<*>)
                else -> null
            }
        }

    /** The driver behind [database]: it holds a transaction read-only and reads literals as PostgreSQL does. */
    private fun driver(type: Class<*>): Any =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            if (method.returnType == Boolean::class.java) true else null
        }

    private val worker =
        ExecutePipeline(
            mockk<ConnectionPoolManager>().also {
                every { it.supportedConnections } returns setOf("shop")
                every { it.requiresTenantId("shop") } returns false
                every { it.isReadOnly("shop") } returns false
                every { it.acquire("shop") } returns database
            },
            object : WorkersTranslate {
                override suspend fun probe() = Unit

                override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                    translate.unparseFromRelNode(request)
            },
            ExecutePipeline.ExecutionLimits(100, 1000, 30, 60, 1048576),
        )

    private val dispatch =
        DispatchServiceImpl(
            WorkerRegistry().apply {
                val capabilities =
                    GetCapabilitiesResponse
                        .newBuilder()
                        .addSupportedConnections("shop")
                        .addConnections(ConnectionInfo.newBuilder().setConnectionId("shop").setDefaultSchema("public"))
                        .build()
                val client =
                    object : WorkerClient {
                        override suspend fun getCapabilities() = capabilities

                        override fun execute(request: ExecuteRequest) = worker.execute(request)

                        override fun close() = Unit
                    }
                seed(
                    listOf(
                        WorkerEntry(
                            endpoint = "worker:9000",
                            roleHint = "postgres",
                            client = client,
                            capabilities = capabilities,
                            health = WorkerHealthStatus.HEALTHY,
                            lastPolled = null,
                            consecutiveFailures = 0,
                        ),
                    ),
                )
            },
            StickyRegistry(),
            WorldConfig(defaultConnection = "shop", patterns = emptyList()),
        )

    private val query =
        QueryServiceImpl(
            TranslatorClient { translate.parseToRelNode(it) },
            TranslatorDetectClient { translate.detectSourceSchema(it) },
            TranslatorTranslateClient { translate.translate(it) },
            ValidatorClient {
                looks++
                beforeLook(looks)
                validate.validate(it).also { afterLook(looks) }
            },
            DispatcherClient { dispatch.dispatch(it) },
            CompiledPlanCache(100, Duration.ofMinutes(1)),
            RetryPolicy(maxAttempts = 1),
            rowWritesPrincipals = setOf("ann"),
        )

    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T
}
