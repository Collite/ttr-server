// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.LlmCallText
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestCombine
import org.tatrman.automation.bundle.ManifestLlmColumn
import org.tatrman.automation.bundle.RecipeBody
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.llm.LlmConfig
import org.tatrman.automation.llm.LlmGateway
import org.tatrman.automation.llm.StandInGateway
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import java.math.BigDecimal
import java.nio.file.Files
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.measureTimeMillis

/** A compiled recipe that has an LLM type a customer's remarks, with a stand-in for the door and one for the gateway. */
class TypingSpec :
    StringSpec({
        val compiled =
            WorkflowBundles
                .load(WorkflowBundles.compiledNow())
                .pieces
                .getValue(RECIPE)
                .recipe!!
        val identity =
            RunIdentity(Caller("svc", "svc", emptySet(), TokenKind.SERVICE, ""), RunAsRef.Caller, "svc", null)

        fun ask(
            recipe: RecipePiece,
            key: Number?,
            timeout: Duration,
        ) = DecisionAsk(
            RECIPE,
            "sha256:f",
            recipe,
            CallScope(RUN, "hero", identity),
            "verdict",
            "sha256:m",
            key?.let {
                mapOf("block_id" to if (it is Double) BoundValue("float", it) else BoundValue("INTEGER", it.toLong()))
            },
            Instant.parse("2026-01-02T03:04:05Z"),
            timeout,
        )

        fun decisions(
            gateway: StandInGateway,
            door: Door,
            atOnce: Int = 4,
            most: Int = 500,
            keep: Long = 1_000_000,
            held: Long = Long.MAX_VALUE,
        ) = Decisions(door, 1000, keep, held, typist = Typist(gateway.client, atOnce, most, 3))

        fun StandInGateway.decide(
            door: Door,
            key: Long? = 1,
            recipe: RecipePiece = compiled,
            timeout: Duration = Duration.ofSeconds(120),
            atOnce: Int = 4,
            most: Int = 500,
        ): Decided = decisions(this, door, atOnce, most).decide(ask(recipe, key, timeout))

        "two remarks are typed, and the decision counts them" {
            StandInGateway().use { gateway ->
                gateway.answering = { type(if ("quickly" in it) "release_now" else "no_request") }
                val door = door(listOf(1L, "come quickly"), listOf(1L, "thanks"), listOf(2L, "wait"))
                val decided = gateway.decide(door)
                val row = decided.verdicts.rows.single()
                row.route shouldBe "release"
                row.because shouldBe "2 remarks, none asks for a change"
                decided.decision()["remarks"] shouldBe
                    json(
                        """[{"text": "come quickly", "type": "release_now"}, {"text": "thanks", "type": "no_request"}]""",
                    )
                // Only of the candidate that was asked for, and with the text of the model.
                gateway.asked.map { it.prompt } shouldContainExactlyInAnyOrder
                    listOf("come quickly", "thanks").map {
                        "A customer wrote this remark on an order: $it\nSay what the customer asks for."
                    }
                gateway.asked.map { it.headers["x-turn-ref"] }.toSet() shouldBe setOf("$RUN")
                door.asked.map { it.island } shouldContainExactlyInAnyOrder
                    listOf("verdict/p_1897a3c3", "verdict/remarks")
            }
        }

        "every candidate is asked about when there is no key, and a text of no candidate is not" {
            StandInGateway().use { gateway ->
                gateway.answering = { type(if ("wait" in it) "hold" else "release_now") }
                val door =
                    door(
                        listOf(2L, "please wait"),
                        listOf(1L, "come"),
                        listOf(9L, "of another order"),
                        listOf(null, "x"),
                    )
                val decided = gateway.decide(door, key = null)
                decided.verdicts.rows.map {
                    "${it.candidate["block_id"]} ${it.route} ${it.remarks!!.map(
                        Remark::type,
                    )}"
                } shouldBe
                    listOf("1 release [release_now]", "2 keep [hold]")
                gateway.asked shouldHaveSize 2
            }
        }

        "a candidate without a remark is decided, and has none" {
            StandInGateway().use { gateway ->
                val decided = gateway.decide(door())
                decided.verdicts.rows
                    .single()
                    .route shouldBe "release"
                decided.decision()["remarks"] shouldBe JsonArray(emptyList())
                gateway.asked.shouldBeEmpty()
            }
        }

        "one text that several rows have is asked once and counts for each" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }
                val decided = gateway.decide(door(listOf(1L, "come"), listOf(1L, "come"), listOf(1L, "come")))
                decided.verdicts.rows
                    .single()
                    .because shouldBe "3 remarks, none asks for a change"
                decided.verdicts.rows
                    .single()
                    .remarks!! shouldHaveSize 3
                gateway.asked shouldHaveSize 1
            }
        }

        "a remark without a text is unknown, and nobody is asked" {
            StandInGateway().use { gateway ->
                val decided = gateway.decide(door(listOf(1L, null), listOf(1L, " \n")))
                decided.verdicts.rows
                    .single()
                    .because shouldBe "a remark could not be read"
                decided.decision()["remarks"] shouldBe
                    json("""[{"type": "unknown"}, {"text": " \n", "type": "unknown"}]""")
                gateway.asked.shouldBeEmpty()
            }
        }

        "a type that is not in the list is unknown" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("praise") }
                gateway.decide(door(listOf(1L, "nice"))).verdicts.rows.single().let {
                    it.because shouldBe "a remark could not be read"
                    it.remarks shouldBe listOf(Remark("nice", "unknown"))
                }
            }
        }

        "a remark that looks like a parameter is asked about as it was written" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("no_request") }
                gateway.decide(door(listOf(1L, "{remark} \$1 \\ {other}")))
                gateway.asked.single().prompt shouldContain "order: {remark} \$1 \\ {other}\n"
            }
            val body = compiled.body
            val call = body.recipe.llmCalls.single()
            val remark = call.input.params.single()
            val both = listOf(remark, remark.copy(name = "block", column = "block_id", type = "int"))
            val two =
                RecipePiece(
                    body.copy(
                        recipe = body.recipe.copy(llmCalls = listOf(call.copy(input = call.input.copy(params = both)))),
                    ),
                    compiled.texts(),
                    mapOf("typing" to LlmCallText("typing-small", "{remark} on {block}", 1, null)),
                )
            StandInGateway().use { gateway ->
                gateway.answering = { type("no_request") }
                gateway.decide(door(listOf(1L, "wait, {block}")), recipe = two)
                gateway.asked.single().prompt shouldBe "wait, {block} on 1"
            }
        }

        "one text with two remarks in it counts as two, each with its own words" {
            StandInGateway().use { gateway ->
                gateway.answering = {
                    if ("both" in it) {
                        """{"rows": [{"part": "come", "remark_type": "release_now"},
                                     {"part": "thanks", "remark_type": "no_request"}]}"""
                    } else {
                        """{"rows": [{"part": "$it", "remark_type": "praise"}]}"""
                    }
                }
                val decided =
                    gateway.decide(
                        door(listOf(1L, "both")),
                        recipe = compiled.split(),
                    )
                val row = decided.verdicts.rows.single()
                row.because shouldBe "2 remarks, none asks for a change"
                row.remarks shouldBe listOf(Remark("come", "release_now"), Remark("thanks", "no_request"))
            }
        }

        "a template is its name to a rule, and the record has its parameters" {
            StandInGateway().use { gateway ->
                gateway.answering = {
                    if ("Friday" in it) {
                        """{"remark_type": {"template": "release_now", "params": {"day": "2026-01-09"}}}"""
                    } else {
                        """{"remark_type": {"template": "no_request", "params": {}}}"""
                    }
                }
                val door = door(listOf(1L, "come on Friday"), listOf(1L, "thanks"))
                val decided = gateway.decide(door, recipe = compiled.templated())
                val row = decided.verdicts.rows.single()
                row.because shouldBe "2 remarks, none asks for a change"
                row.remarks shouldBe listOf(Remark("come on Friday", "release_now"), Remark("thanks", "no_request"))
                "${decided.record.calls()}" shouldContain "2026-01-09"
                // The service asks for templates in another form than the compiler's.
                gateway.asked.map { it.form }.toSet() shouldBe setOf(decided.record.form())
            }
        }

        "a blank text is unknown, whether the call answers with one record or with several, and nobody is asked" {
            for (recipe in listOf(compiled, compiled.split(), compiled.templated())) {
                for (blank in listOf(null, "", " \n")) {
                    StandInGateway().use { gateway ->
                        gateway.answering = { """{"rows": [{"part": "thanks", "remark_type": "no_request"}]}""" }
                        val decided = gateway.decide(door(listOf(1L, blank)), recipe = recipe)
                        val row = decided.verdicts.rows.single()
                        withClue("'$blank', several records: ${recipe !== compiled}") {
                            decided.record.form() shouldBe null
                            row.route shouldBe "hand_over"
                            row.remarks shouldBe listOf(Remark(blank, "unknown"))
                            gateway.asked.shouldBeEmpty()
                        }
                    }
                }
            }
        }

        "a text whose key is not the one that was asked for stops the decision, and nobody is asked" {
            // A source that takes two keys for one gives such a row.
            for ((stray, counts) in listOf(2L to (1 to 0), null to (0 to 1))) {
                StandInGateway().use { gateway ->
                    gateway.answering = { type("release_now") }
                    val loose = loose(listOf(1L, "come"), listOf(stray, "please wait"))
                    val e = shouldThrow<NotDecided> { gateway.decide(loose) }
                    withClue("the key $stray") {
                        e.message shouldBe
                            "the recipe $RECIPE asked for the texts of one candidate, and its input remarks gave " +
                            "${counts.first} rows with another key and ${counts.second} without one"
                        e.code shouldBe FailureCode.OWN
                        e.record.strays() shouldBe counts
                        gateway.asked.shouldBeEmpty()
                    }
                }
            }
        }

        "a text of no candidate is counted: with no key, with no candidate, and where the read was not narrowed" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }
                val texts = door(listOf(1L, "come"), listOf(3L, "wait"), listOf(4L, "wait"), listOf(null, "wait"))
                val all = gateway.decide(texts, key = null)
                all.verdicts.rows.map { it.route } shouldBe listOf("release", "release")
                all.record.strays() shouldBe (2 to 1)
                val none = gateway.decide(loose(listOf(9L, "wait")), key = 5)
                none.verdicts.rows.shouldBeEmpty()
                none.record.strays() shouldBe (1 to 0)
                gateway.asked shouldHaveSize 1
            }
        }

        "a character that no database keeps in JSON is taken out of what an LLM wrote" {
            StandInGateway().use { gateway ->
                gateway.answering = { """{"rows": [{"part": "a\u0000b", "remark_type": "hold"}]}""" }
                val decided = gateway.decide(door(listOf(1L, "wait")), recipe = compiled.split())
                val remarks =
                    decided.verdicts.rows
                        .single()
                        .remarks
                remarks shouldBe listOf(Remark("ab", "hold"))
                val asked =
                    decided.record
                        .calls()
                        .single()
                        .jsonObject
                asked["records"] shouldBe json("""[{"remark_type": "hold", "part": "ab"}]""")
            }
        }

        "no text is left out: when one has no answer, or an empty one, the step fails" {
            for (bad in listOf("""{"rows": []}""", """{"rows": [{"part": "hold"}]}""", "{}")) {
                StandInGateway().use { gateway ->
                    gateway.answering = {
                        if ("wait" in it) bad else """{"rows": [{"part": "come", "remark_type": "release_now"}]}"""
                    }
                    val e =
                        shouldThrow<NotDecided> {
                            gateway.decide(door(listOf(1L, "come"), listOf(1L, "wait")), recipe = compiled.split())
                        }
                    withClue(bad) { e.message shouldBe "an LLM call of the recipe $RECIPE failed: llm-answer-unfit" }
                    // It was asked again before that.
                    gateway.asked.count { "wait" in it.prompt } shouldBe 2
                }
            }
        }

        "a text belongs to its candidate however the two storages write the key" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }
                val day = LocalDate.of(2026, 1, 2)
                CandidateKeys.comparable(day) shouldBe CandidateKeys.comparable(day.atStartOfDay())
                for (key in listOf<Any>(1L, BigDecimal("1.00"), 1.0)) {
                    gateway
                        .decide(door(listOf(key, "come $key")), key = null)
                        .verdicts.rows
                        .first()
                        .remarks shouldBe listOf(Remark("come $key", "release_now"))
                }
            }
        }

        "a text counts for its candidate also when one of the two keys has blanks at its end" {
            for ((block, remark) in listOf("A1" to "A1", "A1" to "A1   ", "A1   " to "A1")) {
                StandInGateway().use { gateway ->
                    gateway.answering = { type("hold") }
                    val door =
                        PartsDoor(
                            BLOCKS to listOf(listOf(block, 10L, "active")),
                            REMARKS to listOf(listOf(remark, "please wait")),
                        )
                    val row =
                        gateway
                            .decide(door, key = null, recipe = compiled.keyed("text"))
                            .verdicts.rows
                            .single()
                    withClue("the block '$block', the remark's '$remark'") {
                        row.route shouldBe "keep"
                        row.remarks shouldBe listOf(Remark("please wait", "hold"))
                    }
                }
            }
        }

        "a text counts for its own candidate when the keys are floating numbers that differ after the point" {
            StandInGateway().use { gateway ->
                gateway.answering = { type(if ("wait" in it) "hold" else "release_now") }
                val door =
                    PartsDoor(
                        BLOCKS to listOf(listOf(10.0, 1L, "active"), listOf(10.4, 2L, "active")),
                        REMARKS to listOf(listOf(10.0, "come"), listOf(10.4, "please wait")),
                    )
                // The compiler has no word of its own for a floating number in what an LLM answers.
                val recipe = compiled.keyed("float", typed = "decimal")
                val decisions = decisions(gateway, door)
                decisions
                    .decide(ask(recipe, null, Duration.ofSeconds(120)))
                    .verdicts.rows
                    .map { it.route to it.remarks } shouldBe
                    listOf(
                        "release" to listOf(Remark("come", "release_now")),
                        "keep" to listOf(Remark("please wait", "hold")),
                    )
                val one = decisions.decide(ask(recipe, 10.4, Duration.ofSeconds(120)))
                val again = decisions.again(RECIPE, recipe, json("${one.record}").jsonObject, Duration.ofSeconds(30))!!
                listOf(one, again).map {
                    it.verdicts.rows
                        .single()
                        .route
                } shouldBe listOf("keep", "keep")
            }
        }

        "a read of the texts that is not whole gives no decision, and nobody is asked" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }
                val door = door(listOf(1L, "come"))

                fun failure(of: Door) =
                    shouldThrow<NotDecided> { decisions(gateway, of).decide(ask(compiled, 1, Duration.ofSeconds(120))) }
                        .message
                val narrowed =
                    Door { read ->
                        val result = door.read(read)
                        if (read.columns.none { it.name == "remark" }) {
                            result
                        } else {
                            ReadResult(
                                result.table,
                                setOf("security_predicate_applied"),
                            )
                        }
                    }
                failure(narrowed) shouldContain "row security"
                failure(door(*Array(1000) { listOf(1L, "come") })) shouldContain "candidates-truncated"
                gateway.asked.shouldBeEmpty()
            }
        }

        "more texts than a step may ask about fail it before the first call" {
            StandInGateway().use { gateway ->
                val door = door(listOf(1L, "a"), listOf(1L, "b"), listOf(1L, "c"))
                val e = shouldThrow<NotDecided> { gateway.decide(door, most = 2) }
                e.message shouldBe
                    "the recipe $RECIPE would ask an LLM about 3 texts, and one step may ask about 2"
                e.code shouldBe FailureCode.OWN
                gateway.asked.shouldBeEmpty()
            }
        }

        "two candidates of one key cost no call" {
            StandInGateway().use { gateway ->
                val door = PartsDoor(BLOCKS to listOf(BLOCK, BLOCK), REMARKS to listOf(listOf(1L, "a")))
                shouldThrow<NotDecided> { gateway.decide(door) }.message shouldContain "duplicate-key"
                gateway.asked.shouldBeEmpty()
            }
        }

        "so many calls are under way together, and no more" {
            StandInGateway().use { gateway ->
                repeat(6) { gateway.stays(Duration.ofMillis(200), type("no_request")) }
                gateway.decide(door(*Array(6) { listOf(1L, "remark $it") }), atOnce = 2)
                gateway.together.get() shouldBe 2
            }
        }

        "the wait for a place is not counted to a call's time" {
            StandInGateway().use { gateway ->
                val quick =
                    compiled.with(
                        compiled.llmTexts.mapValues { it.value.copy(timeout = Duration.ofSeconds(2)) },
                    )
                repeat(4) { gateway.stays(Duration.ofMillis(700), type("no_request")) }
                gateway.decide(door(*Array(4) { listOf(1L, "remark $it") }), recipe = quick, atOnce = 1)
                gateway.asked shouldHaveSize 4
            }
        }

        "a call whose own time is over fails, also when the step has more" {
            StandInGateway().use { gateway ->
                val quick =
                    compiled.with(
                        compiled.llmTexts.mapValues { it.value.copy(timeout = Duration.ofMillis(300), sends = 1) },
                    )
                gateway.stays(Duration.ofSeconds(30), type("no_request"))
                val e = shouldThrow<NotDecided> { gateway.decide(door(listOf(1L, "come")), recipe = quick) }
                e.message shouldBe "an LLM call of the recipe $RECIPE failed: llm-unavailable"
            }
        }

        "when the time is over during a call, the step says so and does not wait for it" {
            StandInGateway().use { gateway ->
                gateway.stays(Duration.ofSeconds(90))
                val took =
                    measureTimeMillis {
                        val e =
                            shouldThrow<NotDecided> {
                                gateway.decide(door(listOf(1L, "come")), timeout = Duration.ofSeconds(4))
                            }
                        e.message shouldBe "the recipe $RECIPE was not decided within 4000 ms"
                    }
                took shouldBeLessThan 60_000
            }
        }

        "a call that waited out the step's time is told as the step's end, also by a clock that is early" {
            // One clock for the step and for the call. It stands still but for the wait, which ends a millisecond early: a
            // timer counts whole ones, so that is as early as it can be.
            var clock = 0L
            val http =
                mockk<HttpClient> {
                    every { sendAsync(any(), any<HttpResponse.BodyHandler<String?>>()) } answers {
                        clock += firstArg<HttpRequest>().timeout().get().toNanos() - 1_000_000
                        CompletableFuture.failedFuture(HttpTimeoutException("request timed out"))
                    }
                }
            val client = LlmGateway(LlmConfig.of("http://127.0.0.1:1", "k", "c")!!, http) { clock }
            val step =
                Decisions(
                    door(listOf(1L, "come")),
                    1000,
                    1_000_000,
                    Long.MAX_VALUE,
                    now = { clock },
                    typist = Typist(client, 4, 500, 3),
                )
            // The call's own limit is 20 seconds.
            for ((seconds, said) in listOf(
                4L to "the recipe $RECIPE was not decided within 4000 ms",
                21L to "an LLM call of the recipe $RECIPE failed: llm-unavailable",
            )) {
                val e = shouldThrow<NotDecided> { step.decide(ask(compiled, 1, Duration.ofSeconds(seconds))) }
                e.message shouldBe said
            }
        }

        "an answer that comes when the step's time is over is not used" {
            StandInGateway().use { gateway ->
                val over = AtomicBoolean()
                gateway.answering = {
                    over.set(true)
                    type("release_now")
                }
                val limit = Duration.ofSeconds(120)
                // The step's clock alone is past its end; the call still gets its answer.
                val late =
                    Decisions(
                        door(listOf(1L, "come")),
                        1000,
                        1_000_000,
                        Long.MAX_VALUE,
                        now = { System.nanoTime() + if (over.get()) limit.toNanos() else 0 },
                        typist = Typist(gateway.client, 4, 500, 3),
                    )
                val e = shouldThrow<NotDecided> { late.decide(ask(compiled, 1, limit)) }
                e.message shouldBe "the recipe $RECIPE was not decided within 120000 ms"
                gateway.asked shouldHaveSize 1
            }
        }

        "a text that waits for its place when the step's time is over is not sent" {
            StandInGateway().use { gateway ->
                val over = AtomicBoolean()
                gateway.answering = {
                    over.set(true)
                    type("hold")
                }
                val limit = Duration.ofSeconds(120)
                val start = System.nanoTime()
                val texts = door(listOf(1L, "come"), listOf(1L, "wait"), listOf(1L, "go"))
                // From the first answer on the step's end is a millisecond ago.
                val late =
                    Decisions(
                        texts,
                        1000,
                        1_000_000,
                        Long.MAX_VALUE,
                        now = { if (over.get()) start + limit.toNanos() + 1_000_000 else start },
                        typist = Typist(gateway.client, 1, 500, 3),
                    )
                shouldThrow<NotDecided> { late.decide(ask(compiled, 1, limit)) }.message shouldBe
                    "the recipe $RECIPE was not decided within 120000 ms"
                gateway.asked shouldHaveSize 1
            }
        }

        "a call without a number of sends has the service's own" {
            StandInGateway().use { gateway ->
                repeat(3) { gateway.says("no") }
                val silent = compiled.with(compiled.llmTexts.mapValues { it.value.copy(sends = null) })
                shouldThrow<NotDecided> { gateway.decide(door(listOf(1L, "come")), recipe = silent) }
                gateway.asked shouldHaveSize 3
            }
        }

        "a question that was given up because another one failed says so in the record" {
            StandInGateway().use { gateway ->
                val begun = CountDownLatch(1)
                gateway.answering = {
                    if ("wait" in it) {
                        begun.countDown()
                        Thread.sleep(20_000)
                    } else {
                        begun.await()
                    }
                    "no"
                }
                val door = door(listOf(1L, "wait"), listOf(1L, "come"))
                val e = shouldThrow<NotDecided> { gateway.decide(door) }
                e.record
                    .calls()
                    .associate { it.jsonObject.run { ("wait" in "${get("prompt")}") to get("failed") } } shouldBe
                    mapOf(true to JsonPrimitive("given-up"), false to JsonPrimitive("llm-answer-unfit"))
            }
        }

        "an answer that never came leaves the form in which it was asked for" {
            StandInGateway().use { gateway ->
                repeat(2) { gateway.answers(503, "") }
                val e = shouldThrow<NotDecided> { gateway.decide(door(listOf(1L, "come"))) }
                e.code shouldBe FailureCode.of("llm-unavailable")
                e.record.form() shouldBe gateway.asked.first().form
            }
        }

        "a failed call fails the step: the caller has a code, and the record why; no text is in a message or a log" {
            StandInGateway().use { gateway ->
                repeat(2) { gateway.says("$MARKED, certainly", "X-Gateway-Model" to "opus-7") }
                val logged =
                    logged {
                        val e = shouldThrow<NotDecided> { gateway.decide(door(listOf(1L, MARKED))) }
                        e.message shouldBe "an LLM call of the recipe $RECIPE failed: llm-answer-unfit"
                        e.code shouldBe FailureCode.of("llm-answer-unfit")
                        val cause = (e.record["cause"] as JsonPrimitive).content
                        cause shouldContain "opus-7"
                        cause shouldNotContain MARKED
                        // What was asked is in the protocol alone.
                        e.record.calls().single().jsonObject.let {
                            (it["failed"] as JsonPrimitive).content shouldBe "llm-answer-unfit"
                            "${it["prompt"]}" shouldContain MARKED
                        }
                        e.record.form() shouldBe gateway.asked.first().form
                    }
                logged.forEach { withClue(it.loggerName) { it.formattedMessage shouldNotContain MARKED } }
            }
        }

        "the record has each prompt and answer, and both names of the model" {
            StandInGateway().use { gateway ->
                gateway.says(type("release_now"), "X-Gateway-Model" to "small-2026")
                val record = gateway.decide(door(listOf(1L, "come"), listOf(1L, "come"), listOf(1L, null))).record
                val call =
                    record
                        .getValue("llmCalls")
                        .jsonArray
                        .single()
                        .jsonObject
                call - "fingerprint" - "asked" shouldBe
                    json(
                        """{"relation": "typing", "call": "order_remark_type", "model": "typing-small", "rows": 3,
                            "withoutText": 1, "form": "${gateway.asked.single().form}"}""",
                    )
                record.calls().single() shouldBe
                    json(
                        """{"prompt": "A customer wrote this remark on an order: come\nSay what the customer asks for.",
                            "rows": 2, "answer": "{\"remark_type\": \"release_now\"}", "answeredBy": "small-2026",
                            "sends": 1, "records": [{"remark_type": "release_now"}]}""",
                    )
                record.getValue("reads").jsonArray shouldHaveSize 2
            }
        }

        "above the bound of a record it says how many bytes the calls and the rows have, and the decision stands" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }

                fun decided(keep: Long) =
                    decisions(gateway, door(listOf(1L, "p\u0159ije\u010f \"brzy\"\u0000")), keep = keep)
                        .decide(ask(compiled, 1, Duration.ofSeconds(120)))
                val whole = decided(1_000_000).record
                for ((part, values) in listOf("llmCalls" to "", "inputs" to ", \"values\": 7")) {
                    val bytes =
                        whole
                            .getValue(part)
                            .toString()
                            .toByteArray()
                            .size
                    decided(bytes.toLong()).record[part] shouldBe whole[part]
                    val less = decided(bytes - 1L)
                    val size = json("""{"notKept": true, "bytes": $bytes$values}""").jsonObject
                    if (part == "inputs") {
                        less.record[part] shouldBe size
                    } else {
                        val call =
                            whole
                                .getValue(part)
                                .jsonArray
                                .single()
                                .jsonObject
                        val textless = JsonObject(call - "asked")
                        less.record[part] shouldBe JsonObject(size + ("calls" to JsonArray(listOf(textless))))
                        call["form"] shouldBe JsonPrimitive(gateway.asked.last().form)
                    }
                    less.verdicts.rows
                        .single()
                        .route shouldBe "release"
                }
            }
        }

        "what an LLM was asked and has answered counts as held, and is told only when it is too much" {
            val long = "x".repeat(100_000)
            val sizes = mutableListOf<Long>()

            fun decided(most: Long) =
                StandInGateway().use { gateway ->
                    gateway.answering = { type(long) }
                    val asked = ask(compiled, 1, Duration.ofSeconds(120))
                    decisions(gateway, door(listOf(1L, "come"), listOf(1L, "go")), held = most)
                        .decide(asked) { bytes, _ -> sizes += bytes }
                }
            decided(Long.MAX_VALUE)
            sizes.single() shouldBeLessThan 1_000
            sizes.clear()
            // Two answers, each with its 100,000 letters: the second goes over.
            shouldThrow<NotDecided> { decided(150_000) }
            sizes shouldHaveSize 2
            val whole = sizes[1]
            whole shouldBeGreaterThan 200_000
            decided(whole)
            val failed = shouldThrow<NotDecided> { decided(whole - 1) }
            failed.message shouldContain "reads more than one decision may hold in memory"
            failed.code shouldBe FailureCode.OWN
        }

        "an LLM is not asked when the questions alone are more than a decision may hold" {
            val sizes = mutableListOf<Long>()
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }
                val decisions = decisions(gateway, door(listOf(1L, "x".repeat(100_000))), held = 150_000)
                val failed =
                    shouldThrow<NotDecided> {
                        decisions.decide(
                            ask(compiled, 1, Duration.ofSeconds(120)),
                        ) { bytes, _ -> sizes += bytes }
                    }
                failed.message shouldContain "reads more than one decision may hold in memory"
                gateway.asked shouldHaveSize 0
            }
            // The row by itself is under the bound; the question has its text once more.
            sizes[0] shouldBeGreaterThan 100_000
            sizes[0] shouldBeLessThan 150_000
        }

        "a large text that many rows have is in the memory once" {
            said(LargeTexts::class.java, LargeTexts.HEAP_MIB) shouldContain
                "asked 1, decided 1: {\"notKept\":true,\"bytes\":"
        }

        "why a candidate has its route is told again from the record, with the gateway gone" {
            val gateway = StandInGateway()
            val door = door(listOf(1L, "come"), listOf(1L, "wait"))
            val decisions = decisions(gateway, door)
            gateway.answering = { type(if ("wait" in it) "hold" else "release_now") }
            val first = decisions.decide(ask(compiled, 1, Duration.ofSeconds(120)))
            gateway.close()
            val asked = gateway.asked.size
            for (who in listOf(decisions, Decisions(door, 1000, 1_000_000, Long.MAX_VALUE))) {
                val again = who.again(RECIPE, compiled, json("${first.record}").jsonObject, Duration.ofSeconds(30))!!
                again.explained shouldBe first.explained
                // What was asked and read is in the first record, and is not kept once more.
                for (part in listOf("llmCalls", "inputs")) {
                    first.record.containsKey(part) shouldBe true
                    again.record.containsKey(part) shouldBe false
                }
                again.verdicts.rows.map { it.route to it.because } shouldBe
                    first.verdicts.rows.map { it.route to it.because }
                again.verdicts.rows
                    .single()
                    .route shouldBe "keep"
            }
            gateway.asked shouldHaveSize asked
            door.asked shouldHaveSize 2
        }

        "why each candidate of a batch has its route is told again from what was staged, with the gateway gone" {
            val gateway = StandInGateway()
            gateway.answering = { type(if ("wait" in it) "hold" else "release_now") }
            val door =
                PartsDoor(
                    BLOCKS to listOf(BLOCK, listOf(2L) + BLOCK.drop(1)),
                    REMARKS to listOf(listOf(1L, "wait"), listOf(2L, "come")),
                )
            val decisions = decisions(gateway, door)
            val batch = decisions.decide(ask(compiled, null, Duration.ofSeconds(120)))
            gateway.close()
            batch.record.containsKey("inputs") shouldBe false
            val staging = LocalStagingStore(Files.createTempDirectory("typed-batch"))
            val ref = "runs/$RUN/steps/verdict.1.inputs.jsonl"
            checkNotNull(batch.inputs).stage(staging, ref, Duration.ofSeconds(30)).keys shouldBe
                setOf("ref", "rows", "bytes", "sha256")
            val kept =
                RecordedDecision(
                    RECIPE,
                    compiled,
                    json("${batch.record}").jsonObject,
                    BatchInputs.tables(staging.get(ref)),
                )
            batch.verdicts.rows.map { it.route } shouldBe listOf("keep", "release")
            for ((id, given) in listOf(1, 2).zip(batch.verdicts.rows)) {
                val key = checkNotNull(kept.candidate(json("""{"block_id": $id}""").jsonObject))
                decisions
                    .again(kept, key, Duration.ofSeconds(30))!!
                    .verdicts.rows
                    .map { it.route to it.because } shouldBe listOf(given.route to given.because)
            }
        }

        "rows that a statement over several storages finds, and those of a part, are asked about too" {
            val body = compiled.body
            val remarks = body.islands.single { it.name == "remarks" }
            val output = remarks.outputs.single()
            val own =
                compiled.decision!!
                    .beside
                    .single()
                    .copy(name = "p_remarks")
            val file = "islands/remarks.rows.duckdb.sql"
            val combined =
                RecipePiece(
                    body.copy(
                        islands =
                            body.islands - remarks +
                                remarks.copy(
                                    outputs =
                                        listOf(
                                            output.copy(
                                                storage = null,
                                                combine =
                                                    ManifestCombine(file, parts = listOf("p_remarks", "p_1897a3c3")),
                                            ),
                                        ),
                                ),
                        recipe = body.recipe.copy(parts = body.recipe.parts + own),
                    ),
                    compiled.texts() +
                        (
                            file to
                                "SELECT r.block_id, upper(r.remark) AS remark FROM p_remarks r " +
                                "JOIN p_1897a3c3 b ON b.block_id = r.block_id"
                        ),
                    compiled.llmTexts,
                )
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }
                val decided = gateway.decide(door(listOf(1L, "come"), listOf(2L, "wait")), recipe = combined)
                decided.verdicts.rows
                    .single()
                    .remarks shouldBe listOf(Remark("COME", "release_now"))
                gateway.asked shouldHaveSize 1
            }
            val candidates =
                RecipePiece(
                    body.copy(
                        recipe =
                            body.recipe.copy(
                                llmCalls =
                                    body.recipe.llmCalls.map { call ->
                                        val param =
                                            call.input.params
                                                .single()
                                                .copy(column = "state")
                                        call.copy(input = call.input.copy(island = "blocks", params = listOf(param)))
                                    },
                            ),
                    ),
                    compiled.texts(),
                    compiled.llmTexts,
                )
            StandInGateway().use { gateway ->
                gateway.answering = { type("release_now") }
                val door = door()
                gateway
                    .decide(door, recipe = candidates)
                    .verdicts.rows
                    .single()
                    .remarks shouldBe
                    listOf(Remark("active", "release_now"))
                // The candidates are read once.
                door.asked shouldHaveSize 1
            }
        }
    })

