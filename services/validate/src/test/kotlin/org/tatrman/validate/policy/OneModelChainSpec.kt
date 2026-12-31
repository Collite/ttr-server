// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.typesafe.config.ConfigFactory
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.meta.v1.QueryDetail
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.validate.client.LocalPolicyClient
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.stages.LlmGuard
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.SecurityApplier
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidationOptions

/** One question, two services, one model: `translate` writes the SQL by the model of `validate` or by a later one. */
class OneModelChainSpec :
    StringSpec({
        val note =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName("note")
                .build()
        val read =
            PlanNode
                .newBuilder()
                .setTableScan(
                    TableScanNode
                        .newBuilder()
                        .setTable(note)
                        .addOutputColumns(ColumnRef.newBuilder().setName("id").setType("int")),
                ).build()

        /** The model of commit [number], which binds the table to [dbSchema]. */
        data class Model(
            val number: Int,
            val dbSchema: String,
            val finished: Boolean = true,
        ) {
            val etag = "$number.$finished"

            fun answer(etag: String): GetSnapshotResponse {
                val answer = GetSnapshotResponse.newBuilder().setEtag(this.etag)
                if (etag == this.etag) return answer.setNotModified(true).build()
                val model = ModelSnapshot.newBuilder().setModel(ModelDescriptor.newBuilder().setVersion("$number"))
                model.addObjects(
                    ObjectEntry
                        .newBuilder()
                        .setObjectDescriptor(ObjectDescriptor.newBuilder().setQualifiedName(note).setLocalName("note"))
                        .setTable(
                            DbTableDetail
                                .newBuilder()
                                .setDbSchema(dbSchema)
                                .addColumns(DbColumnSummary.newBuilder().setName("id").setDataType("int")),
                        ),
                )
                if (!finished) {
                    model.addObjects(
                        ObjectEntry
                            .newBuilder()
                            .setObjectDescriptor(
                                ObjectDescriptor.newBuilder().setQualifiedName(
                                    QualifiedName
                                        .newBuilder()
                                        .setSchemaCode(SchemaCode.ER)
                                        .setNamespace("query")
                                        .setName("q"),
                                ),
                            ).setQuery(QueryDetail.newBuilder().setParseStatus(ParseStatus.PARSE_STATUS_PENDING)),
                    )
                }
                return answer.setSnapshot(model).build()
            }
        }

        class Estate(
            @Volatile var model: Model,
        ) {
            @Volatile var away = false

            private fun metadata(etag: String): GetSnapshotResponse {
                if (away) throw Status.UNAVAILABLE.withDescription("connection refused").asRuntimeException()
                return model.answer(etag)
            }

            /** A rule on one schema. */
            private val rules =
                PolicyRegistry(
                    PolicyConfigLoader.load(
                        ConfigFactory.parseString(
                            """
                            validate.policies = [ { id = "r"
                              match { type = "namespace", schema = "db", namespace = "first" }
                              predicate { type = "eq", column = "id", value { kind = "user-attr", attribute = "none" } }
                            } ]
                            """,
                        ),
                    ),
                )
            val validate =
                ValidateServiceImpl(
                    securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(rules))),
                    ruleEnforcer = RuleEnforcer(serviceDefault = 30),
                    llmGuard = LlmGuard(enabled = false),
                    metadataClient = StaticMetadataClient("1"),
                    relationPlacer = RelationPlacer(rules) { metadata(it) },
                )
            val translate =
                TranslatorServiceImpl(MetadataServiceModelHandleProvider(getSnapshot = { metadata(it.ifNoneMatch) }))

            suspend fun validated(): ValidateResponse =
                validate.validate(
                    ValidateRequest
                        .newBuilder()
                        .setPlan(read)
                        .setContext(PipelineContext.newBuilder().setUserId("ann").setModelVersion("1"))
                        .setOptions(ValidationOptions.newBuilder().setApplySecurity(true))
                        .build(),
                )

            suspend fun sql(plan: PlanNode): String =
                translate
                    .unparseFromRelNode(
                        UnparseRequest
                            .newBuilder()
                            .setPlan(plan)
                            .setTargetLanguage(Language.SQL)
                            .setTargetDialect(SqlDialect.POSTGRESQL)
                            .build(),
                    ).also { it.messagesList.shouldBeEmpty() }
                    .output
        }

        "the model binds a table to another schema: the next SQL has that one" {
            val e = Estate(Model(1, "first"))
            // Both services know the first model.
            e.sql(read) shouldContain "\"first\".\"note\""
            e.validated().messagesList.map { it.code } shouldContainExactly listOf("relation_undecided")

            e.model = Model(2, "second")
            val allowed = e.validated()
            allowed.hasPlan() shouldBe true
            e.sql(allowed.plan) shouldContain "\"second\".\"note\""
        }

        "the same while the new model is unfinished: the call is refused and comes again" {
            val e = Estate(Model(1, "first"))
            e.sql(read)
            e.model = Model(2, "second", finished = false)
            val allowed = e.validated()
            allowed.hasPlan() shouldBe true
            shouldThrow<StatusRuntimeException> { e.sql(allowed.plan) }.status.code shouldBe Status.Code.UNAVAILABLE
            e.model = Model(2, "second")
            e.sql(allowed.plan) shouldContain "\"second\".\"note\""
        }

        "the same when metadata falls silent between the two" {
            val e = Estate(Model(1, "first"))
            e.sql(read)
            e.model = Model(2, "second")
            val allowed = e.validated()
            e.away = true
            shouldThrow<StatusRuntimeException> { e.sql(allowed.plan) }.status.code shouldBe Status.Code.UNAVAILABLE
        }

        "many calls while the model changes all the time: none is written from a model older than its question" {
            val e = Estate(Model(1, "s1"))
            val written =
                withContext(Dispatchers.Default) {
                    coroutineScope {
                        val commits =
                            launch {
                                while (true) {
                                    delay(3)
                                    e.model = e.model.let { Model(it.number + 1, "s${it.number + 1}") }
                                }
                            }
                        List(4) {
                            async {
                                List(50) {
                                    val allowed = e.validated()
                                    val known = e.model.number
                                    val sql = e.sql(allowed.plan)
                                    val used = checkNotNull(Regex("\"s(\\d+)\"").find(sql)) { sql }.groupValues[1].toInt()
                                    withClue(sql) { used shouldBeGreaterThanOrEqual known }
                                    used
                                }
                            }
                        }.awaitAll().flatten().also { commits.cancel() }
                    }
                }
            // The model did change under them.
            written.toSet().size shouldBeGreaterThan 5
        }
    })
