// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.model.StaticModelHandleProvider
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translator.framework.HartlandStackModel

/**
 * An entity over a stored query whose plan is missing (the query is unparsed, or its parse failed): the question is
 * refused on the first call, by the name of the query, and no plan with a hole leaves the service.
 */
class UnparsedQueryRefusalSpec :
    StringSpec({
        val service =
            TranslatorServiceImpl(
                StaticModelHandleProvider(HartlandStackModel.stacked(body = PlanNode.getDefaultInstance())),
            )
        val overQuery = "SELECT shopper_revenue.last_name, shopper_revenue.total_revenue FROM shopper_revenue"

        suspend fun parse(
            sql: String,
            target: SchemaCode,
            expand: Boolean,
        ): ParseResponse =
            service.parseToRelNode(
                ParseRequest
                    .newBuilder()
                    .setSource(sql)
                    .setSourceLanguage(Language.SQL)
                    .setSourceSchema(SchemaCode.ER)
                    .setTargetSchema(target)
                    .setExpandLogicalBodies(expand)
                    .build(),
            )

        fun named(messages: List<ResponseMessage>) {
            val message = messages.single()
            message.code shouldBe "saved_query_not_parsed"
            message.humanMessage shouldContain "er.query.shopper_revenue"
            message.humanMessage shouldNotContain "NODE_NOT_SET"
        }

        "the ER half with the bodies expanded: refused by name, no plan" {
            val response = parse(overQuery, SchemaCode.ER, expand = true)
            response.hasPlan() shouldBe false
            named(response.messagesList)
        }

        "to DB in one call: refused by name, no plan" {
            val response = parse(overQuery, SchemaCode.DB, expand = false)
            response.hasPlan() shouldBe false
            named(response.messagesList)
        }

        "Translate: refused by name" {
            val response =
                service.translate(
                    TranslateRequest
                        .newBuilder()
                        .setSource(overQuery)
                        .setSourceLanguage(Language.SQL)
                        .setTargetLanguage(Language.SQL)
                        .setSourceSchema(SchemaCode.ER)
                        .setTargetSchema(SchemaCode.DB)
                        .setTargetDialect(SqlDialect.POSTGRESQL)
                        .build(),
                )
            response.output shouldBe ""
            named(response.messagesList)
        }

        "a question that does not read the query is answered, a join of related entities included" {
            for (sql in listOf(
                "SELECT shopper.last_name FROM shopper",
                "SELECT shopper.last_name, household.buy_potential FROM shopper JOIN household",
            )) {
                val response = parse(sql, SchemaCode.DB, expand = false)
                response.messagesList.shouldBeEmpty()
                response.hasPlan() shouldBe true
            }
        }
    })