/** A decision over rows whose texts would need more than the whole heap, were each of them there by itself. */
internal object LargeTexts {
    const val HEAP_MIB = 160

    @JvmStatic
    fun main(args: Array<String>) {
        val text = "x".repeat(1024 * 1024)
        val recipe =
            WorkflowBundles
                .load(WorkflowBundles.compiledNow())
                .pieces
                .getValue(RECIPE)
                .recipe!!
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val run = CallScope(RUN, "hero", RunIdentity(caller, RunAsRef.Caller, "svc", null))
        val key = mapOf("block_id" to BoundValue("INTEGER", 1L))
        val start = Instant.parse("2026-01-02T03:04:05Z")
        StandInGateway().use { gateway ->
            gateway.answering = { type("release_now") }
            val decided =
                Decisions(
                    door(*Array(HEAP_MIB) { listOf(1L, text) }),
                    1000,
                    1000,
                    Long.MAX_VALUE,
                    typist = Typist(gateway.client, 4, 500, 1),
                ).decide(
                    DecisionAsk(
                        RECIPE,
                        "sha256:f",
                        recipe,
                        run,
                        "verdict",
                        "sha256:m",
                        key,
                        start,
                        Duration.ofSeconds(120),
                    ),
                )
            println("asked ${gateway.asked.size}, decided ${decided.verdicts.rows.size}: ${decided.record["llmCalls"]}")
        }
        System.exit(0)
    }
}

