// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.google.protobuf.ByteString
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.ObjectRef
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureArg
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.ProcedureOut
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RowWindow
import org.tatrman.query.v1.RunRequest
import org.tatrman.query.world.Worlds
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.worker.v1.ExecutionReceipt
import org.tatrman.worker.v1.ResultBatch
import java.time.Duration

/** A procedure call through `Run` and `Compile`: unchanged, decided by validate, dispatched at most once. */
class ProcedureCallSpec :
    StringSpec({
        "Run sends the node on as it came, once, and passes the worker's batch on with its receipt" {
            val door = Door()
            door.service.run(request()).toList() shouldBe listOf(ANSWER)
            val sent = door.dispatched.single()
            sent.plan shouldBe procedure()
            sent.connectionId shouldBe "shop"
            val parse = door.parsed.single()
            parse.source shouldBe request().source
            parse.targetSchema shouldBe SchemaCode.DB
            // What validate decided on goes on: its roles and the objects it recorded, not what the caller sent.
            sent.context.authRolesList shouldBe listOf("releaser", "enriched")
            sent.context.usedObjectsList shouldBe listOf(granted())
            val validate = door.validated.single()
            validate.options.applySecurity shouldBe true
            validate.options.enforceTopN shouldBe false
            validate.context.authRolesList shouldBe listOf("releaser")
            door.service.activeRunCount shouldBe 0
        }

        "Compile gives the node back and reaches no dispatch" {
            val door = Door()
            val answer = door.service.compile(request())
            answer.plan shouldBe procedure()
            answer.messagesList.shouldBeEmpty()
            door.dispatched.shouldBeEmpty()
        }

        "the principals of row writes are not asked for" {
            // The service here has the empty default, which refuses every row write.
            Door().service.run(request()).toList() shouldBe listOf(ANSWER)
        }

        "a denial is PERMISSION_DENIED with validate's reason, the same on Run and on Compile, asked for once" {
            val door = Door(validate = { throw Status.PERMISSION_DENIED.withDescription("no rule").asException() })
            val run = shouldThrow<StatusException> { door.service.run(request()).toList() }
            val compile = shouldThrow<StatusException> { door.service.compile(request()) }
            for (denied in listOf(run, compile)) {
                denied.status.code shouldBe Status.Code.PERMISSION_DENIED
                denied.status.description shouldBe "no rule"
            }
            door.validated.size shouldBe 2
            door.dispatched.shouldBeEmpty()
            door.service.activeRunCount shouldBe 0
        }

        "every refusal of query's own is a message with a code, and nothing is dispatched" {
            val other = procedure("sales.other")
            val unavailable = Status.UNAVAILABLE.asException()
            val window = RowWindow.newBuilder().setLimit(5)
            val parameter = ParameterBinding.newBuilder().setName("p")

            fun validated(plan: PlanNode) = Door(validate = { ValidateResponse.newBuilder().setPlan(plan).build() })

            val cases =
                listOf(
                    Triple("procedure_plan_changed", Door(parse = { parsed(other) }), request()),
                    Triple("procedure_plan_changed", validated(other), request()),
                    Triple("procedure_plan_changed", validated(PlanNode.getDefaultInstance()), request()),
                    Triple("procedure_request_invalid", Door(), request { setRowWindow(window) }),
                    Triple(
                        "procedure_request_invalid",
                        Door(),
                        request { setAllowedErReads(ErReadScope.getDefaultInstance()) },
                    ),
                    Triple("procedure_request_invalid", Door(), request { contextBuilder.addParameters(parameter) }),
                    Triple("identity", Door(), request { contextBuilder.setUserId("") }),
                    Triple("unknown_world", Door(), request { setWorld("nowhere") }),
                    Triple("translator_unavailable", Door(parse = { throw unavailable }), request()),
                    Triple("validator_unavailable", Door(validate = { throw unavailable }), request()),
                    Triple("validator_unavailable", Door(validate = { error("broken") }), request()),
                    Triple(
                        "translator_says",
                        Door(parse = { ParseResponse.newBuilder().addMessages(refusal("translator_says")).build() }),
                        request(),
                    ),
                    Triple(
                        "validate_says",
                        Door(
                            validate = { ValidateResponse.newBuilder().addMessages(refusal("validate_says")).build() },
                        ),
                        request(),
                    ),
                    Triple("access_denied", Door(protectedIngress = true), request()),
                )
            for ((code, door, request) in cases) {
                withClue(code) {
                    val batch =
                        door.service
                            .run(request)
                            .toList()
                            .single()
                    batch.messagesList.single().code shouldBe code
                    val compiled = door.service.compile(request)
                    compiled.hasPlan() shouldBe false
                    compiled.messagesList.single().code shouldBe code
                    door.dispatched.shouldBeEmpty()
                    door.service.activeRunCount shouldBe 0
                }
            }
        }

        "a service without worlds sends the call on without a connection" {
            val door = Door(worlds = Worlds.NONE)
            door.service.run(request { clearWorld() }).toList() shouldBe listOf(ANSWER)
            door.dispatched.single().connectionId shouldBe ""
        }

        "a procedure is not called on the connection of a scoped read, by the node or by the world" {
            for (scoped in listOf("shop", "shop-db")) {
                val door = Door(worlds = Worlds(mapOf("shop-world" to "shop-db")), scopedConnection = scoped)
                door.service
                    .compile(request())
                    .messagesList
                    .single()
                    .code shouldBe "access_denied"
                door.parsed.shouldBeEmpty()
            }
        }

        "a changed plan is refused with the step that changed it and without the value of an argument" {
            val answer: CompileResponse =
                Door(parse = { parsed(procedure("sales.other")) }).service.compile(request())
            val text = answer.messagesList.single().humanMessage
            text shouldContain "translate"
            text shouldNotContain SECRET
        }

        "without validate's grant for this very call nothing is dispatched, and it is a message" {
            // What a validate that does not know the node answers: the plan and the context as they came.
            val echo = Door(validate = { answer(it.plan, it.context) })
            val another = Door(validate = { answer(it.plan, it.context, granted("shop/sales.other")) })
            val elsewhere = Door(validate = { answer(it.plan, it.context, granted("shop2/sales.release_order")) })
            val table = Door(validate = { answer(it.plan, it.context, granted().toBuilder().setKind("table").build()) })
            val brought = request { contextBuilder.addUsedObjects(granted()) }
            for ((door, request) in listOf(
                echo to request(),
                echo to brought,
                another to request(),
                elsewhere to request(),
                table to request(),
            )) {
                val batch =
                    door.service
                        .run(request)
                        .toList()
                        .single()
                batch.messagesList.single().code shouldBe "procedure_not_decided"
                batch.toString() shouldNotContain SECRET
                val compiled = door.service.compile(request)
                compiled.hasPlan() shouldBe false
                compiled.messagesList.single().code shouldBe "procedure_not_decided"
                door.dispatched.shouldBeEmpty()
            }
            echo.validated.forEach { it.context.usedObjectsList.shouldBeEmpty() }
        }

        "a dispatch that ends in a status stays a status and is not tried again" {
            for (code in listOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.INTERNAL)) {
                val door = Door(dispatch = { flow { throw code.toStatus().asException() } })
                shouldThrow<StatusException> { door.service.run(request()).toList() }.status.code shouldBe code
                door.dispatched.size shouldBe 1
                door.service.activeRunCount shouldBe 0
            }
        }

        "a dispatcher's refusal reaches the caller as its message" {
            val refused = ResultBatch.newBuilder().addMessages(refusal("no_procedure_worker")).build()
            Door(dispatch = { flowOf(refused) }).service.run(request()).toList() shouldBe listOf(refused)
        }
    })

