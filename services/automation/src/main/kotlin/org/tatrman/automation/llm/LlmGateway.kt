// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import org.tatrman.automation.byLackOfMemory
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One text put to a model. */
class LlmQuestion(
    /** The call's name in the model. */
    val call: String,
    val model: String,
    /** The whole text, its parameters filled in. */
    val prompt: String,
    val shape: LlmShape,
    /** The sends there may be, whatever each is for. */
    val sends: Int,
)

class LlmAnswer(
    val records: List<Map<String, String>>,
    /** The answer's text, as it came. */
    val content: String,
    /** The model that the gateway says has answered; null when it says none. */
    val served: String?,
    val sends: Int,
)

/** There is no answer. The [message] is for an operator and has nothing of the prompt or of an answer; the caller reads [code]. */
class LlmFailure(
    val code: String,
    message: String,
    /** The pause that the gateway asks for, and that there was no time or no send left for. */
    val after: Duration? = null,
    /** Whether it is this text that was refused, by the gateway or by a provider, and not the call. */
    val isOfText: Boolean = false,
    /** The model that the gateway says has answered, when its answer does not fit. */
    val served: String? = null,
) : Exception(message)

/**
 * Asks the gateway, and asks again while there is time: after an answer that was lost, an error of the gateway, a limit it
 * names, and an answer that does not fit. No text of a prompt or an answer is written to a log.
 */
