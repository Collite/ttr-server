// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LlmCallText
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.ManifestLlmCall
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.llm.StandInGateway
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.workflow.Typist
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.LlmCase
import java.time.Duration
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The score of an LLM call on its golden set, with a stand-in for the gateway: every score here is counted by hand. */
class GoldenScoreSpec :
    StringSpec({
        val bundle = loaded()

        /** The one form in which the pieces of the bundle ask [name]. */
        fun call(
            name: String = REMARK_TYPE,
            of: Bundle = bundle,
        ): AskedLlmCall = AskedLlmCall.of(of, name).single()

        fun StandInGateway.score(
            set: List<LlmCase>,
            of: AskedLlmCall = call(),
            atOnce: Int = 4,
            most: Int = 500,
            question: Duration = Duration.ofSeconds(20),
            whole: Duration = Duration.ofSeconds(60),
            perMinute: Int = 60_000,
        ): Score =
            runBlocking {
                val config =
                    ChecksConfig(
                        caseTimeout = question,
                        maxScoreCases = most,
                        scoreTimeout = whole,
                        scorePerMinute = perMinute,
                    )
                GoldenScore(client, atOnce, 3, config).measure(of, set, CHECK)
            }

        fun Score.measured() = shouldBeInstanceOf<Score.Measured>()

        fun Score.missing() = shouldBeInstanceOf<Score.None>()

        "seven of ten" {
            StandInGateway().use { gateway ->
                val said =
                    mapOf(
                        "please wait" to "hold",
                        "send it today" to "release_now",
                        "two more, please" to "change_order",
                        "thank you" to "no_request",
                        "is it raining" to "the_weather",
                        "come in the evening" to "hold",
                        "whatever" to "hold",
                    )
                var late = 0
                gateway.answering = { prompt ->
                    val text = said.keys.firstOrNull { "order: $it\n" in prompt }
                    when {
                        text != null -> type(said.getValue(text))
                        "order: at the second try\n" in prompt -> if (late++ == 0) "Certainly!" else type("hold")
                        else -> "I cannot say."
                    }
                }
                val score =
                    gateway
                        .score(
                            listOf(
                                remark("1", "please wait", "hold"),
                                remark("2", "send it today", "release_now"),
                                remark("3", "two more, please", "change_order"),
                                remark("4", "thank you", "no_request"),
                                // What is in no list is unknown, as in a run.
                                remark("5", "is it raining", "unknown"),
                                remark("6", "come in the evening", "change_order"),
                                remark("7", "whatever", "unknown"),
                                remark("8", "at the second try", "hold"),
                                // Nobody is asked about it.
                                remark("9", " \n", "unknown"),
                                remark("10", "never in the form", "hold"),
                            ),
                        ).measured()
                score.cases shouldBe 10
                score.right shouldBe 7
                score.value shouldBe 0.7
                // In the order of the set, whatever was answered first.
                score.wrong shouldBe
                    listOf(
                        """{"case": "6", "missing": [{"remark_type": "change_order"}],
                            "surplus": [{"remark_type": "hold"}]}""",
                        """{"case": "7", "missing": [{"remark_type": "unknown"}],
                            "surplus": [{"remark_type": "hold"}]}""",
                        """{"case": "10", "missing": [{"remark_type": "hold"}], "unfit": true}""",
                    ).map(::json)
                // The first seven once, the eighth twice, the ninth never, the tenth as often as the call may be sent.
                gateway.asked shouldHaveSize 11
            }
        }

        "every send says that it is a check, by which one, and passes by what the gateway keeps" {
            StandInGateway().use { gateway ->
                gateway.says("no")
                gateway.says(type("hold"))
                gateway.score(listOf(remark("a", "wait", "hold"))).measured().right shouldBe 1
                gateway.asked.map { it.headers } shouldBe
                    List(2) {
                        mapOf(
                            "authorization" to "Bearer ttrk-key",
                            "x-cost-center" to "orders-1",
                            "x-turn-ref" to "$CHECK",
                            "x-call-purpose" to "automation-check",
                            "x-gateway-cache" to "bypass",
                            "x-end-user-subject" to null,
                        )
                    }
            }
        }

        "a case asks what a step of a workflow asks with the same values, to the byte" {
            StandInGateway().use { gateway ->
                gateway.answering = { """{"change": {"template": "cancel", "params": {}}}""" }
                val order = call(ORDER_CHANGE)
                val values = mapOf("remark" to BoundValue("text", "keep it \u2028"), "block" to BoundValue("int", 7L))
                runBlocking {
                    Typist(gateway.client, 1, 1, 3)
                        .Session("a step", CHECK, holds = {}) { Duration.ofSeconds(20) }
                        .type(listOf(order.about(values)))
                }
                val case = golden("a", "keep it \u2028", listOf(CANCEL), """{"block": 7}""")
                gateway.score(listOf(case), order).measured().right shouldBe 1
                val (step, check) = gateway.asked
                check.body shouldBe step.body
            }
        }

        "the text of a case is the call's first one as the model declares them, and the others stand beside it" {
            val two =
                loaded("llm_schemas") {
                    it
                        .replace("{ remark: text, block: int }", "{ block: int, remark: text, note: text }")
                        .replace("column block { type: int }] }", "column block { type: int }, $NOTE] }")
                        .replace("order block {block}: {remark}", "order block {block}: {remark} ({note})")
                }
            StandInGateway().use { gateway ->
                gateway.answering = { """{"change": {"template": "cancel", "params": {}}}""" }
                val beside = """{"note": "by phone", "block": 7}"""
                // One text is enough to be asked about, as in a run.
                val set = listOf("not any more", " ").map { golden("on '$it'", it, listOf(CANCEL), beside) }
                gateway.score(set, call(ORDER_CHANGE, two), atOnce = 1).measured().right shouldBe 2
                gateway.asked.map { it.prompt.lineSequence().first() } shouldBe
                    listOf(
                        "A customer wrote on the order block 7: not any more (by phone)",
                        "A customer wrote on the order block 7:   (by phone)",
                    )
            }
        }

        "parameters that are not those of the call, each with a value of its type, are no question" {
            for ((parameters, why) in listOf(
                """{"block": "$MARKED"}""" to "block",
                // In quotes it is a text.
                """{"block": "7"}""" to "block",
                """{"block": 7.5}""" to "block",
                """{"block": [7]}""" to "block",
                null to "block",
                // Also a name can be a text that slipped.
                """{"block": 7, "$MARKED": 1}""" to "block",
                // It would be the text for a second time.
                """{"block": 7, "remark": "$MARKED"}""" to "remark",
            )) {
                StandInGateway().use { gateway ->
                    val case = golden("odd", MARKED, listOf(CANCEL), parameters)
                    val none = gateway.score(listOf(case), call(ORDER_CHANGE)).missing()
                    withClue("$parameters") {
                        none.reason shouldContain "the case odd"
                        none.reason shouldContain why
                        none.reason shouldNotContain MARKED
                        gateway.asked.shouldBeEmpty()
                    }
                }
            }
        }

        "the records of a text are right in any order, each as often as it is expected" {
            val hold = """{"part": "wait", "remark_type": "hold"}"""
            val thanks = """{"part": "thanks", "remark_type": "no_request"}"""
            for ((answered, right) in listOf(
                listOf(thanks, hold) to true,
                listOf(hold, thanks) to true,
                listOf(hold) to false,
                listOf(hold, hold, thanks) to false,
                listOf(hold, hold) to false,
            )) {
                StandInGateway().use { gateway ->
                    gateway.says(rows(answered))
                    val set = listOf(golden("a", "x", listOf(row(hold), row(thanks))))
                    withClue("$answered") {
                        gateway.score(set, call(SPLIT)).measured().right shouldBe if (right) 1 else 0
                    }
                }
            }
        }

        "a free text is right with other blanks, and with no other letter" {
            for ((part, right) in listOf(
                "come  in\nthe morning " to true,
                "come in\u00a0the morning" to true,
                "Come in the morning" to false,
                "come in the morning." to false,
                "" to false,
            )) {
                StandInGateway().use { gateway ->
                    gateway.says(rows(listOf(row("remark_type" to "hold", "part" to part).toString())))
                    val expected = row("part" to "come in the morning", "remark_type" to "hold")
                    val set = listOf(golden("a", "x", listOf(expected)))
                    withClue(part) { gateway.score(set, call(SPLIT)).measured().right shouldBe if (right) 1 else 0 }
                }
            }
        }

        "of a wrong free text it says that it differs, and no word of either" {
            StandInGateway().use { gateway ->
                gateway.says(rows(listOf(row("part" to "$MARKED given", "remark_type" to "hold").toString())))
                gateway.says(rows(listOf(row("part" to "$MARKED given", "remark_type" to "hold").toString())))
                val expected = row("part" to "$MARKED expected", "remark_type" to "hold")
                val other = row("part" to "$MARKED given", "remark_type" to "no_request")
                val set =
                    listOf(
                        golden("text", "x", listOf(expected)),
                        golden("type", "y", listOf(other)),
                    )
                val wrong = gateway.score(set, call(SPLIT), atOnce = 1).measured().wrong
                wrong shouldBe
                    listOf(
                        """{"case": "text", "missing": [{"remark_type": "hold"}], "surplus": [{"remark_type": "hold"}],
                            "textsDiffer": true}""",
                        """{"case": "type", "missing": [{"remark_type": "no_request"}],
                            "surplus": [{"remark_type": "hold"}]}""",
                    ).map(::json)
            }
        }

        "a template is right with its parameters by their value, however the two sides write them" {
            fun template(
                name: String,
                params: String,
            ) = """{"template": "$name", "params": {$params}}"""
            val price = template("change_price", "\"price\": 5.0")
            val noon = "\"day\": \"2027-01-05\", \"before_noon\": true"
            for ((expected, answered, right) in listOf(
                Triple("""{"template": "change_price", "params": {"price": 5}}""", price, true),
                Triple("""{"template": "change_price", "params": {"price": 5.00}}""", price, true),
                Triple("""{"template": "change_price", "params": {"price": 5.01}}""", price, false),
                // As the column of a step has it: the object as a text.
                Triple("\"{\\\"template\\\":\\\"change_price\\\",\\\"params\\\":{\\\"price\\\":5}}\"", price, true),
                Triple(
                    """{"params": {"before_noon": true, "day": "2027-01-05"}, "template": "change_day"}""",
                    template("change_day", noon),
                    true,
                ),
                Triple(
                    """{"template": "change_day", "params": {"day": "2027-01-05", "before_noon": null}}""",
                    template("change_day", noon),
                    false,
                ),
                Triple(
                    """{"template": "change_day", "params": {"day": null, "before_noon": true}}""",
                    template("change_day", "\"day\": null, \"before_noon\": true"),
                    true,
                ),
                Triple("\"unknown\"", template("unknown", ""), true),
                Triple("\"unknown\"", template("a_ship", ""), true),
                Triple("\"unknown\"", price, false),
                Triple("""{"template": "cancel", "params": {}}""", template("cancel", ""), true),
            )) {
                StandInGateway().use { gateway ->
                    gateway.says("""{"change": $answered}""")
                    val set = listOf(golden("a", "x", listOf(row("{\"change\": $expected}")), BLOCK))
                    withClue("$expected / $answered") {
                        gateway.score(set, call(ORDER_CHANGE)).measured().right shouldBe if (right) 1 else 0
                    }
                }
            }
        }

        "of a wrong template it says the name and the parameters of both" {
            StandInGateway().use { gateway ->
                gateway.says("""{"change": {"template": "change_quantity", "params": {"quantity": 6}}}""")
                val expected = row("""{"change": {"template": "change_quantity", "params": {"quantity": 5}}}""")
                val set = listOf(golden("a", "x", listOf(expected), BLOCK))
                val wrong = gateway.score(set, call(ORDER_CHANGE)).measured().wrong

                fun change(quantity: Int) =
                    """[{"change": {"template": "change_quantity", "params": {"quantity": $quantity}}}]"""
                wrong shouldBe
                    listOf(json("""{"case": "a", "missing": ${change(5)}, "surplus": ${change(6)}}"""))
            }
        }

        "a case that expects what the call can never answer is no case, and nobody is asked" {
            fun change(value: String) = Triple(ORDER_CHANGE, listOf(row("""{"change": $value}""")), "change")

            fun params(
                template: String,
                params: String,
                why: String,
            ) = change("""{"template": "$template", "params": {$params}}""").copy(third = why)
            for ((name, expected, why) in listOf(
                Triple(REMARK_TYPE, emptyList<JsonObject>(), "one record"),
                // An answer without a record does not fit; where nothing is found there is a record that says so.
                Triple(SPLIT, emptyList<JsonObject>(), "unknown"),
                // No item of the list may be a text that slipped.
                Triple(REMARK_TYPE, listOf(row("remark_type" to MARKED)), "remark_type"),
                Triple(REMARK_TYPE, listOf(row(MARKED to "hold")), "remark_type"),
                Triple(SPLIT, listOf(row("remark_type" to "hold")), "part"),
                // What no list has is unknown, and a free text is always a text.
                Triple(REMARK_TYPE, listOf(row("""{"remark_type": null}""")), "remark_type"),
                Triple(SPLIT, listOf(row("""{"part": null, "remark_type": "hold"}""")), "part"),
                Triple(SPLIT, listOf(row("""{"part": ["$MARKED"], "remark_type": "hold"}""")), "part"),
                // A template is written as the compiler takes it: both names, every parameter, one way to say unknown.
                change("\"$MARKED\""),
                change("\"cancel\""),
                change("""{"template": "cancel"}"""),
                change("""{"template": "$MARKED", "params": {}}"""),
                change("""{"template": "unknown", "params": {}}"""),
                params("change_day", "\"day\": null", "before_noon"),
                params("change_quantity", "\"quantity\": 1, \"$MARKED\": 1", "change_quantity"),
                // The build looks at the types too; a set of an older build comes here without that.
                params("change_quantity", "\"quantity\": \"$MARKED\"", "quantity"),
                params("change_quantity", "\"quantity\": \"1\"", "quantity"),
                params("change_quantity", "\"quantity\": 1.5", "quantity"),
                params("change_day", "\"day\": \"2027-02-30\", \"before_noon\": true", "day"),
                params("change_day", "\"day\": null, \"before_noon\": \"true\"", "before_noon"),
                // More digits than a decimal has here, which no build refuses.
                params("change_price", "\"price\": 1${"0".repeat(38)}", "38 digits"),
            )) {
                StandInGateway().use { gateway ->
                    val case = golden("odd", "x", expected, BLOCK.takeIf { name == ORDER_CHANGE })
                    val none = gateway.score(listOf(case), call(name)).missing()
                    withClue("$name $expected") {
                        none.reason shouldContain "the case odd"
                        none.reason shouldContain why
                        none.reason shouldNotContain MARKED
                        gateway.asked.shouldBeEmpty()
                    }
                }
            }
        }

        "without an answer to each text there is no score: it says why and at which case, and asks no more" {
            for ((status, headers, code) in listOf(
                Triple(429, listOf("x-gateway-reason" to "budget_exceeded"), "llm-refused"),
                Triple(404, emptyList<Pair<String, String>>(), "llm-refused"),
                Triple(401, emptyList<Pair<String, String>>(), "llm-refused"),
                Triple(503, emptyList<Pair<String, String>>(), "llm-unavailable"),
            )) {
                StandInGateway().use { gateway ->
                    gateway.says(type("hold"))
                    // As many as the call has sends.
                    repeat(2) { gateway.answers(status, MARKED, *headers.toTypedArray()) }
                    val set = listOf("one", "two", "three", "four").map { remark(it, "text $it", "hold") }
                    val none = gateway.score(set, atOnce = 1).missing()
                    withClue("$status") {
                        none.code shouldBe code
                        none.reason shouldContain "the case two"
                        none.reason shouldNotContain MARKED
                        gateway.asked.size shouldBeLessThanOrEqual 3
                        gateway.asked.none { "text three" in it.prompt } shouldBe true
                    }
                }
            }
        }

        "a text that the provider refuses is a wrong case, as a run would fail at it, and the others are asked" {
            StandInGateway().use { gateway ->
                gateway.says(type("hold"))
                gateway.answers(400, MARKED)
                gateway.says(type("no_request"))
                val set = listOf("one", "two", "three").map { remark(it, "$MARKED $it", "hold") }
                val score = gateway.score(set, atOnce = 1).measured()
                score.right shouldBe 1
                score.cases shouldBe 3
                score.wrong shouldBe
                    listOf(
                        """{"case": "two", "missing": [{"remark_type": "hold"}], "refused": true}""",
                        """{"case": "three", "missing": [{"remark_type": "hold"}],
                            "surplus": [{"remark_type": "no_request"}]}""",
                    ).map(::json)
                // It is refused once: the same text would be refused again.
                gateway.asked shouldHaveSize 3
            }
        }

        "when no text is answered and each is refused, it is the call, and there is no score" {
            StandInGateway().use { gateway ->
                repeat(2) { gateway.answers(400, MARKED) }
                // The blank one is right without anybody's answer.
                val set = listOf(remark("a", "x", "hold"), remark("b", "y", "hold"), remark("c", " ", "unknown"))
                val none = gateway.score(set, atOnce = 1).missing()
                none.code shouldBe "llm-refused"
                none.reason shouldNotContain MARKED
            }
            StandInGateway().use { gateway ->
                gateway.answers(400, MARKED)
                // An answer that does not fit is one all the same.
                repeat(2) { gateway.says("no") }
                val set = listOf(remark("a", "x", "hold"), remark("b", "y", "hold"))
                gateway.score(set, atOnce = 1).measured().right shouldBe 0
            }
        }

        "a set of blank texts alone has a score, and nobody is asked" {
            StandInGateway().use { gateway ->
                val set = listOf(remark("a", "", "unknown"), remark("b", " ", "hold"))
                gateway.score(set).measured().value shouldBe 0.5
                gateway.asked.shouldBeEmpty()
            }
        }

        "only so many sends leave in a minute, the repeated ones among them" {
            StandInGateway().use { gateway ->
                gateway.says("no")
                gateway.answering = { type("hold") }
                val set = List(6) { remark("$it", "text $it", "hold") }
                val begun = System.nanoTime()
                gateway.score(set, perMinute = 600).measured().right shouldBe 6
                gateway.asked shouldHaveSize 7
                // One in each tenth of a second, and the first at once.
                Duration.ofNanos(System.nanoTime() - begun) shouldBeGreaterThanOrEqualTo Duration.ofMillis(600)
            }
        }

        "the wait for the next send is not counted to the time of a question" {
            StandInGateway().use { gateway ->
                gateway.says("no")
                gateway.answering = { type("hold") }
                // Within a second of its own it is sent again after one and a half.
                val asked = call().with(timeout = Duration.ofSeconds(1))
                gateway.score(listOf(remark("a", "x", "hold")), asked, perMinute = 40).measured().right shouldBe 1
                gateway.asked shouldHaveSize 2
            }
        }

        "an answer that does not come in the time of a question makes no score" {
            StandInGateway().use { gateway ->
                gateway.stays(Duration.ofSeconds(20))
                val none = gateway.score(listOf(remark("a", "wait", "hold")), call().with(timeout = QUICK)).missing()
                none.code shouldBe "llm-unavailable"
                none.reason shouldContain "the case a"
            }
        }

        "a call without a time of its own has the check's" {
            StandInGateway().use { gateway ->
                gateway.stays(Duration.ofSeconds(20))
                val set = listOf(golden("a", "x", listOf(row("part" to "x", "remark_type" to "hold"))))
                gateway.score(set, call(SPLIT), question = QUICK).missing().code shouldBe "llm-unavailable"
            }
        }

        "a limit of the gateway is waited out, also when it comes more often than the call is sent" {
            StandInGateway().use { gateway ->
                repeat(3) { gateway.answers(429, "{}", "Retry-After" to "1") }
                gateway.answering = { type("hold") }
                val set = listOf(remark("a", "wait", "hold"), remark("b", "wait a little", "hold"))
                gateway.score(set, atOnce = 1).measured().right shouldBe 2
                gateway.asked shouldHaveSize 5
            }
        }

        "a limit that lasts longer than the whole measurement may take makes no score" {
            StandInGateway().use { gateway ->
                gateway.answers(429, "{}", "Retry-After" to "3600")
                gateway.answering = { type("hold") }
                val none = gateway.score(listOf(remark("a", "x", "hold")), whole = Duration.ofSeconds(2)).missing()
                none.code shouldBe "llm-busy"
                gateway.asked shouldHaveSize 1
            }
        }

        "a NUL in the name of a case is left out, for the ledger takes none" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("no_request") }
                val wrong =
                    gateway
                        .score(listOf(remark("a\u0000b", "please wait", "hold")))
                        .measured()
                        .wrong
                        .single()
                wrong["case"] shouldBe JsonPrimitive("ab")
                val none = gateway.score(listOf(remark("a\u0000b", "please wait", "wait"))).missing()
                none.reason shouldContain "the case ab:"
            }
        }

        "a set over the limit is not measured, and nobody is asked" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("hold") }
                val set = List(3) { remark("$it", "text $it", "hold") }
                val none = gateway.score(set, most = 2).missing()
                none.reason shouldContain "3"
                none.reason shouldContain "2"
                gateway.asked.shouldBeEmpty()
                gateway.score(set, most = 3).measured().right shouldBe 3
            }
        }

        "so many calls are under way together, and no more, and two cases of one text are two questions" {
            StandInGateway().use { gateway ->
                repeat(12) { gateway.stays(Duration.ofMillis(100), type("hold")) }
                gateway.score(List(12) { remark("$it", "the same", "hold") }, atOnce = 3).measured().right shouldBe 12
                gateway.asked shouldHaveSize 12
                gateway.together.get() shouldBe 3
            }
        }

        "every model that has answered is named, and none when the gateway names none" {
            StandInGateway().use { gateway ->
                for (model in listOf("small-7", "large-1", "small-7")) {
                    gateway.says(type("hold"), "X-Gateway-Model" to model)
                }
                val set = List(3) { remark("$it", "text $it", "hold") }
                gateway.score(set, atOnce = 1).measured().models shouldContainExactly listOf("large-1", "small-7")
                gateway.answering = { type("hold") }
                gateway
                    .score(set)
                    .measured()
                    .models
                    .shouldBeEmpty()
            }
        }

        "the form is the sum of the schema that was sent, and an item more in a closed list gives another" {
            StandInGateway().use { gateway ->
                gateway.answering = { type("hold") }
                val set = listOf(remark("a", "wait", "hold"))
                val longer =
                    loaded { text -> text.replace("hold: {", "praise: { description: \"is glad\" },\n        hold: {") }
                val forms =
                    listOf(bundle, longer).map { of ->
                        val asked = AskedLlmCall.of(of, REMARK_TYPE).single { ASKS in it.pieces }
                        gateway.score(set, asked).measured()
                        gateway.asked.last().form shouldBe asked.form
                        asked.form
                    }
                forms[0] shouldNotBe forms[1]
            }
        }

        "a call that a recipe and a step both ask is one, and two when they send two schemas" {
            val one = AskedLlmCall.of(bundle, REMARK_TYPE).single()
            one.pieces shouldContainExactly listOf(ASKS, RECIPE)
            one.fingerprint shouldBe
                bundle.pieces
                    .getValue(ASKS)
                    .manifest.uses
                    .single { it.kind == "llm_call" }
                    .fingerprint
            // As another version of the compiler could write it.
            val two = AskedLlmCall.of(bundle.withOtherForm(), REMARK_TYPE)
            two.map { it.pieces } shouldContainExactly listOf(listOf(ASKS), listOf(RECIPE))
            two.map { it.fingerprint }.toSet() shouldBe setOf(one.fingerprint)
            two.map { it.form }.toSet() shouldHaveSize 2
            AskedLlmCall.of(bundle, "no_such_call").shouldBeEmpty()
        }

        "two calls of one name, each in a package of its own, are two, each with the pieces that use it" {
            val one = AskedLlmCall.of(bundle, REMARK_TYPE).single()
            val two = AskedLlmCall.of(bundle.withOtherCall(), REMARK_TYPE)
            two.map { it.fingerprint to it.pieces } shouldContainExactly
                listOf(one.fingerprint to listOf(ASKS), OTHER to listOf(RECIPE))
        }

        "a call that a recipe alone asks is measured as one of a step is" {
            StandInGateway().use { gateway ->
                gateway.says(
                    """{"rows": [{"wish": {"template": "cancel", "params": {}}, "remark_type": "change_order"}]}""",
                )
                val wish = call(WISH)
                wish.pieces shouldContainExactly listOf("wish_block")
                val expected = row("""{"wish": {"template": "cancel", "params": {}}, "remark_type": "change_order"}""")
                val set = listOf(golden("a", "not any more", listOf(expected)))
                gateway.score(set, wish).measured().right shouldBe 1
                gateway.asked.single().prompt shouldBe
                    "What does the customer want of us? Say unknown where it is none of these. not any more"
            }
        }

        "a model that an approved call of the served bundle asks is measured freely, any other when the call is named" {
            fun approvals(approved: Boolean) = ApprovalReader { kind, _, _ -> kind == "llm_call" && approved }
            val small = ScoredModels.of(bundle, approvals(true))
            small shouldBe setOf("typing-small")
            ScoredModels.of(bundle, approvals(false)).shouldBeEmpty()
            for ((model, named, models, may) in listOf(
                Asks("typing-small", false, small, true),
                Asks("typing-small", true, small, true),
                Asks("typing-large", false, small, false),
                Asks("typing-large", true, small, true),
                Asks("typing-small", false, emptySet(), false),
                Asks("typing-small", true, emptySet(), true),
            )) {
                withClue("$model, named: $named, approved: $models") {
                    val refused = ScoredModels.refusal(call().with(model = model), named, models)
                    if (may) refused.shouldBeNull() else refused.shouldNotBeNull() shouldContain model
                }
            }
        }

        "what is kept of a score is all that it is a score of" {
            StandInGateway().use { gateway ->
                gateway.says(type("hold"), "X-Gateway-Model" to "small-7")
                // It is the model's answer also when it does not fit.
                repeat(2) { gateway.says("no", "X-Gateway-Model" to "large-1") }
                val set = listOf(remark("a", "wait", "hold"), remark("b", "later", "hold"))
                gateway.score(set, atOnce = 1).measured().outcome shouldBe
                    json("""{"cases": 2, "right": 1, "score": 0.5, "models": ["large-1", "small-7"]}""")
            }
        }

        "no text of the set, no prompt and no answer is in a score, in a reason or in a log" {
            StandInGateway().use { gateway ->
                val expected = row("part" to "$MARKED 1", "remark_type" to "hold")
                val set = List(4) { golden("case $it", "$MARKED 2", listOf(expected)) }
                gateway.says(rows(listOf(row("part" to "$MARKED 3", "remark_type" to "hold").toString())))
                gateway.says("""{"$MARKED": "$MARKED"}""")
                gateway.says("""{"rows": [{"part": "a", "remark_type": "$MARKED"}]}""")
                gateway.answering = { MARKED }
                val asked = call(SPLIT)
                val lines =
                    logged {
                        val score = gateway.score(set, asked, atOnce = 1).measured()
                        score.right shouldBe 0
                        "${score.outcome} ${score.wrong}" shouldNotContain MARKED
                        repeat(3) { gateway.answers(500, MARKED) }
                        val none = gateway.score(set, asked, atOnce = 1).missing()
                        "$none" shouldNotContain MARKED
                    }
                lines.forEach { it.formattedMessage shouldNotContain MARKED }
                gateway.asked.first().body shouldContain MARKED
            }
        }
    })