private const val RECIPE = "release_comment_block"
private const val MARKED = "PLEASE-WAIT-4711"
private val RUN = UUID.fromString("7e7a5a52-3f0a-4a43-9d1b-0a5b6a1f2c3d")
private val BLOCKS = listOf("block_id", "order_number", "state")
private val REMARKS = listOf("block_id", "remark")
private val BLOCK = listOf(1L, 10L, "active")

/** Two orders, each with a block that is still active, and these remarks. */
private fun door(vararg remarks: List<Any?>) =
    PartsDoor(BLOCKS to listOf(BLOCK, listOf(2L, 20L, "active")), REMARKS to remarks.toList())

/** The same, from a source that gives these remarks whatever key was asked for. */
private fun loose(vararg remarks: List<Any?>): Door {
    val door = door(*remarks)
    return Door { read ->
        if (read.columns.none { it.name == "remark" }) {
            door.read(read)
        } else {
            ReadResult(Table(read.columns, remarks.toList()), emptySet())
        }
    }
}

/** How many texts belonged to no candidate, and how many had no key. */
private fun JsonObject.strays(): Pair<Int, Int> {
    val call =
        getValue("llmCalls")
            .jsonArray
            .single()
            .jsonObject
    return listOf("withoutCandidate", "withoutKey").map { call[it]?.jsonPrimitive?.int ?: 0 }.let { (a, b) -> a to b }
}

