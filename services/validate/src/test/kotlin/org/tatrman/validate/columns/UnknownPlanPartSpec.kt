// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import com.google.protobuf.ByteString
import com.google.protobuf.UnknownFieldSet
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.validate.columns.SmallShop.KEEPER
import org.tatrman.validate.columns.SmallShop.check

/**
 * A plan can come from a translate that is newer than this validate. Where a rule applies to the caller, a part that
 * validate cannot read is no part to pass on: nobody can say which table it reads.
 */
class UnknownPlanPartSpec :
    StringSpec({
        val salary = SmallShop.salary.name
        val orders = SmallShop.orders.name

        // A field with a number that no message of the plan has.
        val unknown =
            UnknownFieldSet
                .newBuilder()
                .addField(
                    9999,
                    UnknownFieldSet.Field
                        .newBuilder()
                        .addLengthDelimited(ByteString.copyFromUtf8(SECRET))
                        .build(),
                ).build()

        val known = Questions.tableScan(orders, "id" to "id", "amount" to "amount")
        val node = PlanNode.newBuilder().setUnknownFields(unknown).build()
        val expression = Expression.newBuilder().setUnknownFields(unknown).build()

        fun PlanNode.withFieldInTheScan(): PlanNode =
            toBuilder().apply { tableScanBuilder.setUnknownFields(unknown) }.build()

        fun PlanNode.withFieldInAColumn(): PlanNode =
            toBuilder()
                .apply {
                    val column: ColumnRef.Builder = tableScanBuilder.getOutputColumnsBuilder(0)
                    column.setUnknownFields(unknown)
                }.build()

        val plans =
            mapOf(
                "a node, as the whole plan" to node,
                "a node beside a scan" to Questions.union(known, node),
                "a node under a projection" to Questions.project(node, Questions.named("id", Questions.column("id"))),
                "an expression" to Questions.project(known, Questions.named("x", expression)),
                "a field of the plan itself" to known.toBuilder().setUnknownFields(unknown).build(),
                "a field of a scan" to Questions.union(known, known.withFieldInTheScan()),
                "a field of a column of a scan" to known.withFieldInAColumn(),
            )

        val rules =
            mapOf(
                "rows" to Rules.rule(salary),
                "a mask" to Rules.rule(salary, Rules.mask("amount")),
                "a denied column" to Rules.rule(salary, Rules.deny("amount")),
                "rows of the very table" to Rules.rule(orders),
                "rows of an entity" to Rules.rule(SmallShop.staffPay),
            )

        "a plan with a part that validate does not know is refused where a rule applies to the caller" {
            for ((kind, rule) in rules) {
                val service = SmallShop.validateWith(rule)
                for ((what, plan) in plans) {
                    withClue("$kind | $what") {
                        val answer = service.check(plan)
                        answer.hasPlan() shouldBe false
                        answer.messagesList.map { it.code } shouldBe listOf(CODE)
                        // What stands in the part is not known, so it is not said either.
                        answer.toString() shouldNotContain SECRET
                    }
                }
            }
        }

        "a caller that no rule applies to is not stopped by it" {
            for ((kind, rule) in rules) {
                val service = SmallShop.validateWith(rule)
                for ((what, plan) in plans) {
                    withClue("$kind | $what") {
                        service.check(plan, KEEPER).messagesList.map { it.code } shouldNotContain CODE
                    }
                }
            }
        }

        "without a rule on tables nobody is" {
            val procedure =
                """
                { id = "may_release", roles = ["releaser"]
                  match { type = "procedure", connection = "shop", name = "shop.release" } }
                """
            for (service in listOf(SmallShop.validateWith(), SmallShop.validateWith(procedure))) {
                for ((what, plan) in plans) {
                    withClue(what) { service.check(plan).messagesList.map { it.code } shouldNotContain CODE }
                }
            }
        }

        "a plan that validate knows whole passes" {
            for ((kind, rule) in rules - "a denied column") {
                withClue(kind) {
                    val answer = SmallShop.validateWith(rule).check(known)
                    answer.messagesList.shouldBeEmpty()
                    answer.hasPlan() shouldBe true
                }
            }
        }

        "the refusal says what to do" {
            val answer = SmallShop.validateWith(Rules.rule(salary)).check(node)
            answer.messagesList.map { it.humanMessage } shouldContain
                "The plan has a part that this validate does not know, and a rule applies to the caller. " +
                "Roll validate to the release of translate."
        }
    })

private const val CODE = "plan_part_unknown"
private const val SECRET = "what-stands-in-it"
