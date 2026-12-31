// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import org.tatrman.meta.v1.GetQueryResponse
import org.tatrman.meta.v1.ParseStatus as MetadataParseStatus
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.translate.model.BootFixtureModel
import org.tatrman.translate.model.StaticModelHandleProvider

class TranslatorQueryRefSpec :
    StringSpec({

        fun dbQn(name: String) =
            QualifiedName
                .newBuilder()
                .setSchemaCode(org.tatrman.plan.v1.SchemaCode.DB)
                .setNamespace("dbo")
                .setName(name)
                .build()

        // Stand-in for a stored query's canonical form.
        val storedPlan: PlanNode =
            PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(dbQn("customers"))).build()

        // A TransDSL source that references a stored query and projects nothing extra → the parsed
        // plan is just the SubqueryNode for that ref.
        val transDslWithQueryRef = """{"core":[{"queryRef":"obj.q.findCustomers","alias":"fc"}]}"""

        fun serviceWith(response: GetQueryResponse) =
            TranslatorServiceImpl(
                StaticModelHandleProvider(BootFixtureModel.handle()),
                getQuery = { response },
            )

        suspend fun parseTransDsl(svc: TranslatorServiceImpl) =
            svc.parseToRelNode(
                ParseRequest
                    .newBuilder()
                    .setSource(
                        transDslWithQueryRef,
                    ).setSourceLanguage(Language.TRANSFORMATION_DSL)
                    .build(),
            )

        // The codec gives a subquery for it, which the workers cannot write as SQL either.
        "TransDSL query_ref to a stored query that has a plan, or without a metadata client, is refused" {
            val stored =
                GetQueryResponse
                    .newBuilder()
                    .setParseStatus(MetadataParseStatus.PARSE_STATUS_PARSED)
                    .setCanonicalForm(storedPlan)
                    .build()
            val alone = TranslatorServiceImpl(StaticModelHandleProvider(BootFixtureModel.handle())) // getQuery = null
            for (service in listOf(serviceWith(stored), alone)) {
                val resp = parseTransDsl(service)
                resp.hasPlan() shouldBe false
                val refusal = resp.messagesList.single()
                refusal.code shouldBe "rel_node_schema_resolution_failed"
                refusal.humanMessage shouldContain "SUBQUERY"
            }
        }

        "TransDSL query_ref still pending → query_ref_pending message, no plan" {
            val resp =
                parseTransDsl(
                    serviceWith(
                        GetQueryResponse.newBuilder().setParseStatus(MetadataParseStatus.PARSE_STATUS_PENDING).build(),
                    ),
                )
            resp.hasPlan() shouldBe false
            resp.messagesList shouldHaveSize 1
            resp.messagesList[0].code shouldBe "query_ref_pending"
        }

        "TransDSL query_ref failed to parse upstream → query_ref_parse_failed message" {
            val resp =
                parseTransDsl(
                    serviceWith(
                        GetQueryResponse
                            .newBuilder()
                            .setParseStatus(MetadataParseStatus.PARSE_STATUS_FAILED)
                            .setParseErrorMessage("syntax error near 'X'")
                            .build(),
                    ),
                )
            resp.hasPlan() shouldBe false
            resp.messagesList[0].code shouldBe "query_ref_parse_failed"
        }

        "TransDSL query_ref unknown → query_ref_not_found message" {
            val resp =
                parseTransDsl(
                    serviceWith(
                        GetQueryResponse
                            .newBuilder()
                            .addMessages(
                                ResponseMessage.newBuilder().setSeverity(Severity.WARNING).setCode("object_not_found"),
                            ).build(),
                    ),
                )
            resp.hasPlan() shouldBe false
            resp.messagesList[0].code shouldBe "query_ref_not_found"
        }

        "TransDSL query_ref to a logical query (er.query.*) → query_ref_logical_query, without asking metadata" {
            var asked = false
            val svc =
                TranslatorServiceImpl(StaticModelHandleProvider(BootFixtureModel.handle()), getQuery = {
                    asked = true
                    GetQueryResponse.getDefaultInstance()
                })
            val resp =
                svc.parseToRelNode(
                    ParseRequest
                        .newBuilder()
                        .setSource("""{"core":[{"queryRef":"er.query.shopper_revenue","alias":"sr"}]}""")
                        .setSourceLanguage(Language.TRANSFORMATION_DSL)
                        .build(),
                )
            resp.hasPlan() shouldBe false
            resp.messagesList[0].code shouldBe "query_ref_logical_query"
            asked shouldBe false
        }
    })
