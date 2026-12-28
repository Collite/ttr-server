// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.stages

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.LimitOffsetNode
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureArg
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.Row
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.StoreNode
import org.tatrman.plan.v1.SubqueryNode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.UnionNode
import org.tatrman.plan.v1.ValuesNode
import org.tatrman.security.v1.ColumnRule
import org.tatrman.security.v1.EvaluatePoliciesResponse
import org.tatrman.validate.client.GatewayResponseFormat
import org.tatrman.validate.client.LlmGatewayClient
import org.tatrman.validate.client.LlmGatewayException
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidationOptions

/** A plan that writes values which stand in the plan itself is never sent to the model. */
class LlmGuardWritesSpec :
    StringSpec({
        val table =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName("orders")
                .build()
        val value =
            Literal
                .newBuilder()
                .setType("text")
                .setStringValue("a private value")
                .build()
        val write =
            PlanNode
                .newBuilder()
                .setRowWrites(
                    RowWrites.newBuilder().addRows(
                        RowWrite
                            .newBuilder()
                            .setTarget(table)
                            .setOp(RowWriteOp.INSERT)
                            .addValues(
                                ColumnValue
                                    .newBuilder()
                                    .setName("note")
                                    .setValue(Expression.newBuilder().setLiteral(value)),
                            ),
                    ),
                ).build()
        val call =
            PlanNode
                .newBuilder()
                .setProcedureCall(
                    ProcedureCall
                        .newBuilder()
                        .setConnection("shop")
                        .setProcedure("sales.release_order")
                        .addArgs(ProcedureArg.newBuilder().setName("note").setValue(value)),
                ).build()
        val read = PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table)).build()

        fun over(plan: PlanNode) =
            PlanNode.newBuilder().setLimitOffset(LimitOffsetNode.newBuilder().setInput(plan)).build()

        fun store(input: PlanNode) =
            PlanNode.newBuilder().setStore(StoreNode.newBuilder().setTarget(table).setInput(input)).build()

        fun union(vararg plans: PlanNode) =
            PlanNode.newBuilder().setUnion(UnionNode.newBuilder().addAllInputs(plans.toList())).build()

        fun project(plan: PlanNode) = PlanNode.newBuilder().setProject(ProjectNode.newBuilder().setInput(plan)).build()

        fun subquery(plan: PlanNode) =
            PlanNode.newBuilder().setSubquery(SubqueryNode.newBuilder().setSubquery(plan)).build()
        val constant = Expression.newBuilder().setLiteral(value).build()
        val readWithConstants =
            PlanNode
                .newBuilder()
                .setProject(
                    ProjectNode
                        .newBuilder()
                        .addExpressions(NamedExpression.newBuilder().setAlias("kind").setExpression(constant))
                        .setInput(
                            PlanNode.newBuilder().setFilter(
                                FilterNode.newBuilder().setCondition(constant).setInput(read),
                            ),
                        ),
                ).build()
        val rows =
            PlanNode
                .newBuilder()
                .setValues(ValuesNode.newBuilder().addRows(Row.newBuilder().addCells(value)))
                .build()

        class Model(
            private val answer: () -> String = { """{"verdict":"reject","reason":"no"}""" },
        ) : LlmGatewayClient {
            val prompts = mutableListOf<String>()

            override suspend fun chat(
                model: String,
                system: String,
                user: String,
                responseFormat: GatewayResponseFormat?,
            ): String {
                prompts += user
                return answer()
            }

            override fun close() = Unit
        }

        val writes =
            mapOf(
                "a row write" to write,
                "a procedure call" to call,
                "a row write under another node" to over(write),
                "a procedure call under another node" to over(call),
                "a store over literal rows" to store(rows),
                "a store over literal rows deep under other nodes" to store(over(project(subquery(rows)))),
                "a store over a read and literal rows" to store(union(read, rows)),
                "a store over literal rows under another node" to over(store(rows)),
                "a store over literal rows as the second input of a union" to union(read, store(rows)),
            )

        "a write is passed on unasked, with a warning that no review ran" {
            for ((case, plan) in writes) {
                withClue(case) {
                    val model = Model()
                    val decision =
                        LlmGuard(enabled = true, gateway = model).evaluate(plan, PipelineContext.getDefaultInstance())
                    model.prompts.shouldBeEmpty()
                    val approved = decision.shouldBeInstanceOf<LlmGuard.Decision.Approved>()
                    approved.plan shouldBe plan
                    approved.warning.code shouldBe "llm_guard_not_applicable"
                    approved.warning.severity shouldBe Severity.WARNING
                }
            }
        }

        "the answer is the same with a gateway that is down and with none" {
            val down = Model { throw LlmGatewayException("gateway down") }
            for ((case, plan) in writes) {
                for (gateway in listOf(down, null)) {
                    withClue("$case, gateway ${gateway != null}") {
                        LlmGuard(enabled = true, gateway = gateway)
                            .evaluate(plan, PipelineContext.getDefaultInstance())
                            .shouldBeInstanceOf<LlmGuard.Decision.Approved>()
                            .warning.code shouldBe "llm_guard_not_applicable"
                    }
                }
            }
            down.prompts.shouldBeEmpty()
        }

        "a guard that is off says nothing about a write" {
            for (plan in writes.values) {
                LlmGuard(enabled = false, gateway = Model())
                    .evaluate(plan, PipelineContext.getDefaultInstance()) shouldBe null
            }
        }

        "a read is still reviewed, and so is a store over a read" {
            val reads =
                mapOf(
                    "a read" to read,
                    "a read of literal rows" to rows,
                    "a store over a read" to store(read),
                    "a store over a read with constants" to store(readWithConstants),
                )
            for ((case, plan) in reads) {
                withClue(case) {
                    val model = Model()
                    LlmGuard(enabled = true, gateway = model)
                        .evaluate(plan, PipelineContext.getDefaultInstance())
                        .shouldBeInstanceOf<LlmGuard.Decision.Rejected>()
                    model.prompts.size shouldBe 1
                }
            }
        }

        "a validated row write keeps its plan, and a refused one stays refused" {
            val model = Model()

            fun service(rules: EvaluatePoliciesResponse) =
                ValidateServiceImpl(
                    SecurityApplier { _ -> rules },
                    RuleEnforcer(),
                    LlmGuard(enabled = true, gateway = model),
                    StaticMetadataClient(""),
                )
            val request =
                ValidateRequest
                    .newBuilder()
                    .setPlan(write)
                    .setContext(PipelineContext.newBuilder().setUserId("writer"))
                    .setOptions(ValidationOptions.newBuilder().setApplySecurity(true).setLlmGuard(true))
                    .build()

            val passed = service(EvaluatePoliciesResponse.getDefaultInstance()).validate(request)
            passed.plan shouldBe write
            passed.messagesList.map { it.code } shouldContainExactly listOf("llm_guard_not_applicable")

            val denied =
                EvaluatePoliciesResponse
                    .newBuilder()
                    .addColumnRules(
                        ColumnRule
                            .newBuilder()
                            .setTable(table)
                            .setColumn("note")
                            .setAction(ColumnRule.Action.DENY)
                            .setRuleId("no_notes"),
                    ).build()
            val refused = service(denied).validate(request)
            refused.hasPlan() shouldBe false
            refused.messagesList.first().severity shouldBe Severity.ERROR
            model.prompts.shouldBeEmpty()
        }
    })
