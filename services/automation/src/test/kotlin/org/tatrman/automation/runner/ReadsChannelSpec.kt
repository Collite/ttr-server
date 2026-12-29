// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import com.google.protobuf.ByteString
import com.typesafe.config.ConfigFactory
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Grpc
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.tatrman.automation.OpenedDoor
import org.tatrman.automation.SilentProxy
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The two connections of the door to `query`, against a real server: which request takes which, and what a break takes along. */
class ReadsChannelSpec :
    StringSpec({
        // By what a request asks for, the ports of the connections it came on.
        val ports = ConcurrentHashMap<String, MutableSet<Int>>()
        val under = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val hold = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        beforeEach { listOf(ports, under, hold).forEach { it.clear() } }

        val service =
            object : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
                private fun note(what: String) {
                    ports.computeIfAbsent(what) { ConcurrentHashMap.newKeySet() } += PEER.get()
                }

                override suspend fun compile(request: RunRequest): CompileResponse {
                    note(request.what())
                    return CompileResponse
                        .newBuilder()
                        .setPlan(PlanNode.getDefaultInstance())
                        .setErReads(ErReadScope.getDefaultInstance())
                        .build()
                }

                override fun run(request: RunRequest): Flow<ResultBatch> {
                    val what = request.what()
                    note(what)
                    return flow {
                        under[what]?.complete(Unit)
                        hold[what]?.await()
                        emit(batch(what))
                    }
                }
            }
        val server =
            NettyServerBuilder
                .forAddress(InetSocketAddress("127.0.0.1", 0))
                .addService(service)
                .intercept(Peer)
                .build()
                .start()
        afterSpec { server.shutdownNow() }

        fun opened(port: Int) = OpenedDoor(config(port), NO_TOKENS)

        "reads and calls of queries come on one connection, writes and calls of procedures on another" {
            opened(server.port).use {
                it.door.read(read)
                it.door.query(ask)
                it.door.write(write)
                it.door.call(call) shouldBe CallOutcome.Returned(0, emptyMap())
                it.door.call(call.copy(checkOnly = true))
            }
            ports.getValue("read") shouldHaveSize 1
            ports.getValue("procedure") shouldHaveSize 1
            ports.getValue("write") shouldBe ports.getValue("procedure")
            ports.getValue("read") shouldNotBe ports.getValue("procedure")
        }

        "both connections are closed with the door" {
            val opened = opened(server.port)
            opened.use { it.door.read(read) }
            shouldThrow<AutomationException> { opened.door.read(read) }
            shouldThrow<DoorWriteFailure> { opened.door.write(write) }
            ports.getValue("read") shouldHaveSize 1
            ports.containsKey("write") shouldBe false
        }

        "the reads' connection breaks, and a call that had arrived comes back with its answer" {
            listOf("read", "procedure").forEach {
                under[it] = CompletableDeferred()
                hold[it] = CompletableDeferred()
            }
            SilentProxy("127.0.0.1", server.port).use { proxy ->
                opened(proxy.localPort).use { opened ->
                    coroutineScope {
                        val reading =
                            async(Dispatchers.IO) { shouldThrow<AutomationException> { opened.door.read(read) } }
                        val calling = async(Dispatchers.IO) { opened.door.call(call) }
                        under.values.forEach { it.await() }
                        proxy.cut(ports.getValue("read").single())
                        reading.await()
                        hold.getValue("procedure").complete(Unit)
                        calling.await() shouldBe CallOutcome.Returned(0, emptyMap())
                    }
                }
            }
        }

        "nobody can be reached for a read, and a call is still sent and answered" {
            val gone = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            GrpcQueryRun("127.0.0.1:${server.port}", 1_000_000).use { query ->
                GrpcQueryRun("127.0.0.1:$gone", 1_000_000).use { reads ->
                    val door =
                        QueryDoor(
                            query,
                            mapOf("demo/erp_db" to "r"),
                            NO_TOKENS,
                            procedureRoutes = mapOf(PROCEDURE),
                            reads = reads,
                        )
                    shouldThrow<AutomationException> { door.read(read) }
                    door.call(call) shouldBe CallOutcome.Returned(0, emptyMap())
                }
            }
        }

        "on one connection for both the same break takes the call's answer with it" {
            listOf("read", "procedure").forEach {
                under[it] = CompletableDeferred()
                hold[it] = CompletableDeferred()
            }
            SilentProxy("127.0.0.1", server.port).use { proxy ->
                GrpcQueryRun("127.0.0.1:${proxy.localPort}", 1_000_000).use { one ->
                    val door =
                        QueryDoor(one, mapOf("demo/erp_db" to "r"), NO_TOKENS, procedureRoutes = mapOf(PROCEDURE))
                    coroutineScope {
                        val reading = async(Dispatchers.IO) { shouldThrow<AutomationException> { door.read(read) } }
                        val calling = async(Dispatchers.IO) { door.call(call) }
                        under.values.forEach { it.await() }
                        proxy.cut(ports.getValue("read").single())
                        reading.await()
                        calling.await().shouldBeInstanceOf<CallOutcome.NoAnswer>()
                    }
                }
            }
        }
    })

