// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.model.ModelHandleProvider
import org.tatrman.translate.model.ServedModel
import org.tatrman.translate.model.StaticModelHandleProvider
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translator.codec.dfdsl.DfDslCodec
import org.tatrman.translator.codec.transdsl.TransDslCodec
import org.tatrman.translator.framework.HartlandJoinModel
import org.tatrman.translator.framework.HartlandStackModel
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.ModelSavedQuery
import org.tatrman.translator.framework.SavedQueryBody
import org.tatrman.translator.joiner.JoinerPlanWalker
import org.tatrman.translator.orchestrator.TranslateResult
import org.tatrman.translator.orchestrator.Translator

/** ParseToRelNode of a question in TransDSL or the DataFrame DSL: the plan has gone through the steps of one in SQL. */
class WrittenPlanSpec :
    StringSpec({
        val customer = HartlandJoinModel.db("customer")
        val shopper = HartlandJoinModel.er("shopper")
        val shopperRevenue = HartlandStackModel.shopperRevenue.qname
        val model = HartlandStackModel.stacked()
        val service = TranslatorServiceImpl(StaticModelHandleProvider(model))

        fun request(
            language: Language,
            source: String,
            lane: SchemaCode,
        ) = ParseRequest
            .newBuilder()
            .setSource(source)
            .setSourceLanguage(language)
            .setSourceSchema(lane)
            .setTargetSchema(lane)
            .setExpandLogicalBodies(lane == SchemaCode.ER)
            .build()

        fun QualifiedName.json() = """{"schemaCode": "$schemaCode", "namespace": "$namespace", "name": "$name"}"""

        /** The same question in both languages. */
        fun columns(
            from: QualifiedName,
            vararg names: String,
        ): Map<Language, String> {
            val columns = names.joinToString { """{"name": "$it"}""" }
            return mapOf(
                Language.TRANSFORMATION_DSL to """{"core": [{"dataObject": ${from.json()}}], "columns": [$columns]}""",
                Language.DATAFRAME_DSL to
                    """{"ops": [{"from": {"table": ${from.json()}}}, {"select": {"columns": [$columns]}}]}""",
            )
        }

        fun nodes(plan: PlanNode): List<PlanNode> = buildList { JoinerPlanWalker.forEachNode(plan) { add(it) } }

        "the plan is that of the same question in SQL" {
            for ((from, sql) in listOf(
                customer to "SELECT customer.shopper_id, customer.last_name FROM customer",
                shopper to "SELECT shopper.shopper_id, shopper.last_name FROM shopper",
                shopperRevenue to "SELECT shopper_revenue.shopper_id, shopper_revenue.last_name FROM shopper_revenue",
            )) {
                val inSql = service.parseToRelNode(request(Language.SQL, sql, from.schemaCode))
                for ((language, source) in columns(from, "shopper_id", "last_name")) {
                    withClue("$language | ${from.name}") {
                        val answer = service.parseToRelNode(request(language, source, from.schemaCode))
                        answer.messagesList.shouldBeEmpty()
                        answer.plan shouldBe inSql.plan
                    }
                }
            }
        }

        // `expanded_from` is this service's own to set.
        "a mark in the source is not in the plan, in a calculation, a filter, an assignment or a join" {
            fun highest(mark: String) =
                """{"subquery": {"kind": "scalar", "subquery": {"aggregate": {
                    "aggregates": [{"function": "max", "args": [{"name": "x"}], "alias": "m"}],
                    "input": {"project": {$mark "expressions": [{"alias": "x", "expression":
                        {"columnRef": {"name": "current_household"}}}],
                      "input": {"tableScan": {"table": ${shopper.json()}}}}}}}}}"""

            fun high(mark: String) =
                """{"function": {"operation": "gt", "operands":
                    [${highest(mark)}, {"literal": {"intValue": "1", "type": "int"}}]}}"""
            val sale = HartlandJoinModel.er("sale")
            val byKey =
                """{"function": {"operation": "eq", "operands":
                    [{"columnRef": {"name": "shopper_id", "sourceAlias": "${'$'}L"}},
                     {"columnRef": {"name": "shopper_id", "sourceAlias": "${'$'}R"}}]}}"""
            val core = """"core": [{"dataObject": ${sale.json()}}], "columns": [{"name": "revenue"}]"""
            val from = """{"from": {"table": ${sale.json()}}}"""

            fun x(mark: String) = """{"alias": "x", "expression": ${highest(mark)}}"""
            val sources =
                listOf<Pair<Language, (String) -> String>>(
                    Language.TRANSFORMATION_DSL to { mark -> """{$core, "calculations": [${x(mark)}]}""" },
                    Language.TRANSFORMATION_DSL to { mark -> """{$core, "filter": ${high(mark)}}""" },
                    Language.DATAFRAME_DSL to
                        { mark -> """{"ops": [$from, {"assign": {"expressions": [${x(mark)}]}}]}""" },
                    Language.DATAFRAME_DSL to
                        { mark -> """{"ops": [$from, {"filter": {"condition": ${high(mark)}}}]}""" },
                    Language.DATAFRAME_DSL to
                        { mark ->
                            """{"ops": [$from, {"join": {"rightTable": ${shopper.json()}, "on":
                                {"function": {"operation": "and", "operands": [$byKey, ${high(mark)}]}}}}]}"""
                        },
                )
            for ((language, source) in sources) {
                val marked = source(""""expandedFrom": ${shopperRevenue.json()},""")
                withClue(marked) {
                    val answer = service.parseToRelNode(request(language, marked, SchemaCode.ER))
                    val clean = service.parseToRelNode(request(language, source(""), SchemaCode.ER))
                    answer shouldBe clean
                    nodes(answer.plan).filter { it.hasProject() && it.project.hasExpandedFrom() }.shouldBeEmpty()
                }
            }
        }

        "an entity over a stored query is put in under this service's own mark, as for SQL" {
            for ((language, source) in columns(shopperRevenue, "shopper_id", "total_revenue")) {
                withClue(language) {
                    val plan = service.parseToRelNode(request(language, source, SchemaCode.ER)).plan
                    nodes(plan)
                        .filter { it.hasProject() && it.project.hasExpandedFrom() }
                        .map { it.project.expandedFrom } shouldBe listOf(shopperRevenue)
                }
            }
        }

        "a question that names an entity and is not stated on entities is schema_mixed, by its name" {
            for (entity in listOf(shopper, shopperRevenue)) {
                for ((language, source) in columns(entity, "shopper_id")) {
                    val stated = request(language, source, SchemaCode.DB)
                    val others =
                        listOf(
                            stated.toBuilder().clearSourceSchema().build(),
                            stated.toBuilder().setSourceSchema(SchemaCode.OBJ).build(),
                        )
                    for (request in others + stated) {
                        withClue("$language | ${entity.name} | ${request.sourceSchema}") {
                            val answer = service.parseToRelNode(request)
                            answer.hasPlan() shouldBe false
                            answer.modelIdentity shouldBe "fixture"
                            val refusal = answer.messagesList.single()
                            refusal.code shouldBe "schema_mixed"
                            refusal.humanMessage shouldContain "er.entity.${entity.name}"
                        }
                    }
                }
            }
        }

        // Metadata keeps the plan of such a stored query as it is written.
        "a stored query in one of these languages may name its table without the schema word" {
            val stored =
                HartlandStackModel
                    .erQuery("shoppers")
                    .toBuilder()
                    .setSchemaCode(SchemaCode.OBJ)
                    .build()
            val inSql =
                service.parseToRelNode(
                    request(Language.SQL, "SELECT customer.shopper_id FROM customer", SchemaCode.DB),
                )
            val select = """"columns": [{"name": "shopper_id"}]"""
            val bodies =
                listOf(
                    TransDslCodec.parseJson("""{"core": [{"dataObject": {"name": "customer"}}], $select}"""),
                    DfDslCodec.parseJson(
                        """{"ops": [{"from": {"table": {"name": "customer"}}}, {"select": {$select}}]}""",
                    ),
                )
            for (body in bodies) {
                val shop =
                    InMemoryModelHandle(
                        tables = HartlandJoinModel.tables,
                        savedQueries = listOf(ModelSavedQuery(stored)),
                        savedQueryBodies = mapOf(stored to SavedQueryBody(body, emptyList(), emptyList())),
                    )
                val asked = TranslatorServiceImpl(StaticModelHandleProvider(shop))
                for ((language, source) in columns(stored, "shopper_id")) {
                    withClue("$language | $body") {
                        val answer = asked.parseToRelNode(request(language, source, SchemaCode.DB))
                        answer.messagesList.shouldBeEmpty()
                        HartlandStackModel.tableScans(answer.plan) shouldBe HartlandStackModel.tableScans(inSql.plan)
                    }
                }
            }
        }

        "stated on entities, a question can go to the tables in one call, as in SQL" {
            val sql = "SELECT shopper.shopper_id FROM shopper"
            val inSql =
                service.parseToRelNode(
                    request(Language.SQL, sql, SchemaCode.ER).toBuilder().setTargetSchema(SchemaCode.DB).build(),
                )
            for ((language, source) in columns(shopper, "shopper_id")) {
                val request = request(language, source, SchemaCode.ER).toBuilder().setTargetSchema(SchemaCode.DB)
                withClue(language) { service.parseToRelNode(request.build()).plan shouldBe inSql.plan }
            }
        }

        "a plan with a workspace leaves as the language has it, byte for byte" {
            val table = """{"dataObject": ${customer.json()}}"""
            val on =
                """{"function": {"operation": "eq", "operands":
                    [{"columnRef": {"name": "shopper_id"}}, {"columnRef": {"name": "key"}}]}}"""
            val select = """{"select": {"columns": [{"name": "last_name"}]}}"""
            val sources =
                listOf(
                    Language.TRANSFORMATION_DSL to
                        """{"core": [{"workspaceRef": "w1"}], "columns": [{"name": "id"}]}""",
                    Language.TRANSFORMATION_DSL to """{"core": [{"workspaceRef": "w1"}, $table], "filter": $on}""",
                    Language.DATAFRAME_DSL to """{"ops": [{"from": {"workspaceRef": "w1"}}, $select]}""",
                    Language.DATAFRAME_DSL to
                        """{"ops": [{"from": {"table": ${customer.json()}}},
                            {"join": {"rightWorkspaceRef": "w1", "on": $on}}, $select]}""",
                )
            for ((language, source) in sources) {
                val written =
                    if (language == Language.DATAFRAME_DSL) {
                        DfDslCodec.parseJson(source)
                    } else {
                        TransDslCodec.parseJson(source)
                    }
                withClue(source) {
                    val answer = service.parseToRelNode(request(language, source, SchemaCode.DB))
                    answer.messagesList.shouldBeEmpty()
                    answer.plan.toByteString() shouldBe written.toByteString()
                }
            }
        }

        "a stored query without a plan is refused by its name" {
            val hollow = HartlandStackModel.stacked(body = PlanNode.getDefaultInstance())
            val asked = TranslatorServiceImpl(StaticModelHandleProvider(hollow))
            for ((language, source) in columns(shopperRevenue, "shopper_id")) {
                withClue(language) {
                    val answer = asked.parseToRelNode(request(language, source, SchemaCode.ER))
                    val refusal = answer.messagesList.single()
                    refusal.code shouldBe "saved_query_not_parsed"
                    refusal.humanMessage shouldContain "shopper_revenue"
                }
            }
        }

        "one question is one look at the model" {
            var looks = 0
            val provider =
                object : ModelHandleProvider {
                    override fun current(): ModelHandle = error("a parse takes the model with its name")

                    override fun served() = ServedModel(model, "m${++looks}")
                }
            for (from in listOf(customer, shopper)) {
                for ((language, source) in columns(from, "shopper_id")) {
                    looks = 0
                    val answer =
                        TranslatorServiceImpl(provider).parseToRelNode(request(language, source, from.schemaCode))
                    answer.hasPlan() shouldBe true
                    answer.modelIdentity shouldBe "m1"
                    looks shouldBe 1
                }
            }
        }

        "Translate writes these languages as the library does" {
            for ((language, source) in columns(customer, "shopper_id", "last_name")) {
                val answer =
                    service.translate(
                        TranslateRequest
                            .newBuilder()
                            .setSource(source)
                            .setSourceLanguage(language)
                            .setTargetLanguage(Language.SQL)
                            .setTargetDialect(SqlDialect.POSTGRESQL)
                            .setTargetSchema(SchemaCode.DB)
                            .build(),
                    )
                val library =
                    Translator(model).translate(
                        source = source,
                        sourceLanguage = language,
                        targetLanguage = Language.SQL,
                        targetSchema = SchemaCode.DB,
                        targetDialect = SqlDialect.POSTGRESQL,
                    )
                withClue(language) { answer.output shouldBe (library as TranslateResult.Success).output }
            }
        }
    })
