// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.meta.v1.GetQueryResponse
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.model.BootFixtureModel
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.model.ModelHandleProvider
import org.tatrman.translate.model.ServedModel
import org.tatrman.translate.model.StaticModelHandleProvider
import org.tatrman.translate.v1.DetectSchemaRequest
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SchemaDecision
import org.tatrman.translator.framework.ModelHandle

/** Each answer of ParseToRelNode and DetectSourceSchema names the model it was made from. */
class ModelIdentitySpec :
    StringSpec({
        fun parse(
            sql: String,
            language: Language = Language.SQL,
        ) = ParseRequest
            .newBuilder()
            .setSource(sql)
            .setSourceLanguage(language)
            .setSourceSchema(SchemaCode.DB)
            .setTargetSchema(SchemaCode.DB)
            .build()

        fun detect(sql: String) =
            DetectSchemaRequest
                .newBuilder()
                .setSource(sql)
                .setSourceLanguage(Language.SQL)
                .setStatedSchema(SchemaCode.DB)
                .build()

        val known = "SELECT id FROM customer"
        val unknown = "SELECT id FROM nowhere"
        val reference = """{"core":[{"queryRef":"obj.q.findCustomers","alias":"fc"}]}"""

        fun ParseResponse.code() = messagesList.firstOrNull()?.code

        "every kind of answer names the model, refusals included" {
            val service =
                TranslatorServiceImpl(
                    StaticModelHandleProvider(BootFixtureModel.handle()),
                    getQuery = {
                        GetQueryResponse.newBuilder().setParseStatus(ParseStatus.PARSE_STATUS_PENDING).build()
                    },
                )
            service.parseToRelNode(parse(known)).let {
                it.hasPlan() shouldBe true
                it.modelIdentity shouldBe "fixture"
            }
            service.parseToRelNode(parse(unknown)).let {
                it.code() shouldBe "validation_failed"
                it.modelIdentity shouldBe "fixture"
            }
            service.parseToRelNode(parse(reference, Language.TRANSFORMATION_DSL)).let {
                it.code() shouldBe "query_ref_pending"
                it.modelIdentity shouldBe "fixture"
            }
            service.detectSourceSchema(detect(known)).let {
                it.effectiveSchema shouldBe SchemaCode.DB
                it.modelIdentity shouldBe "fixture"
            }
            service.detectSourceSchema(detect(unknown)).let {
                it.decision shouldBe SchemaDecision.UNKNOWN
                it.modelIdentity shouldBe "fixture"
            }
        }

        "a stored query without a plan: the refusal names the model" {
            val service =
                TranslatorServiceImpl(
                    StaticModelHandleProvider(
                        org.tatrman.translator.framework.HartlandStackModel
                            .stacked(
                                body =
                                    org.tatrman.plan.v1.PlanNode
                                        .getDefaultInstance(),
                            ),
                    ),
                )
            service
                .parseToRelNode(
                    ParseRequest
                        .newBuilder()
                        .setSource("SELECT shopper_revenue.last_name FROM shopper_revenue")
                        .setSourceLanguage(Language.SQL)
                        .setTargetSchema(SchemaCode.ER)
                        .setExpandLogicalBodies(true)
                        .build(),
                ).let {
                    it.code() shouldBe "saved_query_not_parsed"
                    it.modelIdentity shouldBe "fixture"
                }
        }

        "the name is the mark of Metadata's snapshot, and changes with the model that is served" {
            var mark = "a"
            var away = false
            val provider =
                MetadataServiceModelHandleProvider(getSnapshot = {
                    if (away) throw StatusRuntimeException(Status.UNAVAILABLE)
                    GetSnapshotResponse
                        .newBuilder()
                        .setEtag(mark)
                        .setSnapshot(ModelSnapshot.newBuilder().setModel(ModelDescriptor.newBuilder().setVersion("v")))
                        .build()
                })
            val service = TranslatorServiceImpl(provider)

            suspend fun names() =
                setOf(
                    service.parseToRelNode(parse(known)).modelIdentity,
                    service.detectSourceSchema(detect(known)).modelIdentity,
                )
            // Before the first load the built-in model answers.
            names() shouldBe setOf("fixture")
            provider.refreshOnce()
            names() shouldBe setOf("a")
            // The same version with another mark is another snapshot.
            mark = "b"
            names() shouldBe setOf("a")
            provider.refreshOnce()
            names() shouldBe setOf("b")
            away = true
            shouldThrow<StatusRuntimeException> { provider.refreshOnce() }
            names() shouldBe setOf("b")
        }

        "the model and its name are read once for each answer, together" {
            var reads = 0
            val changing =
                object : ModelHandleProvider {
                    override fun current(): ModelHandle = error("read without its name")

                    override fun served() = ServedModel(BootFixtureModel.handle(), "m${++reads}")
                }
            val service =
                TranslatorServiceImpl(changing, getQuery = {
                    GetQueryResponse.newBuilder().setParseStatus(ParseStatus.PARSE_STATUS_PENDING).build()
                })
            service.parseToRelNode(parse(known)).modelIdentity shouldBe "m1"
            service.parseToRelNode(parse(unknown)).modelIdentity shouldBe "m2"
            service.parseToRelNode(parse(reference, Language.TRANSFORMATION_DSL)).modelIdentity shouldBe "m3"
            service.detectSourceSchema(detect(known)).modelIdentity shouldBe "m4"
            reads shouldBe 4
        }
    })
