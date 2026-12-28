// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dispatch.grpc

import com.google.protobuf.ByteString
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.net.InetSocketAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.dispatch.client.GrpcWorkerClient
import org.tatrman.dispatch.client.WorkerClient
import org.tatrman.dispatch.registry.WorkerEntry
import org.tatrman.dispatch.registry.WorkerRegistry
import org.tatrman.dispatch.sticky.StickyRegistry
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.dispatch.v1.DispatchServiceGrpcKt
import org.tatrman.dispatch.v1.WorkerHealthStatus
import org.tatrman.dispatch.world.WorldConfig
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.LimitOffsetNode
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SubqueryExpression
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.UnionNode
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.GetCapabilitiesResponse
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.worker.v1.WorkerServiceGrpcKt
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * A stored procedure through dispatch. A message in the answer says that nothing of the call stayed; when that is not
 * known the call ends with a gRPC status.
 */
class ProcedureCallDispatchSpec :
    StringSpec({
        "the call goes unchanged to the worker that reports its connection for procedures" {
            val reader = Worker("reader:1", connections = listOf("writer"))
            val executes = Worker("writer:1", connections = listOf("writer"), procedures = listOf("writer"))
            val out = service(reader, executes).dispatch(request()).toList().single()

            out.messagesList.shouldBeEmpty()
            out.batchRowCount shouldBe 1L
            out.receipt.dispatchTarget shouldBe "writer:1"
            out.context.warningsList.map { it.code } shouldBe listOf("routing_decision")
            reader.received.shouldBeEmpty()
            val sent = executes.received.single()
            sent.plan shouldBe procedure()
            sent.connectionId shouldBe "writer"
            sent.context.userId shouldBe "clerk"
        }

        "a session does not pin a procedure call, and a pinned session does not steer it" {
            val sticky = StickyRegistry()
            sticky.recordSticky("s-1", "gone:1")
            val executes =
                Worker("writer:1", listOf("writer"), procedures = listOf("writer"), stateful = true)
            val out =
                service(executes, sticky = sticky)
                    .dispatch(
                        request().toBuilder().setContext(PipelineContext.newBuilder().setSessionId("s-1")).build(),
                    ).toList()
                    .single()
            out.messagesList.shouldBeEmpty()
            sticky.findSticky("s-1") shouldBe "gone:1"
        }

        "no healthy worker that reports the connection for procedures is no_procedure_worker" {
            val reader = Worker("reader:1", connections = listOf("writer"))
            val other = Worker("other:1", connections = listOf("other"), procedures = listOf("other"))
            val sick =
                Worker(
                    "sick:1",
                    connections = listOf("writer"),
                    procedures = listOf("writer"),
                    health = WorkerHealthStatus.DEGRADED,
                )
            service(reader, other, sick).dispatch(request()).toList().refusal() shouldBe "no_procedure_worker"
            (reader.received + other.received + sick.received).shouldBeEmpty()
        }

        "a call that names no connection, or another one than the request's, is refused before any worker" {
            val worker = Worker("writer:1", listOf("writer", "other"), procedures = listOf("writer", "other"))
            val dispatch = service(worker)
            for (blank in listOf("", " ")) {
                dispatch.dispatch(request(procedure(connection = blank))).toList().refusal() shouldBe
                    "procedure_connection_missing"
            }
            dispatch.dispatch(request(connection = "other")).toList().refusal() shouldBe
                "procedure_connection_mismatch"
            // The world's default stands for a request that names none, as for every other plan.
            dispatch.dispatch(request(connection = "")).toList().refusal() shouldBe "procedure_connection_mismatch"
            worker.received.shouldBeEmpty()

            dispatch
                .dispatch(request(procedure(connection = "read-default"), connection = ""))
                .toList()
                .refusal() shouldBe "no_procedure_worker"
        }

        "a call under another node is refused, wherever it hides" {
            val worker =
                Worker("writer:1", listOf("writer", "read-default"), procedures = listOf("writer", "read-default"))
            val scan =
                PlanNode
                    .newBuilder()
                    .setTableScan(TableScanNode.newBuilder().setTable(QualifiedName.newBuilder().setName("orders")))
                    .build()
            val subquery =
                Expression
                    .newBuilder()
                    .setSubquery(SubqueryExpression.newBuilder().setSubquery(procedure()))
                    .build()
            val nested =
                listOf(
                    PlanNode.newBuilder().setLimitOffset(LimitOffsetNode.newBuilder().setInput(procedure())).build(),
                    PlanNode
                        .newBuilder()
                        .setFilter(FilterNode.newBuilder().setInput(scan).setCondition(subquery))
                        .build(),
                    PlanNode
                        .newBuilder()
                        .setUnion(UnionNode.newBuilder().addInputs(scan).addInputs(procedure()))
                        .build(),
                )
            for (plan in nested) {
                service(worker).dispatch(request(plan)).toList().refusal() shouldBe "procedure_shape"
            }
            worker.received.shouldBeEmpty()
        }

        "a dispatcher with a protected connection refuses the call" {
            val worker = Worker("writer:1", listOf("writer"), procedures = listOf("writer"))
            service(worker, protectedConnection = "writer").dispatch(request()).toList().refusal() shouldBe
                "access_denied"
            worker.received.shouldBeEmpty()
        }

        "the worker's own message is passed on as it came" {
            val failed =
                ResultBatch
                    .newBuilder()
                    .setIsFirst(true)
                    .setIsLast(true)
                    .addMessages(
                        ResponseMessage
                            .newBuilder()
                            .setSeverity(Severity.ERROR)
                            .setCode("procedure_failed")
                            .setTargetCode("SP001"),
                    ).build()
            val worker = Worker("writer:1", listOf("writer"), procedures = listOf("writer")) { flowOf(failed) }
            val message =
                service(worker)
                    .dispatch(request())
                    .toList()
                    .single()
                    .messagesList
                    .single()
            message.code shouldBe "procedure_failed"
            message.targetCode shouldBe "SP001"
        }

        "a broken worker stream is a status and never a message, and no second worker is tried" {
            for (cause in listOf(
                Status.UNAVAILABLE.withDescription("connection reset").asException(),
                Status.PERMISSION_DENIED.withDescription("a proxy between the two").asException(),
                IllegalStateException("no idea"),
            )) {
                val first = Worker("a:1", listOf("writer"), procedures = listOf("writer")) { flow { throw cause } }
                val second = Worker("b:1", listOf("writer"), procedures = listOf("writer")) { flow { throw cause } }
                val status =
                    shouldThrow<StatusException> { service(first, second).dispatch(request()).toList() }.status
                // One code for all: a denial is the policy's word alone, and nobody knows what stayed.
                status.code shouldBe Status.Code.UNAVAILABLE
                (first.received + second.received).size shouldBe 1
            }
        }

        "a worker that dies during the call gives dispatch's caller a status, over real connections" {
            val started = CompletableDeferred<Unit>()
            val dying =
                NettyServerBuilder
                    .forAddress(InetSocketAddress("127.0.0.1", 0))
                    .addService(
                        object : WorkerServiceGrpcKt.WorkerServiceCoroutineImplBase() {
                            override fun execute(request: ExecuteRequest): Flow<ResultBatch> =
                                flow {
                                    started.complete(Unit)
                                    awaitCancellation()
                                }
                        },
                    ).build()
                    .start()
            val client = GrpcWorkerClient("127.0.0.1:${dying.port}", 4 * 1024 * 1024)
            val worker =
                Worker("127.0.0.1:${dying.port}", listOf("writer"), procedures = listOf("writer"), client = client)
            val dispatch =
                NettyServerBuilder
                    .forAddress(InetSocketAddress("127.0.0.1", 0))
                    .addService(service(worker))
                    .build()
                    .start()
            val channel = ManagedChannelBuilder.forAddress("127.0.0.1", dispatch.port).usePlaintext().build()
            try {
                val stub = DispatchServiceGrpcKt.DispatchServiceCoroutineStub(channel)
                val status =
                    withTimeout(20.seconds) {
                        coroutineScope {
                            val answer = async(Dispatchers.IO) { runCatching { stub.dispatch(request()).toList() } }
                            started.await()
                            dying.shutdownNow()
                            answer.await()
                        }
                    }.exceptionOrNull() as StatusException
                status.status.code shouldBe Status.Code.UNAVAILABLE
                status.status.description.orEmpty() shouldContain "procedure_call"
            } finally {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
                dispatch.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
                dying.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
                client.close()
            }
        }

        "a changed report is taken over at the next poll" {
            val worker = Worker("writer:1", listOf("writer"))
            val registry = WorkerRegistry().apply { seed(listOf(worker.entry())) }
            registry.lookupForProcedures("writer").shouldBeEmpty()
            registry.recordSuccess("writer:1", capabilities(listOf("writer"), listOf("writer")))
            registry.lookupForProcedures("writer").map { it.endpoint } shouldContain "writer:1"
            registry.recordSuccess("writer:1", capabilities(listOf("writer")))
            registry.lookupForProcedures("writer").shouldBeEmpty()
        }
    })