private data class Asks(
    val model: String,
    val named: Boolean,
    val approved: Set<String>,
    val may: Boolean,
)

private const val REMARK_TYPE = "order_remark_type"

/** The workflow whose step asks it, and the recipe that does. */
private const val ASKS = "ask_kind"
private const val RECIPE = "release_comment_block"
private const val ORDER_CHANGE = "order_change"
private const val SPLIT = "remark_split"
private const val WISH = "block_wish"
private const val MARKED = "PLEASE-WAIT-4711"
private val CHECK = UUID.fromString("3b0f9f0e-51f7-4f5a-8a51-0b0e0a4d6f10")
private val OTHER = "sha256:" + "6".repeat(64)
private val QUICK: Duration = Duration.ofMillis(400)
private const val BLOCK = """{"block": 1}"""
private const val NOTE = "def column note { type: text, optional: true }"
private val CANCEL = row("""{"change": {"template": "cancel", "params": {}}}""")

private fun AskedLlmCall.with(
    model: String = text.model,
    timeout: Duration? = text.timeout,
): AskedLlmCall = with(LlmCallText(model, text.prompt, text.sends, timeout))

/** The sample bundles, with the text of [model] as [change] makes it. */
private fun loaded(
    model: String = "operations",
    change: ((String) -> String)? = null,
): Bundle {
    val dir = WorkflowBundles.compiledNow()
    try {
        val file = dir.resolve("automation/$model.ttrm")
        val text = file.readText()
        change?.let { file.writeText(it(text).also { new -> check(new != text) { "nothing is changed in $file" } }) }
        return WorkflowBundles.load(dir, compared = false)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

/** With the recipe's schema of the same call in another order. */
private fun Bundle.withOtherForm() =
    withRecipe(pieces.getValue(RECIPE).manifest) { call ->
        call.copy(
            schema =
                JsonObject(
                    call.schema.entries
                        .reversed()
                        .associate { it.key to it.value },
                ),
        )
    }

/** With another call of the same name in the recipe. */
private fun Bundle.withOtherCall(): Bundle {
    val manifest = pieces.getValue(RECIPE).manifest
    val uses = manifest.uses.map { if (it.kind == "llm_call") it.copy(fingerprint = OTHER) else it }
    return withRecipe(manifest.copy(uses = uses)) { it.copy(llmCall = it.llmCall.copy(fingerprint = OTHER)) }
}

private fun Bundle.withRecipe(
    manifest: PieceManifest,
    change: (ManifestLlmCall) -> ManifestLlmCall,
): Bundle {
    val piece = pieces.getValue(RECIPE)
    val recipe = checkNotNull(piece.recipe)
    val calls = recipe.recipe.llmCalls.map(change)
    val body = recipe.body.copy(recipe = recipe.recipe.copy(llmCalls = calls))
    val files = RecipePiece.files(body).associate { (file, _) -> file to recipe.statement(file) }
    val other = LoadedPiece(manifest, piece.bpmn, RecipePiece(body, files, recipe.llmTexts))
    return copy(pieces = pieces + (RECIPE to other))
}

/** A case as the compiler's reader gives it, to whom JSON is YAML. [parameters] are those beside the text. */
private fun golden(
    name: String,
    text: String,
    rows: List<JsonObject>,
    parameters: String? = null,
): LlmCase {
    val case =
        buildJsonObject {
            put("name", name)
            put("text", text)
            parameters?.let { put("parameters", json(it)) }
            putJsonObject("result") { put("rows", JsonArray(rows)) }
        }
    val file = """{"piece": {"kind": "llm_call", "name": "any"}, "cases": [$case]}"""
    return (CaseFile.parse(file) as CaseFile.GoldenSet).cases.single()
}

private fun remark(
    name: String,
    text: String,
    type: String,
) = golden(name, text, listOf(row("remark_type" to type)))

private fun type(item: String) = """{"remark_type": "$item"}"""

private fun rows(records: List<String>) = """{"rows": ${records.joinToString(",", "[", "]")}}"""

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private fun row(text: String) = json(text)

private fun row(vararg fields: Pair<String, String>) =
    JsonObject(fields.associate { (name, value) -> name to JsonPrimitive(value) })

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
