// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.stages

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.JoinNode
import org.tatrman.plan.v1.JoinType
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.ScanNode
import org.tatrman.plan.v1.SchemaCode

/**
 * ttr-server#232 — a bare `JOIN` the model could not condition reaches validate's ER pass marked
 * (`JoinNode.condition_required`), and the translator refuses it on the DB re-entry of the plan validate hands back. A
 * pass that rebuilt the join from its parts would drop the mark, and the join would run as a Cartesian product. Both
 * of validate's plan rewrites, a row policy and a mask, keep it. A join with no condition gets none from them: an empty
 * one reads as a condition, and the re-entry fails to decode it instead of refusing the join.
 */
class ConditionRequiredSurvivalSpec :
    StringSpec({
        fun qname(name: String): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.ER)
                .setNamespace("entity")
                .setName(name)
                .build()

        fun scan(name: String): PlanNode =
            PlanNode
                .newBuilder()
                .setScan(
                    ScanNode
                        .newBuilder()
                        .setObject(qname(name))
                        .addOutputColumns(ColumnRef.newBuilder().setName("region")),
                ).build()

        val marked =
            PlanNode
                .newBuilder()
                .setJoin(
                    JoinNode
                        .newBuilder()
                        .setJoinType(JoinType.INNER)
                        .setLeft(scan("date_dim"))
                        .setRight(scan("item"))
                        .setConditionRequired(true),
                ).build()

        "a row policy on one side keeps the join's condition_required" {
            val emea = Expression.newBuilder().setLiteral(Literal.newBuilder().setStringValue("EMEA"))
            val predicate =
                Expression
                    .newBuilder()
                    .setFunction(
                        FunctionCall
                            .newBuilder()
                            .setOperation("eq")
                            .addOperands(Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName("region")))
                            .addOperands(emea),
                    ).setResultType("bool")
                    .build()
            val secured = PlanWalker.wrapScans(marked, predicate) { it == qname("item") }
            secured.join.right.hasFilter() shouldBe true
            secured.join.conditionRequired shouldBe true
        }

        val stars = Expression.newBuilder().setLiteral(Literal.newBuilder().setStringValue("***")).build()
        val region = Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName("region")).build()

        fun mask(plan: PlanNode): PlanNode =
            PlanWalker.maskScans(plan) { entity ->
                if (entity == qname("item")) listOf(PlanWalker.Mask("region", stars)) else emptyList()
            }

        "a mask under a marked join: the join keeps its mark and no condition, and the other side stays" {
            val masked = mask(marked).join
            masked.right.project.expressionsList
                .single()
                .expression shouldBe stars
            masked.right.project.input shouldBe marked.join.right
            masked.left shouldBe marked.join.left
            masked.conditionRequired shouldBe true
            masked.hasCondition() shouldBe false
        }

        "a join's own condition stays as it is: it reads what the masked side gives out" {
            val equal =
                Expression
                    .newBuilder()
                    .setFunction(
                        FunctionCall
                            .newBuilder()
                            .setOperation("eq")
                            .addOperands(region)
                            .addOperands(region),
                    ).setResultType("bool")
                    .build()
            val conditioned =
                marked
                    .toBuilder()
                    .setJoin(
                        marked.join
                            .toBuilder()
                            .setConditionRequired(false)
                            .setCondition(equal),
                    ).build()
            mask(conditioned).join.condition shouldBe equal
        }
    })
