// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** What the gateway is asked and what becomes of its answers, against a gateway that gives the answers it is told to. */
class LlmGatewaySpec :
    StringSpec({
        "a call is asked as the gateway takes it, with nobody's name" {
            Gateway().use { gateway ->
                gateway.says("""{"remark_type": "hold"}""")
                val answer = gateway.ask()
                answer.records shouldContainExactly listOf(mapOf("remark_type" to "hold"))
                answer.sends shouldBe 1
                val asked = gateway.asked.single()
                asked.path shouldBe "/v1/chat/completions"
                asked.headers shouldBe
                    mapOf(
                        "authorization" to "Bearer ttrk-key",
                        "x-cost-center" to "orders-1",
                        "x-turn-ref" to "$RUN",
                        "x-call-purpose" to "automation",
                        "x-gateway-cache" to null,
                        "x-end-user-subject" to null,
                    )
                Json.parseToJsonElement(asked.body) shouldBe
                    Json.parseToJsonElement(
                        """{"model": "typing-small", "messages": [{"role": "user", "content": "$MARKED"}],
                            "response_format": {"type": "json_schema", "json_schema":
                              {"name": "order_remark_type", "strict": true, "schema": $SCHEMA}}}""",
                    )
            }
        }

        "an answer of several records is asked for inside an object, for no provider takes an array" {
            Gateway().use { gateway ->
                gateway.says("""{"rows": [{"text": "wait", "kind": "hold"}, {"text": "thanks", "kind": "praise"}]}""")
                gateway.says("""{"rows": []}""")
                gateway.ask(split()).records shouldContainExactly
                    listOf(mapOf("text" to "wait", "kind" to "hold"), mapOf("text" to "thanks", "kind" to "unknown"))
                gateway.ask(split()).records.shouldBeEmpty()
                val schema = gateway.asked.first().schema()
                schema["type"] shouldBe JsonPrimitive("object")
                schema.getValue("properties").jsonObject.keys shouldBe setOf("rows")
            }
        }

        "an item that is not in its list, and a null, are unknown" {
            Gateway().use { gateway ->
                for (given in listOf("\"praise\"", "null", "\"Hold\"", "\"\"", "\"unknown\"")) {
                    gateway.says("""{"remark_type": $given}""")
                    withClue(given) { gateway.ask().records shouldBe listOf(mapOf("remark_type" to "unknown")) }
                }
                gateway.asked shouldHaveSize 5
            }
        }

        "an answer that does not fit is asked for again, and not taken from what the gateway keeps" {
            val unfit =
                listOf(
                    "Certainly! $MARKED",
                    "",
                    "[]",
                    "{}",
                    """{"remark_type": 1}""",
                    """{"remark_type": "hold", "$MARKED": 1}""",
                    """{"remark_type": {"a": 1}}""",
                )
            for (first in unfit) {
                Gateway().use { gateway ->
                    gateway.says(first)
                    gateway.says("""{"remark_type": "hold"}""")
                    withClue(first) {
                        gateway.ask().sends shouldBe 2
                        gateway.asked.map { it.headers["x-gateway-cache"] } shouldBe listOf(null, "refresh")
                    }
                }
            }
        }

        "an answer that never fits fails, and an operator reads whose it was and what may be the cause" {
            Gateway().use { gateway ->
                repeat(2) { gateway.says(MARKED, "X-Gateway-Model" to "opus", "X-Gateway-Provider" to "anthropic") }
                val e = shouldThrow<LlmFailure> { gateway.ask(question(sends = 2)) }
                e.code shouldBe "llm-answer-unfit"
                e.message shouldContain "opus of anthropic"
                e.message shouldContain "it is no JSON object"
                e.message shouldContain "a provider that takes none"
                e.message shouldNotContain MARKED
                gateway.asked shouldHaveSize 2
            }
        }

        "an answer that was cut, or that the model refused, says so" {
            for ((choice, why) in listOf(
                """{"finish_reason": "length", "message": {"content": "{\"remark_t"}}""" to "cut",
                """{"finish_reason": "stop", "message": {"content": null, "refusal": "$MARKED"}}""" to "refused",
                """{"message": {}}""" to "no text",
            )) {
                Gateway().use { gateway ->
                    gateway.answers(200, """{"choices": [$choice]}""")
                    val e = shouldThrow<LlmFailure> { gateway.ask(question(sends = 1)) }
                    e.message shouldContain why
                    e.message shouldNotContain MARKED
                }
            }
        }

        "a limit is waited for as long as the gateway says" {
            Gateway().use { gateway ->
                gateway.answers(429, "{}", "Retry-After" to "1")
                gateway.says("""{"remark_type": "hold"}""")
                val begun = System.nanoTime()
                gateway.ask().sends shouldBe 2
                Duration.ofNanos(System.nanoTime() - begun) shouldBeGreaterThanOrEqualTo Duration.ofMillis(1000)
                // The answer that was not given is not asked for in another way.
                gateway.asked.map { it.headers["x-gateway-cache"] } shouldBe listOf(null, null)
            }
        }

        "a limit that lasts longer than the time that is left is not waited for" {
            for (after in listOf("30", "9223372036854775807")) {
                Gateway().use { gateway ->
                    gateway.answers(429, "{}", "Retry-After" to after)
                    val begun = System.nanoTime()
                    shouldThrow<LlmFailure> { gateway.ask(time = Duration.ofSeconds(5)) }.code shouldBe "llm-busy"
                    Duration.ofNanos(System.nanoTime() - begun) shouldBeLessThan Duration.ofSeconds(4)
                    gateway.asked shouldHaveSize 1
                }
            }
        }

        "an error of the gateway is asked again, up to the sends there are" {
            Gateway().use { gateway ->
                gateway.answers(503, MARKED)
                gateway.answers(500, MARKED)
                gateway.says("""{"remark_type": "hold"}""")
                gateway.ask(question(sends = 3)).sends shouldBe 3
                repeat(2) { gateway.answers(503, MARKED) }
                val e = shouldThrow<LlmFailure> { gateway.ask(question(sends = 2)) }
                e.code shouldBe "llm-unavailable"
                e.message shouldContain "503"
                e.message shouldNotContain MARKED
            }
        }

        "a refusal is not asked again" {
            for ((status, headers) in listOf(
                429 to arrayOf("x-gateway-reason" to "budget_exceeded", "Retry-After" to "1"),
                404 to emptyArray(),
                400 to emptyArray(),
                401 to emptyArray(),
                302 to arrayOf("Location" to "/elsewhere"),
            )) {
                Gateway().use { gateway ->
                    gateway.answers(status, MARKED, *headers)
                    val e = shouldThrow<LlmFailure> { gateway.ask() }
                    withClue("$status") {
                        e.code shouldBe "llm-refused"
                        e.message shouldNotContain MARKED
                        gateway.asked shouldHaveSize 1
                    }
                }
            }
        }

        "no answer, and a gateway that is not there" {
            Gateway().use { gateway ->
                gateway.stays(Duration.ofSeconds(3))
                val begun = System.nanoTime()
                shouldThrow<LlmFailure> { gateway.ask(time = Duration.ofMillis(600)) }.code shouldBe "llm-unavailable"
                Duration.ofNanos(System.nanoTime() - begun) shouldBeLessThan Duration.ofSeconds(2)
            }
            val gone = Gateway().also { it.close() }
            shouldThrow<LlmFailure> { gone.ask(question(sends = 2)) }.code shouldBe "llm-unavailable"
        }

        "another model's answer is kept, and told once for each pair of names" {
            Gateway().use { gateway ->
                repeat(3) { gateway.says("""{"remark_type": "hold"}""", "X-Gateway-Model" to "gpt-small-7") }
                gateway.says("""{"remark_type": "hold"}""", "X-Gateway-Model" to "gpt-large-1")
                gateway.answers(
                    200,
                    """{"model": "in-the-body", "choices": [{"message": {"content": "{\"remark_type\":\"hold\"}"}}]}""",
                )
                gateway.says("""{"remark_type": "hold"}""", "X-Gateway-Model" to "typing-small")
                logged {
                    List(6) { gateway.ask().served } shouldBe
                        listOf(
                            "gpt-small-7",
                            "gpt-small-7",
                            "gpt-small-7",
                            "gpt-large-1",
                            "in-the-body",
                            "typing-small",
                        )
                }.filter { it.level == Level.WARN }.map { it.formattedMessage } shouldContainExactly
                    listOf("gpt-small-7", "gpt-large-1", "in-the-body").map {
                        "automation: the LLM gateway answers calls of the model typing-small with $it"
                    }
            }
        }

        "no text of a prompt or an answer is logged, at any level" {
            Gateway().use { gateway ->
                gateway.says("""{"$MARKED": "$MARKED"}""")
                gateway.answers(500, MARKED)
                gateway.says("""{"remark_type": "$MARKED"}""")
                logged { gateway.ask(question(sends = 3)) }.forEach { it.formattedMessage shouldNotContain MARKED }
                gateway.asked.first().body shouldContain MARKED
            }
        }

        "a gateway needs its key and who pays, and neither key nor a broken address is taken without a word" {
            LlmConfig.of(null, null, null) shouldBe null
            for ((key, center) in listOf(
                null to "orders-1",
                "ttrk-key" to null,
                "two words" to "orders-1",
                "ttrk-key" to "a\nb",
            )) {
                shouldThrow<IllegalArgumentException> { LlmConfig.of("http://gateway:7280", key, center) }
                    .message shouldNotContain "two words"
            }
            for (url in listOf(
                "gateway:7280",
                "ftp://gateway",
                "http://me:secret@gateway",
                "http://gateway?a=b",
                "http://a b",
            )) {
                withClue(url) { shouldThrow<IllegalArgumentException> { LlmConfig.of(url, "ttrk-key", "orders-1") } }
            }
            val config = LlmConfig.of("http://gateway:7280/", "ttrk-key", "orders-1", "/api/v1/chat/completions")!!
            "${config.endpoint}" shouldBe "http://gateway:7280/api/v1/chat/completions"
            "$config" shouldNotContain "ttrk-key"
        }
    })

