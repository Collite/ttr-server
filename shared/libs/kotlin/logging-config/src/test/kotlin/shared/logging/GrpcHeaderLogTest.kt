// SPDX-License-Identifier: Apache-2.0
package shared.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.ContextInitializer
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.read.ListAppender
import io.grpc.ClientInterceptor
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.grpc.kotlin.ClientCalls
import io.grpc.kotlin.ServerCalls
import io.grpc.stub.MetadataUtils
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The value of a gRPC header never reaches a log.
 *
 * Two loggers can write it. gRPC's shaded Netty transport logs every HTTP/2 frame at DEBUG, on the server and on the
 * client, and the services' root level is DEBUG: each `logback.xml` has to quiet `io.grpc.netty.shaded`. And
 * [OutgoingCallLoggingInterceptor] logs the headers of a call it starts. Each case sends one call with a made-up bearer
 * over a real socket, under the `logback.xml` a service ships. A new service is covered as soon as it has the file.
 */
class GrpcHeaderLogTest :
    StringSpec({

        val root = File(System.getProperty("repoRoot"))
        val shipped =
            listOf("infra", "services", "tools", "workers")
                .flatMap {
                    root
                        .resolve(it)
                        .listFiles()
                        .orEmpty()
                        .toList()
                }.map { it.resolve("src/main/resources/logback.xml") }
                .filter { it.isFile }
                .associateBy { it.relativeTo(root).invariantSeparatorsPath.substringBefore("/src/") }
                .minus(NO_GRPC)

        "the services' files are found" {
            shipped.keys shouldContainAll listOf("services/metadata", "tools/query-mcp", "workers/worker-postgres")
        }

        "without a rule for the transport the bearer is in the log, on the server and on the client" {
            val writers =
                call { it.getLogger(Logger.ROOT_LOGGER_NAME).level = Level.DEBUG }
                    .filter { BEARER in it.formattedMessage }
                    .map { it.loggerName.substringAfterLast('.') }
                    .toSet()

            writers shouldBe setOf("NettyServerHandler", "NettyClientHandler")
        }

        shipped.toSortedMap().forEach { (service, logback) ->
            "$service: a bearer sent over gRPC is not in the log" {
                val events =
                    call { context ->
                        JoranConfigurator().also { it.context = context }.doConfigure(logback)
                    }

                events.filter { BEARER in it.formattedMessage }.map { it.loggerName }.shouldBeEmpty()
            }
        }

        "the log of an outgoing call names the headers and never shows a value" {
            val events =
                call(OutgoingCallLoggingInterceptor()) { it.getLogger("grpc.out").level = Level.DEBUG }
                    .filter { it.loggerName == "grpc.out.$METHOD" }

            events.shouldNotBeEmpty()
            events.single { "starting" in it.formattedMessage }.formattedMessage shouldContain "authorization"
            events.forEach { it.formattedMessage shouldNotContain BEARER }
        }
    }) {
    private companion object {
        const val METHOD = "test.Headers/Answer"
        const val BEARER = "made-up-bearer-value"

        /** Services without gRPC on their classpath: nothing there writes a frame. */
        val NO_GRPC = setOf("infra/health", "infra/identity")

        val UTF8 =
            object : MethodDescriptor.Marshaller<String> {
                override fun stream(value: String): InputStream = value.toByteArray().inputStream()

                override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
            }

        val ANSWER: MethodDescriptor<String, String> =
            MethodDescriptor
                .newBuilder(UTF8, UTF8)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(METHOD)
                .build()

        /** One call with the bearer, logging set up from nothing by [configure]: every event that passed the levels. */
        suspend fun call(
            vararg onChannel: ClientInterceptor,
            configure: (LoggerContext) -> Unit,
        ): List<ILoggingEvent> {
            val context = LoggerFactory.getILoggerFactory() as LoggerContext
            context.reset()
            val appender = ListAppender<ILoggingEvent>().also { it.context = context }
            try {
                context.getLogger(Logger.ROOT_LOGGER_NAME).level = Level.INFO
                configure(context)
                val rootLogger = context.getLogger(Logger.ROOT_LOGGER_NAME)
                rootLogger
                    .iteratorForAppenders()
                    .asSequence()
                    .filter { it is ConsoleAppender }
                    .toList()
                    .forEach(rootLogger::detachAppender)
                appender.start()
                rootLogger.addAppender(appender)
                exchange(onChannel.toList())
                return synchronized(appender) { appender.list.toList() }
            } finally {
                context.reset()
                ContextInitializer(context).autoConfig()
            }
        }

        private suspend fun exchange(onChannel: List<ClientInterceptor>) {
            val server =
                NettyServerBuilder
                    .forAddress(InetSocketAddress("127.0.0.1", 0))
                    .addService(
                        ServerServiceDefinition
                            .builder("test.Headers")
                            .addMethod(ServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, ANSWER) { it })
                            .build(),
                    ).build()
                    .start()
            val headers =
                Metadata().apply {
                    put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer $BEARER")
                }
            val channel =
                ManagedChannelBuilder
                    .forAddress("127.0.0.1", server.port)
                    .usePlaintext()
                    // the interceptor added last runs first: the bearer is attached before a call log sees the headers
                    .intercept(onChannel + MetadataUtils.newAttachHeadersInterceptor(headers))
                    .build()
            try {
                ClientCalls.unaryRpc(channel, ANSWER, "question") shouldBe "question"
            } finally {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
                server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
            }
        }
    }
}