private const val SECRET = "order-4711"

private val ANSWER: ResultBatch =
    ResultBatch
        .newBuilder()
        .setArrowIpc(ByteString.copyFromUtf8("one row"))
        .setIsFirst(true)
        .setIsLast(true)
        .setReceipt(ExecutionReceipt.newBuilder().setConnectionId("shop").setStatement("CALL ..."))
        .build()

private fun procedure(name: String = "sales.release_order"): PlanNode =
    PlanNode
        .newBuilder()
        .setProcedureCall(
            ProcedureCall
                .newBuilder()
                .setConnection("shop")
                .setProcedure(name)
                .addArgs(
                    ProcedureArg.newBuilder().setName("p_order").setValue(Literal.newBuilder().setStringValue(SECRET)),
                ).addOuts(ProcedureOut.newBuilder().setName("released_at").setType("datetime"))
                .setCodeOut("result_code"),
        ).build()

private fun request(change: RunRequest.Builder.() -> Unit = {}): RunRequest =
    RunRequest
        .newBuilder()
        .setSourceLanguage(Language.REL_NODE)
        .setSourceSchema(SchemaCode.DB)
        .setSource(procedure().toByteArray().toString(Charsets.ISO_8859_1))
        .setWorld("shop-world")
        .setContext(
            PipelineContext
                .newBuilder()
                .setUserId("eva")
                .addAuthRoles("releaser")
                .setCorrelationId("c-1"),
        ).apply(change)
        .build()