private fun procedure(connection: String = "writer"): PlanNode =
    PlanNode
        .newBuilder()
        .setProcedureCall(
            ProcedureCall
                .newBuilder()
                .setConnection(connection)
                .setProcedure("sales.release_order")
                .setCodeOut("result_code"),
        ).build()

private fun request(
    plan: PlanNode = procedure(),
    connection: String = "writer",
): DispatchRequest =
    DispatchRequest
        .newBuilder()
        .setPlan(plan)
        .setConnectionId(connection)
        .setContext(PipelineContext.newBuilder().setUserId("clerk"))
        .build()

private fun service(
    vararg workers: Worker,
    sticky: StickyRegistry = StickyRegistry(),
    protectedConnection: String? = null,
): DispatchServiceImpl =
    DispatchServiceImpl(
        WorkerRegistry().apply { seed(workers.map { it.entry() }) },
        sticky,
        WorldConfig(defaultConnection = "read-default", patterns = emptyList()),
        protectedConnection = protectedConnection,
    )

private fun List<ResultBatch>.refusal(): String {
    val batch = single()
    batch.isFirst shouldBe true
    batch.isLast shouldBe true
    batch.arrowIpc.isEmpty shouldBe true
    val message = batch.messagesList.single()
    message.severity shouldBe Severity.ERROR
    return message.code
}

