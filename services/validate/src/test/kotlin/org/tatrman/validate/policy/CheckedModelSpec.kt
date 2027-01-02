// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.meta.v1.QueryDetail
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.snapshot.ModelName
import org.tatrman.validate.client.LocalPolicyClient
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.stages.LlmGuard
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.SecurityApplier
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidationOptions

/** The answer names the model that the rules were compared with, and no model where none was needed. */
class CheckedModelSpec :
    StringSpec({
        fun db(
            namespace: String,
            name: String,
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace(namespace)
                .setName(name)
                .build()

        fun table(
            namespace: String,
            name: String,
            dbSchema: String,
        ): ObjectEntry =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(ObjectDescriptor.newBuilder().setQualifiedName(db(namespace, name)))
                .setTable(DbTableDetail.newBuilder().setDbSchema(dbSchema))
                .build()

        val unread: ObjectEntry =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor.newBuilder().setQualifiedName(
                        QualifiedName
                            .newBuilder()
                            .setSchemaCode(SchemaCode.ER)
                            .setNamespace("query")
                            .setName("unread"),
                    ),
                ).setQuery(QueryDetail.newBuilder().setParseStatus(ParseStatus.PARSE_STATUS_PENDING))
                .build()

        fun model(
            version: String,
            noteIn: String,
            vararg more: ObjectEntry,
        ): ModelSnapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion(version))
                .addObjects(table("dbo", "note", noteIn))
                .addObjects(table("ruled", "salary", "ruled"))
                .addAllObjects(more.toList())
                .build()

        class Metadata(
            var model: ModelSnapshot,
        ) {
            var asked = 0
            var sent = 0

            /** An answer waits for this; what it holds is decided when the request comes. */
            var gate: CompletableDeferred<Unit>? = null

            suspend fun answer(etag: String): GetSnapshotResponse {
                asked++
                val now = model
                gate?.await()
                val mark = "${now.model.version}.${now.objectsCount}"
                val answer = GetSnapshotResponse.newBuilder().setEtag(mark)
                if (etag == mark) return answer.setNotModified(true).build()
                sent++
                return answer.setSnapshot(now).build()
            }
        }

        val onSchema =
            """
            validate.policies = [ { id = "r", exempt-roles = ["keeper"]
              match { type = "namespace", schema = "db", namespace = "ruled" }
              predicate { type = "eq", column = "id", value { kind = "literal", value = "1", literal-type = "text" } }
            } ]
            """

        fun service(
            metadata: Metadata,
            policies: String = onSchema,
        ): ValidateServiceImpl {
            val rules = PolicyRegistry(PolicyConfigLoader.load(ConfigFactory.parseString(policies)))
            return ValidateServiceImpl(
                securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(rules))),
                ruleEnforcer = RuleEnforcer(serviceDefault = 30),
                llmGuard = LlmGuard(enabled = false),
                metadataClient = StaticMetadataClient("v1"),
                relationPlacer = if (rules.hasTableRules()) RelationPlacer(rules, metadata::answer) else null,
            )
        }

        fun scan(table: QualifiedName): PlanNode =
            PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table)).build()
        val note = scan(db("dbo", "note"))

        suspend fun ValidateServiceImpl.look(
            plan: PlanNode = note,
            applySecurity: Boolean = true,
            vararg roles: String,
        ): ValidateResponse =
            validate(
                ValidateRequest
                    .newBuilder()
                    .setPlan(plan)
                    .setContext(PipelineContext.newBuilder().setUserId("ann").addAllAuthRoles(roles.toList()))
                    .setOptions(ValidationOptions.newBuilder().setApplySecurity(applySecurity))
                    .build(),
            )

        fun ValidateResponse.allowed(): ValidateResponse {
            messagesList.shouldBeEmpty()
            hasPlan() shouldBe true
            return this
        }

        "the answer names the model as translate names it, for whoever asks" {
            val m = Metadata(model("v1", "free"))
            val v = service(m)
            v.look().allowed().checkedModel shouldBe ModelName.checked(m.model)
            v.look(note, true, "keeper").allowed().checkedModel shouldBe ModelName.checked(m.model)
        }

        "an unchanged model keeps its name and is not sent again; a new one has a new name with the next call" {
            val m = Metadata(model("v1", "free"))
            val v = service(m)
            val first = v.look().allowed().checkedModel
            repeat(3) { v.look().allowed().checkedModel shouldBe first }
            m.sent shouldBe 1
            m.model = model("v2", "elsewhere")
            v.look().allowed().checkedModel.let {
                it shouldNotBe first
                it shouldBe ModelName.checked(m.model)
            }
        }

        "a model whose stored queries are being parsed is used at once, and named" {
            val m = Metadata(model("v1", "free"))
            val v = service(m)
            v.look()
            m.model = model("v2", "elsewhere", unread)
            v.look().allowed().checkedModel shouldBe ModelName.checked(m.model)
        }

        "the model changes while a look waits for it: the answer has the model that it was made with" {
            val m = Metadata(model("v1", "free"))
            val v = service(m)
            m.gate = CompletableDeferred()
            coroutineScope {
                val first = async(start = CoroutineStart.UNDISPATCHED) { v.look() }
                val used = m.model
                // The first look has its answer already on the way. In the new model the rule may cover the table.
                m.model = model("v2", "ruled")
                val second = async(start = CoroutineStart.UNDISPATCHED) { v.look() }
                m.gate!!.complete(Unit)
                first.await().allowed().checkedModel shouldBe ModelName.checked(used)
                second.await().messagesList.map { it.code } shouldBe listOf("relation_undecided")
            }
        }

        "no model was needed: no rule on tables, an administrator without rules, a procedure" {
            val m = Metadata(model("v1", "free"))
            service(m, "validate.policies = []").look().allowed().checkedModel shouldBe ""
            val v = service(m)
            v.look(note, false, "query-platform-admin").allowed().checkedModel shouldBe ""
            val call =
                PlanNode
                    .newBuilder()
                    .setProcedureCall(ProcedureCall.newBuilder().setConnection("c").setProcedure("s.p"))
                    .build()
            runCatching { v.look(call) }.getOrNull()?.checkedModel.orEmpty() shouldBe ""
            m.asked shouldBe 0
        }

        "a caller without the role cannot leave the rules out, so the model is named" {
            val m = Metadata(model("v1", "free"))
            service(m).look(note, false).checkedModel shouldBe ModelName.checked(m.model)
        }

        "a refusal has no plan and names no model" {
            val m = Metadata(model("v1", "ruled"))
            val v = service(m)
            for ((what, plan) in mapOf("undecided" to note, "unknown" to scan(db("dbo", "nothing")))) {
                withClue(what) {
                    v.look(plan).let {
                        it.hasPlan() shouldBe false
                        it.checkedModel shouldBe ""
                    }
                }
            }
        }
    })