private val RUN = UUID.fromString("7e7a5a52-3f0a-4a43-9d1b-0a5b6a1f2c3d")
private const val MARKED = "PLEASE-WAIT-4711"
private const val SCHEMA =
    """{"type": "object", "additionalProperties": false, "required": ["remark_type"], "properties":
        {"remark_type": {"type": "string", "enum": ["hold", "release_now", "unknown"]}}}"""

private fun question(
    sends: Int = 2,
    shape: LlmShape = LlmShape(mapOf("remark_type" to setOf("hold", "release_now")), false, schema(SCHEMA)),
) = LlmQuestion("order_remark_type", "typing-small", MARKED, shape, sends)

private fun split() =
    question(
        shape =
            LlmShape(
                mapOf("text" to null, "kind" to setOf("hold")),
                true,
                schema("""{"type": "array", "items": {"type": "object"}}"""),
            ),
    )

private fun schema(text: String) = Json.parseToJsonElement(text).jsonObject

/** Everything that is logged while [work] runs. */
private fun logged(work: () -> Unit): List<ILoggingEvent> {
    val root = LoggerFactory.getLogger("org.tatrman.automation") as Logger
    val before = root.level
    val seen = ListAppender<ILoggingEvent>().apply { start() }
    root.level = Level.ALL
    root.addAppender(seen)
    try {
        work()
    } finally {
        root.detachAppender(seen)
        root.level = before
    }
    return seen.list.toList()
}