private val PEER: Context.Key<Int> = Context.key("peer")

/** Puts the port the request came from beside it. */
private object Peer : ServerInterceptor {
    override fun <Q, A> interceptCall(
        call: ServerCall<Q, A>,
        headers: Metadata,
        next: ServerCallHandler<Q, A>,
    ): ServerCall.Listener<Q> {
        val peer = call.attributes.get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) as InetSocketAddress
        return Contexts.interceptCall(Context.current().withValue(PEER, peer.port), call, headers, next)
    }
}

private val NO_TOKENS = ServiceTokens(emptyMap(), { error("no token is asked for") })
private val PROCEDURE = "demo/erp" to ProcedureRoute("erp-write", "erp-main")

private fun config(port: Int) =
    AutomationConfig.load(
        ConfigFactory
            .parseString(
                """
                automation.db.host = "pg"
                automation.door.queryUrl = "127.0.0.1:$port"
                automation.door.metadataUrl = "metadata:7212"
                automation.door.routes = "demo/erp_db=r"
                automation.door.writeRoutes = "demo/automation_db=w"
                automation.door.procedureRoutes = "demo/erp=erp-write/erp-main"
                automation.auth.jwksUrl = "http://keycloak:8080/certs"
                automation.auth.issuer = "https://id.example"
                """.trimIndent(),
            ).withFallback(ConfigFactory.parseResources("application.conf"))
            .resolve(),
        emptyMap(),
    )

private fun RunRequest.what(): String {
    if (source.startsWith("select")) return "read"
    return if (PlanNode.parseFrom(source.toByteArray(Charsets.ISO_8859_1)).hasProcedureCall()) "procedure" else "write"
}

private fun batch(what: String): ResultBatch {
    val table =
        when (what) {
            "procedure" -> Table(listOf(ManifestColumn("code", "int")), listOf(listOf(0L)))
            "write" ->
                Table(
                    listOf("seq" to "int", "rows_affected" to "bigint", "prior" to "text")
                        .map { (name, type) -> ManifestColumn(name, type) },
                    listOf(listOf(0L, 1L, null)),
                )
            else -> Table(listOf(ManifestColumn("n", "int")), listOf(listOf(1L)))
        }
    return ResultBatch
        .newBuilder()
        .setBatchRowCount(table.rows.size.toLong())
        .setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table)))
        .build()
}

private val IDENTITY =
    RunIdentity(Caller("s", "svc", emptySet(), TokenKind.SERVICE, "t"), RunAsRef.Caller, "svc", credential = null)
private val TIME: Duration = Duration.ofSeconds(20)

private val ask =
    DoorQuery(UUID.randomUUID(), "q", "demo", "erp_db", "select 1", emptyMap(), IDENTITY, "fp", 10, TIME)

private val read =
    DoorRead(
        run = UUID.randomUUID(),
        island = "verdict/part",
        world = "demo",
        storage = "erp_db",
        sql = "select 1",
        bindings = emptyMap(),
        identity = IDENTITY,
        modelFp = "fp",
        readCeiling = 10,
        columns = listOf(ManifestColumn("n", "int")),
        timeout = TIME,
    )

private val write =
    DoorWrite(
        UUID.randomUUID(),
        "decide",
        "demo",
        "automation_db",
        RowWrites.newBuilder().addRows(RowWrite.getDefaultInstance()).build(),
        emptyList(),
        IDENTITY,
        "fp",
        TIME,
    )

private val call =
    DoorCall(
        identity = IDENTITY,
        world = "demo",
        connection = "erp",
        procedure = "erp.release_order",
        args = emptyList(),
        outs = emptyList(),
        checkOnly = false,
        correlationId = "run/release",
        timeout = TIME,
    )
