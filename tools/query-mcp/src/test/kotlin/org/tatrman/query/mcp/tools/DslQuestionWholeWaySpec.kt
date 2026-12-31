// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.tools

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.mcp.identity.IdentitySource
import org.tatrman.mcp.identity.UserIdentity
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
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.grpc.QueryServiceImpl
import org.tatrman.query.mcp.QueryMcpConfig
import org.tatrman.query.mcp.upstream.TranslatorClient
import org.tatrman.query.mcp.upstream.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.StaticModelHandleProvider
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translate.v1.UnparseRequest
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
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.worker.v1.ResultBatch
import java.time.Duration
import org.tatrman.query.client.TranslatorClient as QueriesTranslate
import org.tatrman.query.client.ValidatorClient as QueriesValidate

/**
 * A question in TransDSL or the DataFrame DSL through `query` and through `compile`, with the real translate and
 * validate behind both, goes the way of the same one in SQL. The rules mask a column of the table, or the attribute.
 */
class DslQuestionWholeWaySpec :
    StringSpec({
        "run: a masked column gets the rule's value, a question that does not name it is answered, as in SQL" {
            for (from in listOf(note, memo)) {
                for (rule in listOf(onTable, onEntity).filterNot { it == onEntity && from == note }) {
                    for (columns in listOf(listOf("id"), listOf("id", from.amount()))) {
                        val inSql = Way(rule).run(from, Language.SQL, columns)
                        for (language in dsls) {
                            withClue("$language | ${from.name} | $columns | $rule") {
                                val answer = Way(rule).run(from, language, columns)
                                answer.codes.shouldBeEmpty()
                                answer.sql shouldBe inSql.sql
                                answer.sql.orEmpty().contains("-77") shouldBe (columns.size == 2)
                                // Each service is asked as often as for SQL.
                                answer.calls shouldBe inSql.calls
                            }
                        }
                    }
                }
            }
        }

        "run: without a rule the SQL is that of the same question in SQL" {
            for (from in listOf(note, memo)) {
                val columns = listOf("id", from.amount())
                val inSql = Way("").run(from, Language.SQL, columns)
                for (language in dsls) {
                    withClue("$language | ${from.name}") {
                        val answer = Way("").run(from, language, columns)
                        answer.sql shouldBe inSql.sql
                        answer.sql.orEmpty() shouldNotContain "-77"
                    }
                }
            }
        }

        "run: a question on tables that names an entity is refused, and nothing is checked or sent" {
            for (language in dsls) {
                withClue(language) {
                    val answer = Way(onEntity).run(memo, language, listOf("id"), stated = SchemaCode.DB)
                    // Its word for every refusal of translate.
                    answer.codes shouldBe listOf("translator_rejected")
                    answer.text shouldContain "er.entity.memo"
                    answer.sql shouldBe null
                    answer.calls shouldBe listOf("parse")
                }
            }
        }

        "compile: the same for a question on a table" {
            for (columns in listOf(listOf("id"), listOf("id", "amount"))) {
                val inSql = Way(onTable).compile(note, Language.SQL, columns)
                inSql shouldContain "note"
                for (language in dsls) {
                    withClue("$language | $columns") {
                        Way(onTable).compile(note, language, columns) shouldBe inSql
                    }
                }
            }
        }

        // The author of such a question writes the position of a parameter by hand.
        "compile: two parameters, one with its type and one without, are bound by their places in the SQL" {
            val given =
                buildJsonObject {
                    put("which", JsonPrimitive(3))
                    put("high", JsonPrimitive(10))
                }
            val inSql =
                Way(
                    "",
                ).compiled("SELECT id, amount FROM note WHERE amount > {high} AND id = {which}", Language.SQL, given)
            val places = """WHERE "amount" > ? AND "id" = ?"""
            inSql.text() shouldContain places
            inSql.bound() shouldBe listOf("high", "which")
            val columns = """{"name": "id"}, {"name": "amount"}"""
            for ((high, which) in listOf(0 to 1, 1 to 0)) {
                val condition =
                    """{"function": {"operation": "and", "operands": [
                        {"function": {"operation": "gt", "operands": [{"columnRef": {"name": "amount"}},
                          {"parameter": {"name": "high", "positionalIndex": $high}, "resultType": "int"}]}},
                        {"function": {"operation": "eq", "operands": [{"columnRef": {"name": "id"}},
                          {"parameter": {"name": "which", "positionalIndex": $which}}]}}]}}"""
                val sources =
                    mapOf(
                        Language.TRANSFORMATION_DSL to
                            """{"core": [{"dataObject": ${note.json()}}], "columns": [$columns],
                                "filter": $condition}""",
                        Language.DATAFRAME_DSL to
                            """{"ops": [{"from": {"table": ${note.json()}}}, {"select": {"columns": [$columns]}},
                                {"filter": {"condition": $condition}}]}""",
                    )
                for ((language, source) in sources) {
                    withClue("$language | $high, $which") {
                        val answer = Way("").compiled(source, language, given)
                        answer.text() shouldContain places
                        answer.bound() shouldBe inSql.bound()
                    }
                }
            }
        }

        "compile: the same for a question on an entity, with its schema stated" {
            for (columns in listOf(listOf("id"), listOf("id", "wage"))) {
                for (rule in listOf(onTable, onEntity)) {
                    val inSql = Way(rule).compile(memo, Language.SQL, columns, stated = "er")
                    inSql shouldContain "note"
                    for (language in dsls) {
                        withClue("$language | $columns | $rule") {
                            Way(rule).compile(memo, language, columns, stated = "er") shouldBe inSql
                        }
                    }
                }
            }
        }

        "compile: an entity without its schema stated is refused by its name" {
            for (language in dsls) {
                withClue(language) {
                    val refusal = Way(onEntity).compile(memo, language, listOf("id"))
                    refusal shouldContain "schema_mixed"
                    refusal shouldContain "er.entity.memo"
                }
            }
        }
    })