/** A gateway that gives its answers in the order they were set, and keeps what it was asked. */
private class Gateway : AutoCloseable {
    class Asked(
        val path: String,
        val headers: Map<String, String?>,
        val body: String,
    ) {
        fun schema(): JsonObject =
            listOf(
                "response_format",
                "json_schema",
                "schema",
            ).fold(Json.parseToJsonElement(body).jsonObject) { at, name ->
                at.getValue(name).jsonObject
            }
    }

    private class Reply(
        val status: Int,
        val body: String,
        val headers: List<Pair<String, String>>,
        val after: Duration = Duration.ZERO,
    )

    private val replies = ConcurrentLinkedQueue<Reply>()
    val asked = CopyOnWriteArrayList<Asked>()
    private val threads = Executors.newCachedThreadPool()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also { server ->
            server.executor = threads
            server.createContext("/") { exchange ->
                exchange.use {
                    val headers = SEEN.associateWith { exchange.requestHeaders.getFirst(it) }
                    asked += Asked(exchange.requestURI.path, headers, exchange.requestBody.readBytes().decodeToString())
                    val reply = checkNotNull(replies.poll()) { "no answer is left" }
                    Thread.sleep(reply.after)
                    reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
                    val bytes = reply.body.toByteArray()
                    exchange.sendResponseHeaders(reply.status, bytes.size.toLong().takeIf { it > 0 } ?: -1)
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }
    private val gateway =
        LlmGateway(LlmConfig.of("http://127.0.0.1:${server.address.port}", "ttrk-key", "orders-1")!!)

    fun says(
        content: String,
        vararg headers: Pair<String, String>,
    ) = answers(
        200,
        buildJsonObject {
            put(
                "choices",
                buildJsonArray { add(buildJsonObject { put("message", buildJsonObject { put("content", content) }) }) },
            )
        }.toString(),
        *headers,
    )

    fun answers(
        status: Int,
        body: String,
        vararg headers: Pair<String, String>,
    ) {
        replies += Reply(status, body, headers.toList())
    }

    fun stays(after: Duration) {
        replies += Reply(200, "{}", emptyList(), after)
    }

    fun ask(
        question: LlmQuestion = question(),
        time: Duration = Duration.ofSeconds(30),
    ): LlmAnswer = runBlocking { gateway.ask(question, RUN, time) }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }

    private companion object {
        val SEEN =
            listOf(
                "authorization",
                "x-cost-center",
                "x-turn-ref",
                "x-call-purpose",
                "x-gateway-cache",
                "x-end-user-subject",
            )
    }
}
