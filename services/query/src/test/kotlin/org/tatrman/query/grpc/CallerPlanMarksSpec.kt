// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.google.protobuf.ByteString
import com.google.protobuf.Message
import com.google.protobuf.UnknownFieldSet
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.tatrman.meta.v1.GetQueryResponse
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.JoinNode
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.OverExpression
import org.tatrman.plan.v1.OverOrderKey
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.ScanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.SubqueryExpression
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.SavedQueryClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.RunRequest
import org.tatrman.query.v1.RunSavedQueryRequest
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.worker.v1.ResultBatch
import java.time.Duration

/**
 * Translate marks where it puts in the plan of a stored query (`ProjectNode.expanded_from`). Such a mark is its own to
 * set: one that a caller's plan brings is gone before translate and validate see the plan, wherever it stands.
 */
class CallerPlanMarksSpec :
    StringSpec({
        val lanes =
            mapOf(
                SchemaCode.ER to scan(SchemaCode.ER, "entity", "order_head"),
                SchemaCode.DB to scan(SchemaCode.DB, "sales", "orders"),
            )

        /** Plans that differ from one another in the mark alone. */
        fun plans(
            input: PlanNode,
            mark: Boolean,
        ): Map<String, PlanNode> {
            fun part() = project(input, reference(), mark)
            return mapOf(
                "on top" to part(),
                "one below the other" to project(part(), reference(), mark),
                "on each side of a join" to
                    PlanNode.newBuilder().setJoin(JoinNode.newBuilder().setLeft(part()).setRight(part())).build(),
                "in a join's condition" to
                    PlanNode
                        .newBuilder()
                        .setJoin(
                            JoinNode
                                .newBuilder()
                                .setLeft(input)
                                .setRight(input)
                                .setCondition(subquery(part())),
                        ).build(),
                "in a subquery of an expression" to project(input, call(subquery(part())), false),
                "in what a window computes" to
                    project(input, over { addOperands(subquery(part())) }, false),
                "in what a window is divided by" to
                    project(input, over { addPartitionKeys(subquery(part())) }, false),
                "in what a window is sorted by" to
                    project(
                        input,
                        over { addOrderKeys(OverOrderKey.newBuilder().setExpr(subquery(part()))) },
                        false,
                    ),
            )
        }

        "a mark in the caller's plan is gone before translate sees the plan, and nothing else is" {
            for ((lane, input) in lanes) {
                val clean = plans(input, mark = false)
                for ((where, plan) in plans(input, mark = true)) {
                    for (way in Way.entries) {
                        withClue("$lane | $where | $way") {
                            val door = EchoingDoor()
                            door.ask(way, plan, lane)
                            val sent = door.parsed.first()
                            sent.sourceLanguage shouldBe Language.REL_NODE
                            sent.source.plan() shouldBe clean.getValue(where)
                            door.validated.flatMap { marks(it.plan) }.shouldBeEmpty()
                        }
                    }
                }
            }
        }

        "a plan without a mark goes on as the caller wrote it, byte for byte" {
            // Written so that a plan read and written anew would have other bytes: the fields stand in another order.
            val odd =
                PlanNode
                    .newBuilder()
                    .setUnknownFields(
                        UnknownFieldSet
                            .newBuilder()
                            .addField(
                                9999,
                                UnknownFieldSet.Field
                                    .newBuilder()
                                    .addVarint(1)
                                    .build(),
                            ).build(),
                    ).build()
                    .toByteString()
                    .concat(lanes.getValue(SchemaCode.DB).toByteString())
            for (way in listOf(Way.RUN, Way.COMPILE)) {
                withClue(way) {
                    val door = EchoingDoor()
                    door.ask(way, odd, SchemaCode.DB)
                    door.parsed.first().source shouldBe odd.text()
                }
            }
            for ((lane, input) in lanes) {
                for ((where, plan) in plans(input, mark = false)) {
                    for (way in Way.entries) {
                        withClue("$lane | $where | $way") {
                            val door = EchoingDoor()
                            door.ask(way, plan, lane)
                            door.parsed.first().source shouldBe plan.toByteString().text()
                        }
                    }
                }
            }
        }

        "a source that is no plan goes on as it is, for translate to refuse" {
            val door = EchoingDoor(parse = { ParseResponse.getDefaultInstance() })
            val broken = ByteString.copyFrom(byteArrayOf(0x12, 0x7f, 0x01))
            door.ask(Way.COMPILE, broken, SchemaCode.DB)
            door.parsed.first().source shouldBe broken.text()
        }

        "translate's own marks reach validate and come back to translate" {
            val input = lanes.getValue(SchemaCode.ER)
            val expanded = project(input, reference(), mark = true)
            for (way in Way.entries) {
                withClue(way) {
                    val door =
                        EchoingDoor(
                            parse = {
                                val onTables = lanes.getValue(SchemaCode.DB)
                                val plan = if (it.targetSchema == SchemaCode.ER) expanded else onTables
                                ParseResponse.newBuilder().setPlan(plan).build()
                            },
                        )
                    door.ask(way, input, SchemaCode.ER)
                    door.validated.first().plan shouldBe expanded
                    door.parsed[1].source.plan() shouldBe expanded
                }
            }
        }
    })

