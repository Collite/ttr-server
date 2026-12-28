// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dispatch.client

import com.google.protobuf.ByteString
import com.google.protobuf.Message
import com.google.protobuf.UnknownFieldSet
import com.typesafe.config.ConfigFactory
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.single
import org.tatrman.dispatch.config.WorkerConfigLoader
import org.tatrman.dispatch.grpc.DispatchServiceImpl
import org.tatrman.dispatch.openWorkerClients
import org.tatrman.dispatch.registry.WorkerEntry
import org.tatrman.dispatch.registry.WorkerRegistry
import org.tatrman.dispatch.sticky.StickyRegistry
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.dispatch.v1.WorkerHealthStatus
import org.tatrman.dispatch.world.WorldConfig
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.GetCapabilitiesRequest
import org.tatrman.worker.v1.GetCapabilitiesResponse
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.worker.v1.WorkerServiceGrpcKt
import java.net.InetSocketAddress

/** The client of every worker, as it is built from the service's own configuration, takes an answer of its limit. */
class WorkerClientMessageSizeSpec :
    StringSpec({
        var size = 0
        val worker =
            object : WorkerServiceGrpcKt.WorkerServiceCoroutineImplBase() {
                override suspend fun getCapabilities(request: GetCapabilitiesRequest) =
                    of(GetCapabilitiesResponse.getDefaultInstance(), size)

                override fun execute(request: ExecuteRequest) =
                    flow { emit(of(ResultBatch.getDefaultInstance(), size)) }
            }
        val servers =
            List(2) {
                NettyServerBuilder
                    .forAddress(InetSocketAddress("127.0.0.1", 0))
                    .addService(worker)
                    .build()
                    .start()
            }
        afterSpec { servers.forEach { it.shutdownNow() } }

        /** Each of two workers is asked by its own client. */
        suspend fun answered(
            limit: Int?,
            call: suspend (WorkerClient) -> Message,
        ): List<Result<Int>> {
            val slots = servers.joinToString { "{ endpoint = \"127.0.0.1:${it.port}\", role-hint = w }" }
            val config =
                ConfigFactory
                    .parseString(
                        "dispatch.workers = [$slots]" +
                            limit?.let { "\ngrpc.max-message-size-bytes = $it" }.orEmpty(),
                    ).withFallback(ConfigFactory.parseResources("application.conf"))
                    .resolve()
            val clients = openWorkerClients(config, WorkerConfigLoader.load(config))
            clients.size shouldBe 2
            return clients.values.map { client -> client.use { runCatching { call(it).serializedSize } } }
        }

        "an answer over the limit reaches the caller as the status and the library's words, in one text" {
            size = 100_001
            val endpoint = "127.0.0.1:${servers.first().port}"
            GrpcWorkerClient(endpoint, 100_000).use { client ->
                val capabilities = GetCapabilitiesResponse.newBuilder().addSupportedConnections("w").build()
                val entry =
                    WorkerEntry(endpoint, "postgres", client, capabilities, WorkerHealthStatus.HEALTHY, null, 0)
                val dispatch =
                    DispatchServiceImpl(
                        WorkerRegistry().apply { seed(listOf(entry)) },
                        StickyRegistry(),
                        WorldConfig(defaultConnection = "w", patterns = emptyList()),
                    )
                val said =
                    dispatch
                        .dispatch(DispatchRequest.newBuilder().setConnectionId("w").build())
                        .single()
                        .messagesList
                        .single()
                said.code shouldBe "worker_stream_failed"
                // A service in front of this one tells by it that another call would meet the same.
                said.humanMessage shouldBe
                    "RESOURCE_EXHAUSTED: gRPC message exceeds maximum size 100000: 100001"
            }
        }

        val calls: Map<String, suspend (WorkerClient) -> Message> =
            mapOf(
                "getCapabilities" to { it.getCapabilities() },
                "execute" to { it.execute(ExecuteRequest.getDefaultInstance()).single() },
            )
        for ((name, call) in calls) {
            "$name: an answer over the library's 4 MiB passes with the packaged configuration" {
                size = 4 * 1024 * 1024 + 1
                answered(null, call).forEach { it.getOrThrow() shouldBe size }
            }

            "$name: the configured limit passes, and one byte more is refused" {
                size = 100_000
                answered(size, call).forEach { it.getOrThrow() shouldBe size }
                size = 100_001
                answered(100_000, call).forEach { answer ->
                    val refused = Status.fromThrowable(shouldThrowAny { answer.getOrThrow() })
                    withClue("$refused") {
                        refused.code shouldBe Status.Code.RESOURCE_EXHAUSTED
                        refused.description.orEmpty() shouldContain "100001"
                    }
                }
            }
        }
    })

/** [size] bytes on the wire; the filling is a field that the reader does not know. */
private fun <M : Message> of(
    empty: M,
    size: Int,
): M {
    var filling = size
    while (true) {
        val field = UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFrom(ByteArray(filling)))
        val unknown = UnknownFieldSet.newBuilder().addField(FILLING, field.build()).build()

        @Suppress("UNCHECKED_CAST")
        val message = empty.toBuilder().setUnknownFields(unknown).build() as M
        if (message.serializedSize == size) return message
        filling += size - message.serializedSize
    }
}

private const val FILLING = 1000