private fun capabilities(
    connections: List<String>,
    procedures: List<String> = emptyList(),
    stateful: Boolean = false,
): GetCapabilitiesResponse =
    GetCapabilitiesResponse
        .newBuilder()
        .addAllSupportedConnections(connections)
        .addAllProcedureConnections(procedures)
        .setSupportsStatefulSessions(stateful)
        .build()

/** One worker that records what reaches it. */
private class Worker(
    private val endpoint: String,
    connections: List<String>,
    procedures: List<String> = emptyList(),
    stateful: Boolean = false,
    private val health: WorkerHealthStatus = WorkerHealthStatus.HEALTHY,
    private val client: WorkerClient? = null,
    private val answer: () -> Flow<ResultBatch> = { flowOf(oneRow()) },
) : WorkerClient {
    val received = mutableListOf<ExecuteRequest>()
    private val capabilities = capabilities(connections, procedures, stateful)

    fun entry() = WorkerEntry(endpoint, "postgres", client ?: this, capabilities, health, null, 0)

    override suspend fun getCapabilities(): GetCapabilitiesResponse = capabilities

    override fun execute(request: ExecuteRequest): Flow<ResultBatch> {
        received += request
        return answer()
    }

    override fun close() = Unit
}

private fun oneRow(): ResultBatch =
    ResultBatch
        .newBuilder()
        .setIsFirst(true)
        .setIsLast(true)
        .setArrowIpc(ByteString.copyFromUtf8("row"))
        .setBatchRowCount(1)
        .build()