class LlmGateway(
    private val config: LlmConfig,
    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build(),
    private val now: () -> Long = System::nanoTime,
) {
    private val log = LoggerFactory.getLogger(LlmGateway::class.java)
    private val told: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    /** Who asks. */
    sealed interface Asker {
        data object Run : Asker

        /**
         * A check of a golden set: what the gateway keeps is no answer to it. Before each send it waits for [turn], which
         * says how long that was; the time of a question goes on after it.
         */
        class Check(
            val turn: suspend () -> Duration = { Duration.ZERO },
        ) : Asker
    }

    /** One send: an answer that fits, or why there is none. */
    private sealed interface Sent {
        class Answered(
            val answer: LlmAnswer,
        ) : Sent

        /** [after] is the pause the gateway asks for. */
        class Again(
            val failure: LlmFailure,
            val after: Duration? = null,
            /** The gateway keeps answers by their request, and would give the same one. */
            val fresh: Boolean = false,
        ) : Sent
    }

    /**
     * The answer to [question], within [time]: after it nothing is sent any more. An answer that comes just then is still
     * given, and it is for the caller, who has the time, to say that it is over. [run] is the run or the check.
     */
    suspend fun ask(
        question: LlmQuestion,
        run: UUID,
        time: Duration,
        asker: Asker = Asker.Run,
    ): LlmAnswer {
        var end = now() + time.toNanos()
        val body = body(question)
        var pause = FIRST_PAUSE
        var fresh = false
        var sends = 0
        while (true) {
            if (asker is Asker.Check) end += asker.turn().toNanos()
            val rest = Duration.ofNanos(end - now())
            if (!rest.isPositive) {
                throw LlmFailure(
                    LATE,
                    "the call ${question.call}: its time was over before it was sent",
                )
            }
            // Clocks count whole milliseconds. Without these few a send would by chance end before the caller's time does,
            // and be told as the gateway's fault.
            val sent = send(question, body, run, rest + PAST_THE_END, asker.cache(fresh), asker, ++sends)
            if (sent is Sent.Answered) return sent.answer.also { told(question.model, it.served) }
            sent as Sent.Again
            val wait = maxOf(pause, sent.after ?: Duration.ZERO)
            if (sends >= question.sends || Duration.ofNanos(end - now()) <= wait) {
                val failure = sent.failure
                val message = "${failure.message} ($sends sent)"
                throw LlmFailure(failure.code, message, sent.after, served = failure.served)
            }
            fresh = fresh || sent.fresh
            delay(wait.toMillis())
            pause = pause.multipliedBy(2)
        }
    }

    private suspend fun send(
        question: LlmQuestion,
        body: String,
        run: UUID,
        rest: Duration,
        cache: String?,
        asker: Asker,
        number: Int,
    ): Sent {
        val request =
            HttpRequest
                .newBuilder(config.endpoint)
                .timeout(rest)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer ${config.gatewayKey}")
                .header("X-Cost-Center", config.costCenter)
                .header("X-Turn-Ref", "$run")
                .header("X-Call-Purpose", if (asker is Asker.Check) "automation-check" else "automation")
        cache?.let { request.header("X-Gateway-Cache", it) }
        val response =
            try {
                // The client's own limit ends with the headers; a body that never ends is under this one.
                withTimeoutOrNull(rest.toMillis()) {
                    http.answer(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), LONGEST_ANSWER)
                } ?: return Sent.Again(failure(UNREACHABLE, question, "no answer came in its time"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // No lost answer: the step ends with it, and asks nobody again.
                if (e.byLackOfMemory()) throw e
                return Sent.Again(failure(UNREACHABLE, question, "no answer came: ${e.javaClass.simpleName}"))
            }
        val status = response.statusCode()
        return when {
            status in 200..299 -> read(question, response, number)
            status == 429 && response.header("x-gateway-reason") == "budget_exceeded" ->
                throw failure(REFUSED, question, "the team's budget at the gateway is used up")
            status == 429 -> Sent.Again(failure(BUSY, question, "the gateway's limit is reached"), after(response))
            status >= 500 -> Sent.Again(failure(UNREACHABLE, question, "the gateway answered $status"), after(response))
            status == 404 ->
                throw failure(
                    REFUSED,
                    question,
                    "the gateway answered 404: it knows no model ${question.model}, or not this path",
                )
            else -> throw failure(REFUSED, question, "the gateway answered $status", isOfText = status == 400)
        }
    }

    private fun read(
        question: LlmQuestion,
        response: HttpResponse<String?>,
        number: Int,
    ): Sent {
        val text =
            response.body()
                ?: return Sent.Again(
                    failure(NO_FIT, question, "the answer is longer than ${LONGEST_ANSWER shr 20} MiB"),
                    fresh = true,
                )
        val body =
            try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            } ?: return Sent.Again(failure(UNREACHABLE, question, "the gateway's answer is no JSON object"))
        val served = name(response.header("X-Gateway-Model") ?: (body["model"] as? JsonPrimitive)?.contentOrNull)
        val choice = (body["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val message = choice?.get("message") as? JsonObject
        val content = message?.text("content")
        return try {
            if (choice?.text("finish_reason") == "length") throw NoFit("it was cut at the model's limit")
            if (message?.text("refusal") != null) throw NoFit("the model refused to answer")
            if (content == null) throw NoFit("it has no text")
            Sent.Answered(LlmAnswer(question.shape.read(content), content, served, number))
        } catch (e: NoFit) {
            val by =
                listOfNotNull(served, name(response.header("X-Gateway-Provider"))).joinToString(" of ").ifEmpty {
                    "an unnamed model"
                }
            Sent.Again(
                failure(
                    NO_FIT,
                    question,
                    "the answer of $by does not fit the schema: ${e.message}. A gateway leaves the schema out " +
                        "for a provider that takes none; the call needs a model of one that does",
                    served = served,
                ),
                fresh = true,
            )
        }
    }

    private fun failure(
        code: String,
        question: LlmQuestion,
        why: String,
        isOfText: Boolean = false,
        served: String? = null,
    ) = LlmFailure(code, "the call ${question.call}: $why", isOfText = isOfText, served = served)

    /** What the gateway may do with the answers it keeps; after one that does not fit a run wants another. */
    private fun Asker.cache(fresh: Boolean): String? =
        when {
            this is Asker.Check -> "bypass"
            fresh -> "refresh"
            else -> null
        }

    /** A name that the gateway gives, as one short line: it goes into the log and into messages. */
    private fun name(given: String?): String? = given?.take(LONGEST_NAME_GIVEN)?.replace(NO_NAME, " ")?.ifBlank { null }

    /** The gateway may answer with another model than the one asked for, and names it as its provider does. */
    private fun told(
        asked: String,
        served: String?,
    ) {
        if (served == null || served == asked || told.size >= MOST_TOLD || !told.add(asked to served)) return
        log.warn("automation: the LLM gateway answers calls of the model {} with {}", asked, served)
    }

    private fun body(question: LlmQuestion): String =
        buildJsonObject {
            put("model", question.model)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", question.prompt)
                        },
                    )
                },
            )
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", question.call.replace(OTHER, "_").take(LONGEST_NAME))
                    // Without it the schema is a wish.
                    put("strict", true)
                    put("schema", question.shape.sent)
                }
            }
        }.toString()

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun HttpResponse<*>.header(name: String): String? =
        headers().firstValue(name).orElse(null)?.ifBlank { null }

    /** Seconds or a date; null for anything else. */
    private fun after(response: HttpResponse<*>): Duration? {
        val text = response.header("Retry-After") ?: return null
        text.toLongOrNull()?.let { return Duration.ofSeconds(it.coerceIn(0, LONGEST_PAUSE)) }
        return try {
            Duration.between(Instant.now(), ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME))
        } catch (_: DateTimeParseException) {
            null
        }
    }

    companion object {
        /** The codes that a caller reads a sentence for. */
        const val UNREACHABLE = "llm-unavailable"
        const val BUSY = "llm-busy"
        const val REFUSED = "llm-refused"
        const val NO_FIT = "llm-answer-unfit"
        const val LATE = "deadline-exceeded"

        private val FIRST_PAUSE: Duration = Duration.ofMillis(200)
        private val PAST_THE_END: Duration = Duration.ofMillis(5)

        /** A day: no step waits so long. */
        private const val LONGEST_PAUSE = 86_400L

        /** What the interface takes for the name of a schema: these characters, and so many. */
        private val OTHER = Regex("[^A-Za-z0-9_-]")
        private const val LONGEST_NAME = 64

        /** Bytes. An answer is a few items, or the parts of one text. */
        private const val LONGEST_ANSWER = 2 * 1024 * 1024

        /** Of the model or the provider that the gateway names. */
        private const val LONGEST_NAME_GIVEN = 200

        /** What makes a second line, or is not seen in one. */
        private val NO_NAME = Regex("[\\p{C}\\p{Zl}\\p{Zp}]+")

        /** So many pairs of names are told in the log; the protocol has the model of every answer. */
        private const val MOST_TOLD = 100
    }
}
