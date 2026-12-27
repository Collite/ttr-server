// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.apache.arrow.vector.types.pojo.Schema
import org.slf4j.LoggerFactory
import org.tatrman.charon.endpoints.SeaweedEndpoint
import org.tatrman.transfer.v1.SeaweedBlob
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/** With which credentials the requests to the object store arrive. The client is the real one, the store a stand-in. */
class StoreCredentialsSpec :
    StringSpec({
        /** What arrived: the kind of the request, and its `Authorization` header or "none". */
        val arrived = ConcurrentHashMap<String, String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { call ->
            call.requestBody.use { it.readAllBytes() }
            val copy = call.requestHeaders.containsKey("x-amz-copy-source")
            val list =
                call.requestURI.query
                    .orEmpty()
                    .contains("list-type")
            val kind =
                if (copy) {
                    "COPY"
                } else if (list) {
                    "LIST"
                } else {
                    call.requestMethod
                }
            arrived[kind] = call.requestHeaders.getFirst("Authorization") ?: "none"
            val body =
                when (kind) {
                    "COPY" -> "<CopyObjectResult><ETag>e</ETag></CopyObjectResult>"
                    "LIST" -> "<ListBucketResult><Contents><Key>run/a</Key></Contents></ListBucketResult>"
                    else -> ""
                }
            if (kind == "HEAD") call.responseHeaders["Content-Length"] = "0"
            call.sendResponseHeaders(200, if (body.isEmpty()) -1 else body.length.toLong())
            call.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        beforeTest { arrived.clear() }
        afterSpec { server.stop(0) }

        fun config(
            access: String = "",
            secret: String = "",
            more: Map<String, Any> = emptyMap(),
        ): Config =
            ConfigFactory
                .parseMap(
                    mapOf(
                        "charon.s3.endpoint" to "http://127.0.0.1:${server.address.port}",
                        "charon.s3.access-key" to access,
                        "charon.s3.secret-key" to secret,
                    ) + more,
                ).withFallback(ConfigFactory.defaultReference())
                .withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve()

        val sdk = mapOf("charon.s3.sdk-credentials" to true)

        fun blob(key: String): SeaweedBlob =
            SeaweedBlob
                .newBuilder()
                .setBucket("b")
                .setKey(key)
                .setRetentionTag("short")
                .build()

        /** Every kind of request that charon sends to a store. */
        fun useStore(config: Config) =
            buildS3Client(config).use { client ->
                val store = SeaweedEndpoint(client)
                store.setLocation(blob("k"))
                store.commit(store.begin(Schema(emptyList())))
                store.open()?.close()
                store.describe(blob("k"))
                store.evict(blob("run/"))
            }

        "no key is configured: every kind of request goes to the store without credentials" {
            useStore(config())
            arrived.keys shouldContainExactlyInAnyOrder listOf("PUT", "COPY", "DELETE", "GET", "HEAD", "LIST")
            arrived.values.toSet() shouldBe setOf("none")
        }

        "keys of blanks only are no keys" {
            useStore(config(" ", "  "))
            arrived.values.toSet() shouldBe setOf("none")
        }

        "both keys: every request is signed with them" {
            useStore(config("the-key", "the-secret"))
            arrived.size shouldBe 6
            arrived.values.forEach { it shouldStartWith "AWS4-HMAC-SHA256 Credential=the-key/" }
        }

        "one key without the other is refused; the message names the settings, not the value" {
            listOf(config("the-key", ""), config("", "the-secret"), config("the-key", "", sdk)).forEach { config ->
                val refusal = shouldThrow<IllegalArgumentException> { buildS3Client(config).close() }.message.orEmpty()
                refusal shouldContain "CHARON_S3_ACCESS_KEY"
                refusal shouldContain "CHARON_S3_SECRET_KEY"
                refusal shouldNotContain "the-key"
                refusal shouldNotContain "the-secret"
            }
        }

        "sdk-credentials: the AWS SDK looks for the credentials itself" {
            // The first place it looks at, so nothing on the machine that runs the test matters.
            val found = mapOf("aws.accessKeyId" to "found-key", "aws.secretAccessKey" to "found-secret")
            val before = found.keys.associateWith { System.getProperty(it) }
            found.forEach { (name, value) -> System.setProperty(name, value) }
            try {
                useStore(config(more = sdk))
                arrived.values.forEach { it shouldStartWith "AWS4-HMAC-SHA256 Credential=found-key/" }
                arrived.clear()
                withClue("without the setting they are not looked for") {
                    useStore(config())
                    arrived.values.toSet() shouldBe setOf("none")
                }
            } finally {
                before.forEach { (name, value) ->
                    if (value == null) System.clearProperty(name) else System.setProperty(name, value)
                }
            }
        }

        "the SDK's own variables are there and not used: one warning names them and the setting, never a value" {
            val id = "AWS_ACCESS_KEY_ID" to "the-id"
            val key = "AWS_SECRET_ACCESS_KEY" to "the-secret"

            fun warnings(
                config: Config,
                vararg environment: Pair<String, String>,
            ): List<String> {
                val lines = ListAppender<ILoggingEvent>().apply { start() }
                val logger = LoggerFactory.getLogger("org.tatrman.charon.Application") as Logger
                logger.addAppender(lines)
                try {
                    buildS3Client(config, mapOf(*environment)).close()
                } finally {
                    logger.detachAppender(lines)
                }
                return lines.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            }

            val warning = warnings(config(), id, key).single()
            listOf(id.first, key.first, "CHARON_S3_SDK_CREDENTIALS=true", "unsigned").forEach {
                warning shouldContain it
            }
            warning shouldNotContain id.second
            warning shouldNotContain key.second
            warnings(config(), id).single() shouldNotContain key.first

            withClue("nothing is lost: no variables, blank ones, the SDK uses them, or charon has keys of its own") {
                warnings(config()) shouldBe emptyList()
                warnings(config(), id.first to "", key.first to " ") shouldBe emptyList()
                warnings(config(more = sdk), id, key) shouldBe emptyList()
                warnings(config("own", "own"), id, key) shouldBe emptyList()
            }
        }

        "sdk-credentials together with keys is refused: it is not clear which are meant" {
            shouldThrow<IllegalArgumentException> { buildS3Client(config("the-key", "the-secret", sdk)).close() }
                .message
                .orEmpty() shouldContain "CHARON_S3_SDK_CREDENTIALS"
        }
    })