private fun type(item: String) = """{"remark_type": "$item"}"""

private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

private fun Decided.decision(): JsonObject =
    verdicts
        .summary()
        .getValue(Verdicts.DECISIONS)
        .jsonArray
        .single()
        .jsonObject

private fun JsonObject.calls(): JsonArray =
    getValue("llmCalls")
        .jsonArray
        .single()
        .jsonObject
        .getValue("asked")
        .jsonArray

/** The form in which the call was asked; null when the record names none. */
private fun JsonObject.form(): String? =
    getValue("llmCalls")
        .jsonArray
        .single()
        .jsonObject["form"]
        ?.jsonPrimitive
        ?.content

private fun RecipePiece.texts() = RecipePiece.files(body).associate { (file, _) -> file to statement(file) }

/** The same recipe with a key of the type [type], which the manifest calls [typed] in what an LLM answers. */
private fun RecipePiece.keyed(
    type: String,
    typed: String = type,
): RecipePiece {
    fun List<ManifestColumn>.keyed() = map { if (it.name == "block_id") it.copy(type = type) else it }
    val call = recipe.llmCalls.single()
    val columns = call.out.columns.map { if (it.name == "block_id") it.copy(type = typed) else it }
    val with =
        body.copy(
            islands =
                body.islands.map { island ->
                    island.copy(outputs = island.outputs.map { it.copy(columns = it.columns.keyed()) })
                },
            recipe =
                recipe.copy(
                    parts = recipe.parts.map { it.copy(columns = it.columns.keyed()) },
                    llmCalls = listOf(call.copy(out = call.out.copy(columns = columns))),
                ),
        )
    return RecipePiece(with, texts(), llmTexts)
}