private enum class Way { RUN, COMPILE, STORED }

/** Query with a translate and a validate that give back the plan they get. */
private class EchoingDoor(
    parse: (ParseRequest) -> ParseResponse = { ParseResponse.newBuilder().setPlan(it.source.plan()).build() },
) {
    val parsed = mutableListOf<ParseRequest>()
    val validated = mutableListOf<ValidateRequest>()
    private var stored = PlanNode.getDefaultInstance()

    private val service =
        QueryServiceImpl(
            TranslatorClient { r -> parsed.add(r).let { parse(r) } },
            TranslatorDetectClient { error("a plan is not SQL") },
            TranslatorTranslateClient { error("nothing asks for SQL") },
            ValidatorClient { r ->
                validated.add(r)
                ValidateResponse
                    .newBuilder()
                    .setPlan(r.plan)
                    .setContext(r.context)
                    .build()
            },
            DispatcherClient {
                flowOf(
                    ResultBatch
                        .newBuilder()
                        .setIsFirst(true)
                        .setIsLast(true)
                        .build(),
                )
            },
            CompiledPlanCache(10, Duration.ofMinutes(1)),
            RetryPolicy(maxAttempts = 1, initialBackoffMillis = 1),
            rawSavedQueries =
                SavedQueryClient {
                    GetQueryResponse
                        .newBuilder()
                        .setParseStatus(ParseStatus.PARSE_STATUS_PARSED)
                        .setCanonicalForm(stored)
                        .build()
                },
        )

    suspend fun ask(
        way: Way,
        plan: PlanNode,
        lane: SchemaCode,
    ) {
        stored = plan
        ask(way, plan.toByteString(), lane)
    }

    suspend fun ask(
        way: Way,
        source: ByteString,
        lane: SchemaCode,
    ) {
        val context = PipelineContext.newBuilder().setUserId("ann").setModelVersion("m1")
        val request =
            RunRequest
                .newBuilder()
                .setSource(source.text())
                .setSourceLanguage(Language.REL_NODE)
                .setSourceSchema(lane)
                .setContext(context)
                .build()
        when (way) {
            Way.RUN -> service.run(request).toList()
            Way.COMPILE -> service.compile(request)
            Way.STORED ->
                service
                    .runSavedQuery(
                        RunSavedQueryRequest
                            .newBuilder()
                            .setQualifiedName(name(SchemaCode.ER, "query", "stored"))
                            .setContext(context)
                            .build(),
                    ).toList()
        }
    }
}

private fun name(
    schemaCode: SchemaCode,
    namespace: String,
    name: String,
): QualifiedName =
    QualifiedName
        .newBuilder()
        .setSchemaCode(schemaCode)
        .setNamespace(namespace)
        .setName(name)
        .build()

private fun scan(
    schemaCode: SchemaCode,
    namespace: String,
    name: String,
): PlanNode {
    val relation = name(schemaCode, namespace, name)
    val plan = PlanNode.newBuilder()
    return if (schemaCode == SchemaCode.ER) {
        plan.setScan(ScanNode.newBuilder().setObject(relation)).build()
    } else {
        plan.setTableScan(TableScanNode.newBuilder().setTable(relation)).build()
    }
}

private fun project(
    input: PlanNode,
    expression: Expression,
    mark: Boolean,
): PlanNode {
    val project =
        ProjectNode
            .newBuilder()
            .setInput(input)
            .addExpressions(NamedExpression.newBuilder().setExpression(expression).setAlias("x"))
    if (mark) project.setExpandedFrom(name(SchemaCode.ER, "entity", "note"))
    return PlanNode.newBuilder().setProject(project).build()
}

private fun reference(): Expression = Expression.newBuilder().apply { columnRefBuilder.setName("id") }.build()

private fun subquery(plan: PlanNode): Expression =
    Expression
        .newBuilder()
        .setSubquery(SubqueryExpression.newBuilder().setSubquery(plan).setKind("scalar"))
        .build()

private fun call(operand: Expression): Expression =
    Expression
        .newBuilder()
        .setFunction(FunctionCall.newBuilder().setOperation("not").addOperands(operand))
        .build()

private fun over(change: OverExpression.Builder.() -> Unit): Expression =
    Expression.newBuilder().setOver(OverExpression.newBuilder().setAggregate("max").apply(change)).build()

private fun ByteString.text() = toString(Charsets.ISO_8859_1)

private fun String.plan(): PlanNode = PlanNode.parseFrom(toByteArray(Charsets.ISO_8859_1))

private fun marks(message: Message): List<QualifiedName> =
    listOfNotNull((message as? ProjectNode)?.takeIf { it.hasExpandedFrom() }?.expandedFrom) +
        message.allFields.values
            .flatMap { if (it is List<*>) it else listOf(it) }
            .filterIsInstance<Message>()
            .flatMap(::marks)
