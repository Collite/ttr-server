// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.google.protobuf.ByteString
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.plan.v1.ObjectRef
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.ScanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.RunRequest
import org.tatrman.query.world.Worlds
import org.tatrman.translate.v1.DetectSchemaResponse
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SchemaDecision
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.worker.v1.ResultBatch
import java.time.Duration

/**
 * The name of the model that a plan was checked with goes to dispatch beside that plan. Validate gives each look a name
 * of its own here, so that it shows whose name arrives.
 */
class CheckedModelWaySpec :
    StringSpec({
        fun name(
            schema: SchemaCode,
            namespace: String,
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(schema)
                .setNamespace(namespace)
                .setName("note")
                .build()
        val entity = name(SchemaCode.ER, "entity")
        val table = name(SchemaCode.DB, "dbo")

        fun read(target: SchemaCode): PlanNode =
            if (target == SchemaCode.DB) {
                PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table)).build()
            } else {
                PlanNode.newBuilder().setScan(ScanNode.newBuilder().setObject(entity)).build()
            }

        fun write(target: SchemaCode): PlanNode =
            PlanNode
                .newBuilder()
                .setRowWrites(
                    RowWrites.newBuilder().addRows(
                        RowWrite
                            .newBuilder()
                            .setTarget(if (target == SchemaCode.DB) table else entity)
                            .setOp(RowWriteOp.INSERT),
                    ),
                ).build()

        /** [identities] is what the answers of translate name, in turn, the last one for good. */
        class Services(
            private val lane: SchemaCode = SchemaCode.DB,
            private vararg val identities: String = arrayOf("m1"),
            private val named: Boolean = true,
        ) {
            val parses = mutableListOf<ParseRequest>()
            val looks = mutableListOf<PlanNode>()
            val dispatched = mutableListOf<DispatchRequest>()

            /** The first parse of this number fails once with this. */
            var failAt = -1
            var refuseLook = 0
            private var answers = 0

            private fun identity() = identities[minOf(answers++, identities.lastIndex)]

            val query =
                QueryServiceImpl(
                    TranslatorClient { r ->
                        parses += r
                        if (parses.size == failAt) throw StatusException(Status.UNAVAILABLE)
                        val source =
                            if (r.sourceLanguage == Language.REL_NODE) {
                                PlanNode.parseFrom(r.source.toByteArray(Charsets.ISO_8859_1))
                            } else {
                                PlanNode.getDefaultInstance()
                            }
                        val plan =
                            when {
                                source.hasProcedureCall() -> source
                                source.hasRowWrites() -> write(r.targetSchema)
                                else -> read(r.targetSchema)
                            }
                        ParseResponse
                            .newBuilder()
                            .setPlan(plan)
                            .setContext(r.context)
                            .setModelIdentity(identity())
                            .build()
                    },
                    TranslatorDetectClient {
                        DetectSchemaResponse
                            .newBuilder()
                            .setDecision(SchemaDecision.CONFIRMED)
                            .setEffectiveSchema(lane)
                            .setModelIdentity(identity())
                            .build()
                    },
                    TranslatorTranslateClient { error("nobody translates in one go") },
                    ValidatorClient { r ->
                        looks += r.plan
                        val answer = ValidateResponse.newBuilder().setContext(r.context)
                        if (named) answer.checkedModel = "look${looks.size}"
                        if (looks.size == refuseLook) {
                            answer.addMessages(
                                ResponseMessage.newBuilder().setSeverity(Severity.ERROR).setCode("access_denied"),
                            )
                        } else {
                            answer.plan = r.plan
                        }
                        if (r.plan.hasProcedureCall()) {
                            answer.contextBuilder.addUsedObjects(
                                ObjectRef.newBuilder().setKind("procedure").setQualifiedName("shop/s.p"),
                            )
                        }
                        answer.build()
                    },
                    DispatcherClient { r ->
                        dispatched += r
                        flowOf(
                            ResultBatch
                                .newBuilder()
                                .setIsFirst(true)
                                .setIsLast(true)
                                .setArrowIpc(ByteString.copyFromUtf8("rows"))
                                .build(),
                        )
                    },
                    CompiledPlanCache(10, Duration.ofMinutes(1)),
                    RetryPolicy(maxAttempts = 2, initialBackoffMillis = 1, multiplier = 1.0, jitterPercent = 0),
                    worlds = Worlds(mapOf("shop" to "shop")),
                    rowWritesPrincipals = setOf("ann"),
                )

            suspend fun run(request: RunRequest): List<String> =
                query
                    .run(request)
                    .toList()
                    .flatMap { it.messagesList }
                    .map { it.code }

            fun names() = dispatched.map { it.checkedModel }
        }

        val question =
            RunRequest
                .newBuilder()
                .setSource("SELECT id FROM note")
                .setSourceLanguage(Language.SQL)
                .setContext(PipelineContext.newBuilder().setUserId("ann"))
                .build()

        fun plan(
            plan: PlanNode,
            lane: SchemaCode = SchemaCode.ER,
        ): RunRequest =
            question
                .toBuilder()
                .setSource(String(plan.toByteArray(), Charsets.ISO_8859_1))
                .setSourceLanguage(Language.REL_NODE)
                .setSourceSchema(lane)
                .setWorld("shop")
                .build()

        "over tables: the name of the one look" {
            val s = Services()
            s.run(question).shouldBeEmpty()
            s.names() shouldBe listOf("look1")
        }

        "over entities: the name of the last look, the one whose plan is dispatched" {
            for (request in listOf(question, plan(read(SchemaCode.ER)))) {
                val s = Services(SchemaCode.ER)
                s.run(request).shouldBeEmpty()
                s.looks shouldBe listOf(read(SchemaCode.ER), read(SchemaCode.DB))
                s.names() shouldBe listOf("look2")
            }
        }

        "a kept plan is looked at again, and goes with the name of that look" {
            val s = Services()
            repeat(3) { s.run(question).shouldBeEmpty() }
            s.parses.size shouldBe 1
            s.names() shouldBe listOf("look1", "look2", "look3")
        }

        "rows written: the name of the last look" {
            val s = Services()
            s.run(plan(write(SchemaCode.ER))).shouldBeEmpty()
            s.looks shouldBe listOf(write(SchemaCode.ER), write(SchemaCode.DB))
            s.names() shouldBe listOf("look2")
        }

        "the model changes between the parses: the name of the look in the second try" {
            val s = Services(SchemaCode.ER, "m1", "m1", "m2")
            s.run(question).shouldBeEmpty()
            s.names() shouldBe listOf("look3")
            val w = Services(SchemaCode.ER, "m1", "m2")
            w.run(plan(write(SchemaCode.ER))).shouldBeEmpty()
            w.names() shouldBe listOf("look3")
        }

        "a procedure is called as before" {
            val call =
                PlanNode
                    .newBuilder()
                    .setProcedureCall(ProcedureCall.newBuilder().setConnection("shop").setProcedure("s.p"))
                    .build()
            val s = Services()
            s.run(plan(call)).shouldBeEmpty()
            s.dispatched.single().plan shouldBe call
            s.names() shouldBe listOf("")
        }

        "a validate that gives no name: dispatch gets none, and the question runs as before" {
            for (request in listOf(question, plan(write(SchemaCode.ER)))) {
                val s = Services(named = false)
                s.run(request).shouldBeEmpty()
                s.names() shouldBe listOf("")
            }
        }

        "a refused look dispatches nothing" {
            for (look in 1..2) {
                for (request in listOf(question, plan(write(SchemaCode.ER)))) {
                    val s = Services(SchemaCode.ER)
                    s.refuseLook = look
                    s.run(request) shouldBe listOf("access_denied")
                    s.dispatched.shouldBeEmpty()
                }
            }
        }

        "the first call of a question names no model, and each parse after it names the first answer's" {
            val s = Services(SchemaCode.ER)
            s.run(question)
            s.query.compile(question)
            s.parses.map { it.modelIdentity } shouldBe List(4) { "m1" }
            // These have no schema step, so the first parse is the first call.
            for (request in listOf(plan(read(SchemaCode.ER)), plan(write(SchemaCode.ER)))) {
                val p = Services(SchemaCode.ER)
                p.run(request)
                p.parses.map { it.modelIdentity } shouldBe listOf("", "m1")
            }
        }

        "the second try begins without a name, as a new question" {
            val s = Services(SchemaCode.ER, "m1", "m2")
            s.run(plan(read(SchemaCode.ER))).shouldBeEmpty()
            s.parses.map { it.modelIdentity } shouldBe listOf("", "m1", "", "m2")
        }

        "a parse that is repeated because translate was away names the same model again" {
            val s = Services(SchemaCode.ER)
            s.failAt = 2
            s.run(question).shouldBeEmpty()
            s.parses.map { it.modelIdentity } shouldBe listOf("m1", "m1", "m1")
        }

        "a translate that does not name its model is asked without a name" {
            val s = Services(SchemaCode.ER, "")
            s.run(question).shouldBeEmpty()
            s.parses.map { it.modelIdentity } shouldBe listOf("", "")
        }
    })
