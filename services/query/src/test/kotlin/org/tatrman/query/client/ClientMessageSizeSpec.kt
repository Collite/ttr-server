// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.client

import com.google.protobuf.ByteString
import com.google.protobuf.Message
import com.google.protobuf.UnknownFieldSet
import com.typesafe.config.Config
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
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.dispatch.v1.DispatchServiceGrpcKt
import org.tatrman.meta.v1.GetQueryRequest
import org.tatrman.meta.v1.GetQueryResponse
import org.tatrman.meta.v1.MetadataServiceGrpcKt
import org.tatrman.query.pickDispatcherClient
import org.tatrman.query.pickTranslatorClient
import org.tatrman.query.pickValidatorClient
import org.tatrman.query.savedQueryClient
import org.tatrman.translate.v1.DetectSchemaRequest
import org.tatrman.translate.v1.DetectSchemaResponse
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translate.v1.TranslateResponse
import org.tatrman.translate.v1.TranslateServiceGrpcKt
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidateServiceGrpcKt
import org.tatrman.worker.v1.ResultBatch
import java.net.InetSocketAddress

/** Every client of the service, as it is built from the service's own configuration, takes an answer of its limit. */
class ClientMessageSizeSpec :
    StringSpec({
        val answers = Answers()
        val server =
            NettyServerBuilder
                .forAddress(InetSocketAddress("127.0.0.1", 0))
                .apply { answers.services.forEach(::addService) }
                .build()
                .start()
        afterSpec { server.shutdownNow() }

        fun config(limit: Int? = null): Config {
            val here =
                listOf("translate", "validate", "dispatch", "metadata").joinToString("\n") {
                    "$it { host = \"127.0.0.1\", port = ${server.port} }"
                }
            return ConfigFactory
                .parseString(here + limit?.let { "\ngrpc.max-message-size-bytes = $it" }.orEmpty())
                .withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve()
        }

        /** The size of what each client got, by its call. */
        val calls: Map<String, suspend (Config) -> Message> =
            mapOf(
                "parse" to { c -> pickTranslatorClient(c, false).open { it.parse(ParseRequest.getDefaultInstance()) } },
                "detect" to { c ->
                    pickTranslatorClient(c, false).open {
                        (it as TranslatorDetectClient).detect(DetectSchemaRequest.getDefaultInstance())
                    }
                },
                "translate" to { c ->
                    pickTranslatorClient(c, false).open {
                        (it as TranslatorTranslateClient).translate(TranslateRequest.getDefaultInstance())
                    }
                },
                "validate" to { c ->
                    pickValidatorClient(c, false).open { it.validate(ValidateRequest.getDefaultInstance()) }
                },
                "dispatch" to { c ->
                    pickDispatcherClient(c, false).open { it.dispatch(DispatchRequest.getDefaultInstance()).single() }
                },
                "getQuery" to { c -> savedQueryClient(c).open { it.getQuery(GetQueryRequest.getDefaultInstance()) } },
            )

        for ((name, call) in calls) {
            "$name: an answer over the library's 4 MiB passes with the packaged configuration" {
                answers.size = 4 * 1024 * 1024 + 1
                call(config()).serializedSize shouldBe answers.size
            }

            "$name: the configured limit passes, and one byte more is refused" {
                answers.size = 100_000
                call(config(100_000)).serializedSize shouldBe 100_000
                answers.size = 100_001
                val refused = Status.fromThrowable(shouldThrowAny { call(config(100_000)) })
                withClue("$refused") {
                    refused.code shouldBe Status.Code.RESOURCE_EXHAUSTED
                    refused.description.orEmpty() shouldContain "100001"
                }
            }
        }
    })

private suspend fun <C : Any, R> C.open(use: suspend (C) -> R): R =
    try {
        use(this)
    } finally {
        (this as AutoCloseable).close()
    }

private class Answers {
    @Volatile var size = 0

    val services =
        listOf(
            object : TranslateServiceGrpcKt.TranslateServiceCoroutineImplBase() {
                override suspend fun parseToRelNode(request: ParseRequest) =
                    of(ParseResponse.getDefaultInstance(), size)

                override suspend fun detectSourceSchema(request: DetectSchemaRequest) =
                    of(DetectSchemaResponse.getDefaultInstance(), size)

                override suspend fun translate(request: TranslateRequest) =
                    of(TranslateResponse.getDefaultInstance(), size)
            },
            object : ValidateServiceGrpcKt.ValidateServiceCoroutineImplBase() {
                override suspend fun validate(request: ValidateRequest) =
                    of(ValidateResponse.getDefaultInstance(), size)
            },
            object : DispatchServiceGrpcKt.DispatchServiceCoroutineImplBase() {
                override fun dispatch(request: DispatchRequest) =
                    flow { emit(of(ResultBatch.getDefaultInstance(), size)) }
            },
            object : MetadataServiceGrpcKt.MetadataServiceCoroutineImplBase() {
                override suspend fun getQuery(request: GetQueryRequest) =
                    of(GetQueryResponse.getDefaultInstance(), size)
            },
        )
}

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