/** The same recipe with a call that takes one text apart. */
private fun RecipePiece.split(): RecipePiece {
    val call = recipe.llmCalls.single()
    val item =
        call.schema
            .getValue("properties")
            .jsonObject
            .getValue("remark_type")
    val rows =
        call.copy(
            schema =
                json(
                    """{"type": "array", "items": {"type": "object", "additionalProperties": false,
                        "required": ["part", "remark_type"],
                        "properties": {"part": {"type": "string"}, "remark_type": $item}}}""",
                ).jsonObject,
            out =
                call.out.copy(
                    rows = true,
                    columns = call.out.columns + ManifestLlmColumn("part", "text", "free"),
                ),
        )
    val with: RecipeBody = body.copy(recipe = recipe.copy(llmCalls = listOf(rows)))
    return RecipePiece(with, texts(), mapOf("typing" to LlmCallText("typing-small", "Split: {remark}", 2, null)))
}

/** The same recipe with a template where the call has an item: `release_now` with a day, `no_request` without a parameter. */
private fun RecipePiece.templated(): RecipePiece {
    fun template(
        name: String,
        params: String,
    ) = """{"type": "object", "additionalProperties": false, "required": ["template", "params"],
        "properties": {"template": {"const": "$name"}, "params": {"type": "object", "properties": {$params}}}}"""
    val call = recipe.llmCalls.single()
    val day = """"day": {"type": "string", "format": "date"}"""
    val templates = "${template("release_now", day)}, ${template("no_request", "")}"
    val templated =
        call.copy(
            schema =
                json(
                    """{"type": "object", "additionalProperties": false, "required": ["remark_type"],
                        "properties": {"remark_type": {"oneOf": [$templates]}}}""",
                ).jsonObject,
            out =
                call.out.copy(
                    columns = call.out.columns.map { if (it.of == "closed") it.copy(of = "templated") else it },
                ),
        )
    return RecipePiece(body.copy(recipe = recipe.copy(llmCalls = listOf(templated))), texts(), llmTexts)
}

/** Everything that the service logs while [work] runs, at any level. */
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