private val dsls = listOf(Language.TRANSFORMATION_DSL, Language.DATAFRAME_DSL)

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

private fun QualifiedName.json() = """{"schemaCode": "$schemaCode", "namespace": "$namespace", "name": "$name"}"""

/** The SQL that `compile` shows, or the text of its refusal. */
private fun CallToolResult.text(): String =
    structuredContent
        ?.get("compiledSql")
        ?.jsonPrimitive
        ?.content ?: toString()

/** The names of the values, in the order in which the SQL takes them. */
private fun CallToolResult.bound(): List<String> =
    structuredContent
        ?.get("parameterPlan")
        ?.jsonArray
        .orEmpty()
        .map {
            it.jsonObject
                .getValue("name")
                .jsonPrimitive
                .content
        }

private fun QualifiedName.amount() = if (this == note) "amount" else "wage"

private fun rule(
    on: String,
    column: String,
) = """{ id = "r", match { type = "exact", qname = "$on" }
        predicate { type = "not", child { type = "eq", column = "id"
          value { kind = "literal", value = 0, literal-type = "int" } } }
        column-rules = [ { column = "$column", action = "mask"
          mask-value { kind = "literal", value = "-77", literal-type = "int" } } ] }"""

private val onTable = rule("db.dbo.note", "amount")
private val onEntity = rule("er.entity.memo", "wage")

private fun source(
    from: QualifiedName,
    language: Language,
    columns: List<String>,
): String {
    val names = columns.joinToString { """{"name": "$it"}""" }
    return when (language) {
        Language.SQL -> "SELECT ${columns.joinToString()} FROM ${from.name}"
        Language.TRANSFORMATION_DSL -> """{"core": [{"dataObject": ${from.json()}}], "columns": [$names]}"""
        else -> """{"ops": [{"from": {"table": ${from.json()}}}, {"select": {"columns": [$names]}}]}"""
    }
}

/** One table, and an entity that is bound to it and has another name for the amount. */
private val model: ModelSnapshot =
    run {
        fun entry(name: QualifiedName): ObjectEntry.Builder =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor
                        .newBuilder()
                        .setQualifiedName(name)
                        .setLocalName(name.name)
                        .setPackageName("shop"),
                )

        fun QualifiedName.member(member: String): QualifiedName = toBuilder().setName("$name.$member").build()
        val binding = name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "er2db", "memo_map")
        val table =
            DbTableDetail.newBuilder().addAllColumns(
                listOf("id", "amount").map {
                    DbColumnSummary
                        .newBuilder()
                        .setName(it)
                        .setDataType("int")
                        .build()
                },
            )
        val snapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion("1"))
                .addObjects(entry(note).setTable(table))
                .addObjects(entry(memo).setEntity(EntityDetail.getDefaultInstance()))
                .addObjects(
                    entry(binding).setEr2DbEntityMapping(
                        Er2DbEntityMappingDetail.newBuilder().setEntity(memo).setTable(note),
                    ),
                )
        for ((attribute, column) in listOf("id" to "id", "wage" to "amount")) {
            snapshot.addObjects(
                entry(memo.member(attribute))
                    .setAttribute(AttributeDetail.newBuilder().setEntity(memo).setType("int")),
            )
            snapshot.addObjects(
                entry(binding.member(attribute)).setEr2DbAttributeMapping(
                    Er2DbAttributeMappingDetail
                        .newBuilder()
                        .setAttribute(memo.member(attribute))
                        .setColumn(note.member(column)),
                ),
            )
        }
        snapshot.build()
    }