private fun refusal(code: String): ResponseMessage.Builder =
    ResponseMessage.newBuilder().setSeverity(Severity.ERROR).setCode(code)

private fun parsed(plan: PlanNode): ParseResponse = ParseResponse.newBuilder().setPlan(plan).build()

/** The record of a grant, as validate leaves it in the context. */
private fun granted(name: String = "shop/sales.release_order"): ObjectRef =
    ObjectRef
        .newBuilder()
        .setSchemaCode(SchemaCode.DB)
        .setKind("procedure")
        .setQualifiedName(name)
        .build()

private fun answer(
    plan: PlanNode,
    context: PipelineContext,
    vararg used: ObjectRef,
): ValidateResponse =
    ValidateResponse
        .newBuilder()
        .setPlan(plan)
        .setContext(context.toBuilder().addAllUsedObjects(used.asList()))
        .build()

/** The service over fakes that keep what they were asked. */
private class Door(
    parse: (ParseRequest) -> ParseResponse = {
        parsed(PlanNode.parseFrom(it.source.toByteArray(Charsets.ISO_8859_1)))
    },
    validate: (ValidateRequest) -> ValidateResponse = {
        answer(
            it.plan,
            it.context
                .toBuilder()
                .addAuthRoles("enriched")
                .build(),
            granted(),
        )
    },
    dispatch: (DispatchRequest) -> Flow<ResultBatch> = { flowOf(ANSWER) },
    protectedIngress: Boolean = false,
    worlds: Worlds = Worlds(mapOf("shop-world" to "shop")),
    scopedConnection: String? = null,
) {
    val parsed = mutableListOf<ParseRequest>()
    val validated = mutableListOf<ValidateRequest>()
    val dispatched = mutableListOf<DispatchRequest>()

    val service =
        QueryServiceImpl(
            TranslatorClient { r -> parsed.add(r).let { parse(r) } },
            TranslatorDetectClient { error("a plan is not SQL") },
            TranslatorTranslateClient { error("a procedure has no SQL") },
            ValidatorClient { r -> validated.add(r).let { validate(r) } },
            DispatcherClient { r -> dispatched.add(r).let { dispatch(r) } },
            CompiledPlanCache(10, Duration.ofMinutes(1)),
            RetryPolicy(maxAttempts = 2, initialBackoffMillis = 1),
            worlds = worlds,
            scopedReadAccess = scopedConnection?.let(::scopedReads),
            protectedIngress = protectedIngress,
        )
}

private fun scopedReads(connection: String) =
    ScopedReadAccess(
        world = "scoped-world",
        connection = connection,
        relation = "reporting.documents",
        forbiddenRelation = "storage.documents",
        readerSubject = "reader",
        readerRole = "reader-role",
        verifier = { error("no token is asked for") },
    )