private val translate = TranslatorServiceImpl(StaticModelHandleProvider(SnapshotModelHandle.from(model)))

/** What came of a question: its refusals, the SQL of the plan that was sent, and who was asked. */
private class Answered(
    val codes: List<String>,
    val text: String,
    val sql: String?,
    val calls: List<String>,
)

private class Way(
    rule: String,
) {
    private val calls = mutableListOf<String>()
    private var sent: PlanNode? = null

    private val rules =
        PolicyRegistry(PolicyConfigLoader.load(ConfigFactory.parseString("validate.policies = [ $rule ]")))
    private val served =
        GetSnapshotResponse
            .newBuilder()
            .setEtag("1")
            .setSnapshot(model)
            .build()
    private val validate =
        ValidateServiceImpl(
            securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(rules))),
            ruleEnforcer = RuleEnforcer(serviceDefault = 30),
            llmGuard = LlmGuard(enabled = false),
            metadataClient = StaticMetadataClient("1"),
            relationPlacer = RelationPlacer(rules) { served },
        )

    suspend fun run(
        from: QualifiedName,
        language: Language,
        columns: List<String>,
        stated: SchemaCode = from.schemaCode,
    ): Answered {
        val query =
            QueryServiceImpl(
                QueriesTranslate {
                    calls += "parse"
                    translate.parseToRelNode(it)
                },
                TranslatorDetectClient { translate.detectSourceSchema(it) },
                TranslatorTranslateClient { translate.translate(it) },
                QueriesValidate {
                    calls += "validate"
                    validate.validate(it)
                },
                DispatcherClient {
                    sent = it.plan
                    flowOf(ResultBatch.getDefaultInstance())
                },
                CompiledPlanCache(100, Duration.ofMinutes(1)),
                RetryPolicy(maxAttempts = 1),
            )
        val request =
            RunRequest
                .newBuilder()
                .setSource(source(from, language, columns))
                .setSourceLanguage(language)
                .setSourceSchema(stated)
                .setContext(PipelineContext.newBuilder().setUserId("ann").setModelVersion("1"))
                .build()
        val messages = query.run(request).toList().flatMap { it.messagesList }
        val sql =
            sent?.let {
                val asked =
                    UnparseRequest
                        .newBuilder()
                        .setPlan(it)
                        .setTargetLanguage(Language.SQL)
                        .setTargetDialect(SqlDialect.POSTGRESQL)
                translate.unparseFromRelNode(asked.build()).output
            }
        return Answered(messages.map { it.code }, messages.joinToString { it.humanMessage }, sql, calls.toList())
    }

    /** The SQL that the tool shows, or the text of its refusal. */
    suspend fun compile(
        from: QualifiedName,
        language: Language,
        columns: List<String>,
        stated: String = "",
    ): String = compiled(source(from, language, columns), language, stated = stated).text()

    suspend fun compiled(
        source: String,
        language: Language,
        parameters: JsonObject = JsonObject(emptyMap()),
        stated: String = "",
    ): CallToolResult {
        val languages =
            mapOf(Language.SQL to "sql", Language.TRANSFORMATION_DSL to "transdsl", Language.DATAFRAME_DSL to "dfdsl")
        val arguments =
            buildJsonObject {
                put("source", JsonPrimitive(source))
                put("source_language", JsonPrimitive(languages.getValue(language)))
                put("target_dialect", JsonPrimitive("postgresql"))
                put("parameters", parameters)
                put("source_schema", JsonPrimitive(stated))
            }
        return CompileTool(config, tools, checks).execute(
            CallToolRequest(params = CallToolRequestParams("compile", arguments)),
            UserIdentity(id = "ann", roles = emptySet(), source = IdentitySource.TOKEN),
        )
    }

    private val tools =
        object : TranslatorClient {
            override suspend fun parseToRelNode(request: ParseRequest) = translate.parseToRelNode(request)

            override suspend fun translate(request: TranslateRequest) = error("not called")

            override suspend fun unparseFromRelNode(request: UnparseRequest) = translate.unparseFromRelNode(request)
        }

    private val checks =
        object : ValidatorClient {
            override suspend fun validate(request: ValidateRequest) = validate.validate(request)
        }

    private companion object {
        private val endpoint = QueryMcpConfig.GrpcEndpoint("h", 1, 30)
        private val config =
            QueryMcpConfig(
                serverPort = 7401,
                mcpTransport = "streamable-http",
                mcpPath = "/mcp",
                upstream = QueryMcpConfig.Upstream(endpoint, endpoint, endpoint, endpoint),
                limits = QueryMcpConfig.Limits(500, 5000, 120, 32 * 1024 * 1024),
                security = QueryMcpConfig.Security(requireIdentity = false),
                toolTimeoutsMs = mapOf("compile" to 60_000L),
            )
    }
}
