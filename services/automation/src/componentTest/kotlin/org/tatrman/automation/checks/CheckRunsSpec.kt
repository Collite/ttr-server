// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.BoundedStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.workflow.TypingStepsSpec
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.text
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Golden cases of a recipe and a workflow run by the service: the same steps as in any run, answered from the case. */
class CheckRunsSpec :
    StringSpec({
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
        }
        afterEach {
            dir.toFile().deleteRecursively()
            OwnStores.clear()
        }

        /** What a database holds that a dry run is asked of. */
        fun parts() =
            PartsDoor(
                BLOCKS to listOf(listOf(7L, 10L, "active"), listOf(8L, 20L, "removed"), TypingStepsSpec.BLOCK),
                listOf("block_id", "remark") to TypingStepsSpec.REMARKS,
                listOf("line_id", "quantity", "item") to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                listOf("line_id", "low", "high") to listOf(listOf(1L, 6L, 9L)),
                listOf("block_id", "substitute_agreed") to listOf(listOf(5L, false)),
            ).apply { answers = ::blocks }

        /** Nobody outside was asked, by no kind of step. */
        fun CheckRig.untouched() {
            withClue("the door and the target") { outside.met.shouldBeEmpty() }
            withClue("the gateway") { gateway.asked.shouldBeEmpty() }
        }

        /** Runs [cases] of [name] and returns the answer; nothing may have been reached. */
        fun answer(
            kind: String,
            name: String,
            vararg cases: JsonObject,
            config: ChecksConfig = ChecksConfig(),
            staging: StagingStore = OwnStores.next(),
            also: (CheckRig, JsonObject) -> Unit = { _, _ -> },
        ): JsonObject {
            dir.withCases(kind, name, *cases)
            return CheckRig(dir, config = config, staging = staging).use { rig ->
                rig.checked("$kind:$name").also {
                    rig.untouched()
                    also(rig, it)
                }
            }
        }

        fun JsonObject.shouldPass() =
            withClue("$this") {
                passed().values.toSet() shouldBe setOf(JsonPrimitive(true))
                getValue("cases").jsonArray.map { it.jsonObject.getValue("diff") }.toSet() shouldBe setOf(json("{}"))
            }

        // What is done with a case of the service's own making.

        "a case that the service made passes once its write has an outcome and its result says what comes of it" {
            CheckRig(dir).use { rig ->
                val made =
                    rig.recorded(
                        "the block is active",
                        "try_block",
                        """{"block": 7}""",
                        parts(),
                        outcomes = mapOf("release" to DONE),
                        expected = """{"effects": [{"step": "release", "effect": "done_confirmed", "code": 0}]}""",
                    )
                dir.withCases("workflow", "try_block", made)
                rig.next()
                val answer = rig.checked("workflow:try_block")
                answer.shouldPass()
                rig.untouched()
                answer.text("bundleId") shouldBe
                    rig.replica.bundles.served
                        ?.id
                answer.getValue("withoutCases").jsonArray.shouldBeEmpty()
                answer.getValue("scores").jsonArray.shouldBeEmpty()
                answer.case("the block is active").let {
                    it.text("piece") shouldBe "workflow:try_block"
                    it.text("fingerprint") shouldBe
                        rig.replica.bundles.served!!
                            .pieces
                            .getValue("try_block")
                            .manifest.fingerprints.text
                }
            }
        }

        "the same case fails while its result still says that the write was skipped" {
            CheckRig(dir).use { rig ->
                val made =
                    rig.recorded("old", "try_block", """{"block": 7}""", parts(), outcomes = mapOf("release" to DONE))
                dir.withCases("workflow", "try_block", made)
                rig.next()
                val case = rig.checked("workflow:try_block").case("old")
                case.getValue("passed") shouldBe JsonPrimitive(false)
                case.diff("effects") shouldBe
                    listOf(
                        json(
                            """{"step": "release", "field": "effect",
                                "expected": "skipped", "came": "done_confirmed"}""",
                        ),
                    )
            }
        }

        // Every kind of step, with a door, a gateway and a target that nobody may reach.

        for (row in listOf(
            Kind("a query, a decision by a key, a write and a batch", "try_block", """{"block": 7}""", "release"),
            Kind("a recipe that asks an LLM", "decide_typed", """{"block": 1}""", says = TYPED),
            Kind("an LLM asked by a step, and a write in a branch", "ask_kind", NOTE, "release", TYPED),
            Kind("a call that answers rows", "ask_parts", NOTE, says = """{"rows": [{"part": "wait", $REMARK}]}"""),
            Kind("an LLM that fills templates", "decide_wish", """{"block": 1}""", says = WISH),
            Kind("a recipe that is given a set", "decide_given", """{"order": 3}"""),
            Kind("one recipe asked by two steps", "decide_twice", """{"block": 7}"""),
        )) {
            "nothing leaves the service: ${row.what}" {
                CheckRig(dir).use { rig ->
                    val made =
                        rig.recorded(
                            "it",
                            row.workflow,
                            row.key,
                            parts(),
                            row.says,
                            listOfNotNull(row.write).associateWith { DONE },
                            row.write?.let { """{"effects": [{"step": "$it", "effect": "done_confirmed"}]}""" } ?: "{}",
                        )
                    dir.withCases("workflow", row.workflow, made)
                    rig.next()
                    val answer = rig.checked("workflow:${row.workflow}")
                    answer.shouldPass()
                    rig.untouched()
                    // Every step that the live run performed was performed here too.
                    val (live, check) =
                        rig.replica.rig
                            .rows("SELECT id::text FROM automation.runs ORDER BY started_at") {
                                UUID.fromString(it.getString(1))
                            }.map { run ->
                                rig.replica.rig
                                    .journal(run)
                                    .map { it.substringBefore(' ') }
                            }
                    check shouldBe live
                }
            }
        }

        "a recipe that asks an LLM is checked by itself, and without the LLM's answers it fails" {
            CheckRig(dir).use { rig ->
                val typed = rig.recorded("typed", "decide_typed", """{"block": 1}""", parts(), TYPED)
                val response =
                    typed
                        .getValue("responses")
                        .jsonObject
                        .getValue("verdict")
                        .jsonObject
                val decision =
                    typed
                        .getValue("result")
                        .jsonObject
                        .getValue("decisions")
                        .jsonArray
                        .single()
                        .jsonObject
                // By itself the recipe is decided in the one step that the service makes for it.
                val expected = JsonObject(decision - "recipe" + ("step" to JsonPrimitive("decide")))

                fun case(
                    name: String,
                    response: JsonObject,
                ) = goldenCase(
                    name,
                    """{"recipe": "release_comment_block", "key": {"block_id": 1}}""",
                    """{"decide": $response}""",
                    """{"status": "done", "decisions": [$expected]}""",
                )
                "$expected" shouldContain "\"hold\""
                dir.withCases(
                    "recipe",
                    "release_comment_block",
                    case("with", response),
                    case("without", JsonObject(response - "answers")),
                )
                rig.next()
                val answer = rig.checked("recipe:release_comment_block")
                withClue("$answer") {
                    answer.case("with").getValue("passed") shouldBe JsonPrimitive(true)
                    answer.case("without").getValue("passed") shouldBe JsonPrimitive(false)
                    answer.case("without").text("reason") shouldContain
                        "the case has no answer for the step decide"
                }
                rig.untouched()
            }
        }

        // One recipe is decided in several places of a run, and each has its own answer.

        "two steps that ask one recipe for one key get each their own rows" {
            answer(
                "workflow",
                "decide_twice",
                goldenCase(
                    "it changed in between",
                    """{"workflow": "decide_twice", "key": {"block": 7}}""",
                    """{"verdict": ${state(7, "active")}, "again": ${state(7, "removed")}}""",
                    """{"status": "done",
                        "decisions": [{"step": "verdict", "candidate": {"block_id": 7}, "route": "active"},
                                      {"step": "again", "candidate": {"block_id": 7}, "route": "not_active"}]}""",
                ),
            ).shouldPass()
        }

        "each round's decisions get the answers of that round, and one that has none fails the case" {
            val blocks = listOf(5, 6).joinToString { """{"block_id": $it, "block_type": "stock"}""" }
            val answers =
                mapOf(
                    "blocks" to """{"rows": [$blocks]}""",
                    "per_block[0]/verdict" to state(5, "active"),
                    "per_block[0]/lines/seen/verdicts" to line(quantity = 5),
                    "per_block[1]/verdict" to state(6, "removed"),
                    "per_block[1]/lines/seen/verdicts" to line(quantity = 10),
                )

            fun case(
                name: String,
                answers: Map<String, String>,
                result: String,
            ) = goldenCase(
                name,
                """{"workflow": "judge_each", "key": {"order": 3}}""",
                answers.entries.joinToString(prefix = "{", postfix = "}") { (step, answer) -> "\"$step\": $answer" },
                result,
            )
            val whole =
                """{"status": "done",
                    "rounds": [{"step": "per_block", "round": 0, "outcome": "done"},
                               {"step": "per_block", "round": 1, "outcome": "done"}],
                    "decisions": [
                        {"step": "per_block[0]/verdict", "candidate": {"block_id": 5}, "route": "active"},
                        {"step": "per_block[0]/lines/seen/verdicts", "candidate": {"line_id": 1}, "route": "short"},
                        {"step": "per_block[1]/verdict", "candidate": {"block_id": 6}, "route": "not_active"},
                        {"step": "per_block[1]/lines/seen/verdicts", "candidate": {"line_id": 1}, "route": "over"}]}"""
            val left = "per_block[1]/verdict"
            answer(
                "workflow",
                "judge_each",
                case("whole", answers, whole),
                // The run itself goes on and is `partial`, as this one says.
                case("less", answers - left, """{"status": "partial"}"""),
            ).let {
                withClue("$it") {
                    it.case("whole").getValue("diff") shouldBe json("{}")
                    it.case("whole").getValue("passed") shouldBe JsonPrimitive(true)
                    it.case("less").getValue("passed") shouldBe JsonPrimitive(false)
                    it.case("less").text("reason") shouldBe "the case has no answer for the step $left"
                }
            }
        }

        "a loop, a workflow in it and a write in a round are answered by their paths" {
            val round = "per_block[0]"
            val answer =
                answer(
                    "workflow",
                    "release_each",
                    goldenCase(
                        "one block",
                        """{"workflow": "release_each", "key": {"order": 3}}""",
                        """{"blocks": {"rows": [{"block_id": 5, "block_type": "stock"}]},
                            "$round/checked/said/block": {"rows": [{"block_type": "stock", "remark": null}]},
                            "$round/freed": $DONE}""",
                        """{"status": "done", "returned": {"order": 3},
                            "rounds": [{"step": "per_block", "round": 0, "outcome": "done"}],
                            "effects": [{"step": "$round/freed", "effect": "done_confirmed"}]}""",
                    ),
                )
            answer.shouldPass()
        }

        // A changed rule.

        "one changed rule fails exactly the case that it decides, and says what was expected and what came" {
            val cases =
                listOf("active" to "active", "removed" to "not_active", "null" to "hand_over", "asked" to "hand_over")
                    .mapIndexed { i, (state, route) -> stateCase("it is $state", 7L + i, state, route) }
                    .toTypedArray()
            answer("recipe", "still_blocked", *cases).shouldPass()
            WorkflowRig.reset()
            dir.rule("still_blocked", "WHEN 3 THEN CAST('hand_over' AS TEXT)", "WHEN 3 THEN CAST('active' AS TEXT)")
            val changed = answer("recipe", "still_blocked", *cases)
            withClue("$changed") {
                changed.passed() shouldBe
                    mapOf("it is active" to true, "it is removed" to true, "it is null" to false, "it is asked" to true)
                        .mapValues { JsonPrimitive(it.value) }
                changed.case("it is null").diff("decisions") shouldBe
                    listOf(
                        json(
                            """{"step": "decide", "key": {"block_id": 9}, "field": "route",
                                "expected": "hand_over", "came": "active"}""",
                        ),
                    )
            }
        }

        // The outcomes that a person can write.

        for (row in listOf(
            Outcome("Returned, a code that means done", DONE, """"effect": "done_confirmed", "code": 0"""),
            Outcome(
                "Returned, a code that means refused",
                """{"outcome": "Returned", "code": 1, "outs": {}}""",
                """"effect": "refused", "refusedBy": "target", "reason": "the block is already released"""",
            ),
            Outcome(
                "Returned, a code that nobody declared",
                """{"outcome": "Returned", "code": 9, "outs": {}}""",
                """"effect": "done_not_confirmed", "why": "undeclared_code"""",
            ),
            Outcome(
                "Refused, by the policy for the run's identity",
                """{"outcome": "Refused", "by": "policy", "reason": "no", "code": "PERMISSION_DENIED"}""",
                """"effect": "refused", "refusedBy": "policy", "whose": "identity",
                    "reason": "a sentence of last year"""",
                ends = "failed",
            ),
            Outcome(
                "Refused, by the policy for the user",
                """{"outcome": "Refused", "by": "user", "reason": "no", "code": "PERMISSION_DENIED"}""",
                """"effect": "refused", "refusedBy": "policy", "whose": "user"""",
                ends = "failed",
            ),
            Outcome(
                "NotSent, for good",
                """{"outcome": "NotSent", "reason": "no route", "again": false, "code": "connection-unmapped"}""",
                effect = null,
                ends = "failed",
            ),
            // The word that the service has for its own staging store. Here it is the case's.
            Outcome(
                "NotSent, with the code of a store that keeps nothing",
                """{"outcome": "NotSent", "reason": "full", "again": false, "code": "staging-failed"}""",
                effect = null,
                ends = "failed",
            ),
            Outcome(
                "NotSent, each time it is tried",
                """{"outcome": "NotSent", "reason": "nobody is ready", "again": true}""",
                effect = null,
                ends = "failed",
            ),
            Outcome(
                "NoAnswer, of a write that may be sent again",
                """{"outcome": "NoAnswer", "reason": "the line was cut"}""",
                """"effect": "done_not_confirmed", "why": "no_answer"""",
            ),
            Outcome(
                "NoAnswer, of a write that is sent once",
                """{"outcome": "NoAnswer", "reason": "the line was cut"}""",
                """"effect": "done_not_confirmed", "why": "no_answer"""",
                workflow = "write_once",
            ),
            Outcome(
                "TargetError",
                """{"outcome": "TargetError", "code": "57014", "message": "canceled"}""",
                """"effect": "done_not_confirmed", "why": "target_error", "code": "57014"""",
            ),
            // Its reason is the service's sentence, which a case that was made from a run has. It is not compared.
            Outcome(
                "TargetError, of an operation that reads it as a refusal",
                """{"outcome": "TargetError", "code": "57014", "message": "canceled"}""",
                """"effect": "refused", "refusedBy": "target", "code": "57014", "reason": "a sentence of last year"""",
                workflow = "write_settle",
                step = "paid",
                key = INVOICE,
            ),
        )) {
            "the outcome of a write is the case's: ${row.what}" {
                val effects = row.effect?.let { """[{"step": "${row.step}", $it}]""" } ?: "[]"
                val failure =
                    if (row.ends == "failed") """, "failure": {"step": "${row.step}", "kind": "step"}""" else ""
                val case =
                    goldenCase(
                        "it",
                        """{"workflow": "${row.workflow}", "key": ${row.key}}""",
                        """{"${row.step}": ${row.outcome}}""",
                        """{"status": "${row.ends}", "effects": $effects$failure}""",
                    )
                answer("workflow", row.workflow, case).shouldPass()
            }
        }

        "what a write gave back has the types of its operation: what does not fit or has no such name fails the case" {
            val outs =
                mapOf(
                    "balance" to "1199.90",
                    "due" to "\"2026-12-31\"",
                    "booked_at" to "\"2026-12-24T09:30:00+01:00\"",
                    "share" to "0.25",
                    "closed" to "true",
                    "entries" to "3",
                    "said" to "\"thanks\"",
                )

            fun case(
                name: String,
                outs: Map<String, String>,
                code: Int = 0,
                // It names no output: what the case has wrong has to be found without it.
                result: String = """{"status": "done"}""",
            ) = goldenCase(
                name,
                """{"workflow": "write_settle", "key": $INVOICE}""",
                """{"paid": {"outcome": "Returned", "code": $code,
                    "outs": {${outs.entries.joinToString { "\"${it.key}\": ${it.value}" }}}}}""",
                result,
            )
            val good =
                listOf(
                    case(
                        "each of its type",
                        outs,
                        result =
                            """{"status": "done", "returned": {"effect": "done_confirmed", "code": 0, "balance": 1199.90,
                                "due": "2026-12-31", "booked_at": "2026-12-24T08:30:00Z"}}""",
                    ),
                    case(
                        "none of them",
                        outs.mapValues { "null" },
                        result =
                            """{"status": "done", "returned": {"effect": "done_confirmed", "code": 0, "balance": null,
                                "due": null, "booked_at": null}}""",
                    ),
                    case("a refusal that gives nothing back", emptyMap(), code = 1),
                )
            val wrong =
                listOf(
                    Triple("balance", "\"12,50\"", 0),
                    // More digits than the column has: the procedure's own answer would be no value either.
                    Triple("balance", "1199.905", 0),
                    Triple("due", "\"31.1.2026\"", 0),
                    Triple("booked_at", "\"tomorrow\"", 0),
                    Triple("share", "\"a quarter\"", 0),
                    Triple("closed", "\"yes\"", 0),
                    Triple("entries", "3.5", 0),
                    Triple("said", "[\"thank you\"]", 0),
                    Triple("balanse", "7.25", 0),
                    Triple("balanse", "7.25", 1),
                    // The code has a place of its own.
                    Triple("result_code", "4711", 0),
                    Triple("due", "\"31.1.2026\"", 1),
                ).associateBy { (name, value, code) -> "$name $value by the code $code" }
            val cases = good + wrong.map { (what, row) -> case(what, outs + (row.first to row.second), row.third) }
            val answer = answer("workflow", "write_settle", *cases.toTypedArray())
            withClue("$answer") {
                answer.passed() shouldBe
                    good.associate { it.text("name") to JsonPrimitive(true) } +
                    wrong.mapValues { JsonPrimitive(false) }
                for ((what, row) in wrong) {
                    val (name, value) = row
                    withClue(what) {
                        val reason = answer.case(what).text("reason")
                        reason shouldContain "`$name`"
                        reason shouldContain "line "
                        reason shouldNotContain value.trim('"', '[', ']')
                    }
                }
            }
        }

        // A round that fails.

        "a round that fails by the text is expected as a failed one, and the others go on" {
            val expected =
                """{"status": "partial",
                    "rounds": [{"step": "per_block", "round": 0, "outcome": "failed", "item": {"block_type": "credit"}},
                               {"step": "per_block", "round": 1, "outcome": "done"}],
                    "effects": [{"step": "per_block[1]/freed", "effect": "done_confirmed"}]}"""
            val responses =
                """{"blocks": {"rows": [{"block_id": 5, "block_type": "credit"}, {"block_id": 6, "block_type": "stock"}]},
                    "per_block[1]/checked/said/block": {"rows": [{"block_type": "stock", "remark": null}]},
                    "per_block[1]/freed": $DONE}"""
            val request = """{"workflow": "release_each", "key": {"order": 3}}"""
            answer(
                "workflow",
                "release_each",
                goldenCase("as it is", request, responses, expected),
                goldenCase("one more round", request, responses, expected.replace("\"round\": 1", "\"round\": 2")),
            ).let {
                withClue("$it") {
                    it.passed() shouldBe
                        mapOf("as it is" to JsonPrimitive(true), "one more round" to JsonPrimitive(false))
                    // The round that came and was not expected is a difference too.
                    it.case("one more round").diff("rounds") shouldBe
                        listOf(
                            json("""{"step": "per_block", "round": 2, "expected": "done", "came": null}"""),
                            json("""{"step": "per_block", "round": 1, "expected": null, "came": "done"}"""),
                        )
                }
            }
        }

        // A case without an answer.

        for ((what, workflow, left) in listOf(
            Triple("a query", "try_block", "blocks"),
            Triple("a decision", "try_block", "verdict"),
            Triple("a write", "try_block", "release"),
            Triple("an LLM asked by a step", "ask_kind", "typed"),
            Triple("a recipe that asks an LLM", "decide_typed", "verdict"),
        )) {
            "a case without an answer fails, and nobody else is asked: $what" {
                CheckRig(dir).use { rig ->
                    val key = if (workflow == "ask_kind") NOTE else """{"block": 1}"""
                    val whole = rig.recorded("it", workflow, key, parts(), TYPED.takeIf { workflow != "try_block" })
                    val less = JsonObject(whole.getValue("responses").jsonObject - left)
                    dir.withCases("workflow", workflow, JsonObject(whole + ("responses" to less)))
                    rig.next()
                    val case = rig.checked("workflow:$workflow").case("it")
                    withClue("$case") {
                        case.getValue("passed") shouldBe JsonPrimitive(false)
                        case.text("reason") shouldBe "the case has no answer for the step $left"
                    }
                    rig.untouched()
                }
            }
        }

        "a write whose outcome nobody has written, and an LLM's answer that is left out, are no answers" {
            CheckRig(dir).use { rig ->
                // As the service writes it for a dry run.
                val write = rig.recorded("write", "write_release", """{"block": 7}""", parts())
                val typed = rig.recorded("typed", "decide_typed", """{"block": 1}""", parts(), TYPED)
                val verdict =
                    typed
                        .getValue("responses")
                        .jsonObject
                        .getValue("verdict")
                        .jsonObject
                val without = JsonObject(mapOf("verdict" to JsonObject(verdict - "answers")))
                dir.withCases("workflow", "write_release", write)
                dir.withCases("workflow", "decide_typed", JsonObject(typed + ("responses" to without)))
                rig.next()
                val answer = rig.checked("workflow:write_release", "workflow:decide_typed")
                withClue("$answer") {
                    answer.case("write").text("reason") shouldBe "the case has no answer for the step release"
                    answer.case("typed").text("reason") shouldContain "the case has no answer for the step verdict"
                    answer.passed().values.toSet() shouldBe setOf(JsonPrimitive(false))
                }
                rig.untouched()
            }
        }

        "an answer that no step asked for is no failure by itself" {
            val more = """{"release": $DONE, "nobody": {"rows": []}}"""
            answer(
                "workflow",
                "write_release",
                goldenCase("it", WRITE, more, """{"status": "done"}"""),
            ).shouldPass()
        }

        // What the case has to fit.

        "the piece that runs is the one at the top of the file, and a request for another one fails the case" {
            val other =
                goldenCase(
                    "another one",
                    """{"workflow": "write_once", "key": {"block": 7}}""",
                    """{"release": $DONE}""",
                    """{"status": "done"}""",
                )
            val own = JsonObject(other + ("name" to JsonPrimitive("its own")) + ("request" to json(WRITE)))
            answer("workflow", "write_release", other, own) { rig, answer ->
                withClue("$answer") {
                    answer.case("its own").getValue("passed") shouldBe JsonPrimitive(true)
                    answer.case("another one").getValue("passed") shouldBe JsonPrimitive(false)
                    answer.case("another one").text("reason") shouldContain "write_once"
                }
                // It was not started at all.
                rig.runs().size shouldBe 1
            }
        }

        "a column that no row of an answer has fails the case and is named" {
            val rows = """{"block_id": 5, "block_type": "stock"}"""

            fun case(
                name: String,
                blocks: String,
            ) = goldenCase(
                name,
                """{"workflow": "release_each", "key": {"order": 3}}""",
                """{"blocks": {"rows": [$blocks]},
                    "per_block[0]/checked/said/block": {"rows": [{"block_type": "stock", "remark": null}]},
                    "per_block[0]/freed": $DONE}""",
                """{"rounds": [{"step": "per_block", "round": 0, "outcome": "done"}], "status": "done"}""",
            )
            val answer = answer("workflow", "release_each", case("whole", rows), case("less", """{"block_id": 5}"""))
            withClue("$answer") {
                answer.case("whole").getValue("passed") shouldBe JsonPrimitive(true)
                answer.case("less").getValue("passed") shouldBe JsonPrimitive(false)
                answer.case("less").text("reason") shouldContain "block_type"
            }
        }

        "an answer without rows lacks no column: the loop has no round and the run is done" {
            val case =
                goldenCase(
                    "none",
                    """{"workflow": "release_each", "key": {"order": 3}}""",
                    """{"blocks": {"rows": []}}""",
                    """{"status": "done", "rounds": [], "effects": []}""",
                )
            answer("workflow", "release_each", case).shouldPass()
        }

        "a read whose name has changed is found by its columns, and the answer says so" {
            val old = "p_0000abcd"
            val row = """{"block_id": 7, "order_number": 10, "state": "active"}"""

            fun case(
                name: String,
                reads: String,
            ) = goldenCase(
                name,
                """{"recipe": "still_blocked", "key": {"block_id": 7}}""",
                """{"decide": {"reads": {$reads}}}""",
                """{"status": "done", "decisions": [{"step": "decide", "candidate": {"block_id": 7}, "route": "active"}]}""",
            )
            val answer =
                answer(
                    "recipe",
                    "still_blocked",
                    case("by its name", """"$STATE_READ": [$row]"""),
                    case("by its columns", """"$old": [$row]"""),
                    case("other columns", """"$old": [{"block_id": 7, "state": "active"}]"""),
                    case("two that fit", """"$old": [$row], "p_0000abce": [$row]"""),
                    // Without rows nothing says which columns it had.
                    case("without rows", """"$old": []"""),
                )
            withClue("$answer") {
                answer.passed() shouldBe
                    mapOf(
                        "by its name" to true,
                        "by its columns" to true,
                        "other columns" to false,
                        "two that fit" to false,
                        "without rows" to false,
                    ).mapValues { JsonPrimitive(it.value) }
                ("readsByColumns" in answer.case("by its name")) shouldBe false
                answer.case("by its columns").getValue("readsByColumns").jsonArray shouldBe
                    listOf(json("""{"step": "decide", "read": "$STATE_READ", "from": "$old"}"""))
                answer.case("other columns").text("reason").let {
                    it shouldContain STATE_READ
                    it shouldContain old
                }
            }
        }

        // The clock.

        "the piece reads the case's time as now, while the run itself began today" {
            val at = "2024-02-29T12:00:00Z"
            val case = stateCase("then", 7, "active", "active", asOf = at)
            answer("recipe", "still_blocked", case) { rig, answer ->
                answer.shouldPass()
                val run = rig.runs().single()
                rig.replica.rig
                    .protocol(run)
                    .mapNotNull { it["asOf"] } shouldBe listOf(JsonPrimitive(at))
                val started =
                    rig.replica.rig
                        .rows("SELECT started_at FROM automation.runs WHERE id = ?", run) {
                            it.getObject(1, OffsetDateTime::class.java).toInstant()
                        }.single()
                (Duration.between(started, Instant.now()) < Duration.ofMinutes(5)) shouldBe true
            }
        }

        // An end that says nothing of the piece.

        "a case that its time ended has neither passed nor failed, and says why" {
            val slow =
                object : StagingStore by OwnStores.next() {
                    override fun get(path: String): ByteArray = error("the store is away")
                }
            val case =
                goldenCase(
                    "it",
                    """{"workflow": "release_each", "key": {"order": 3}}""",
                    """{"blocks": {"rows": [{"block_id": 5, "block_type": "credit"}]}}""",
                    """{"status": "failed", "rounds": [{"step": "per_block", "round": 0, "outcome": "failed"}]}""",
                )
            val config = ChecksConfig(caseTimeout = Duration.ofSeconds(2))
            val answer = answer("workflow", "release_each", case, config = config, staging = slow)
            withClue("$answer") {
                answer.case("it").getValue("passed") shouldBe JsonNull
                answer.case("it").text("reason") shouldContain "deadline"
                answer.text("state") shouldBe "done"
            }
        }

        "a store that refuses a set ends the case with neither, whatever the case expects of that step" {
            val rows = """{"blocks": {"rows": [{"block_id": 5, "block_type": "credit"}]}}"""
            val request = """{"workflow": "release_each", "key": {"order": 3}}"""
            val answer =
                answer(
                    "workflow",
                    "release_each",
                    goldenCase("a round fails", request, rows, """{"status": "partial"}"""),
                    // What came is what this one says, and still nobody has looked at the piece.
                    goldenCase(
                        "the step fails",
                        request,
                        rows,
                        """{"status": "failed", "failure": {"step": "blocks", "kind": "step"}}""",
                    ),
                    staging = full { true },
                )
            withClue("$answer") {
                for (name in listOf("a round fails", "the step fails")) {
                    answer.case(name).getValue("passed") shouldBe JsonNull
                    answer.case(name).text("reason") shouldContain "staging store"
                }
                "$answer" shouldNotContain HOST
            }
        }

        "the same in a round, where the run itself goes on and is partial" {
            val case =
                goldenCase(
                    "it",
                    """{"workflow": "judge_each", "key": {"order": 3}}""",
                    """{"blocks": {"rows": [{"block_id": 5, "block_type": "stock"}]},
                        "per_block[0]/verdict": ${state(5, "active")},
                        "per_block[0]/lines/seen/verdicts": ${line(quantity = 5)}}""",
                    """{"status": "partial"}""",
                )
            val answer = answer("workflow", "judge_each", case, staging = full { "/steps/per_block" in it })
            withClue("$answer") {
                answer.case("it").getValue("passed") shouldBe JsonNull
                answer.case("it").text("reason") shouldContain "staging store"
            }
        }

        "a store that does not answer once is asked again, and the case is decided" {
            val away = AtomicBoolean(true)
            val own = OwnStores.next()
            val store =
                object : StagingStore by own {
                    override fun get(path: String): ByteArray =
                        if (away.getAndSet(false)) error("the store is away") else own.get(path)
                }
            val case =
                goldenCase(
                    "it",
                    """{"workflow": "release_each", "key": {"order": 3}}""",
                    """{"blocks": {"rows": [{"block_id": 5, "block_type": "credit"}]}}""",
                    """{"status": "failed", "rounds": [{"step": "per_block", "round": 0, "outcome": "failed"}]}""",
                )
            val answer = answer("workflow", "release_each", case, staging = store)
            away.get() shouldBe false
            answer.shouldPass()
        }

        "a case that the service cannot start ends without a verdict, and the slot is free for the next check" {
            dir.withCases(
                "workflow",
                "write_release",
                goldenCase("it", WRITE, """{"release": $DONE}""", """{"status": "done"}"""),
            )
            CheckRig(dir, start = false).use { rig ->
                val id = rig.checks.ask(WorkflowRig.CALLER, "main", listOf("workflow:write_release"))
                rig.replica.rig.execute("DELETE FROM automation.bundle_files WHERE path LIKE '%/tests/%'")
                rig.replica.rig.engine
                    .start()
                rig.checks.start()
                val case = rig.done(id).case("it")
                withClue("$case") {
                    case.getValue("passed") shouldBe JsonNull
                    case.text("reason") shouldContain "could not be started"
                }
                rig.runs().shouldBeEmpty()
                // The next commit has all its files.
                rig.next()
                rig.checked("workflow:decide_line").text("state") shouldBe "done"
            }
        }

        "a pause ends no case as failed" {
            dir.withCases(
                "workflow",
                "write_release",
                goldenCase("it", WRITE, """{"release": $DONE}""", """{"status": "done"}"""),
            )
            CheckRig(dir).use { rig ->
                rig.replica.rig.pause
                    .set(true, "a spec", "olga")
                val case = rig.checked("workflow:write_release").case("it")
                withClue("$case") {
                    case.getValue("passed") shouldBe JsonNull
                    case.text("reason") shouldContain "pause"
                }
                rig.untouched()
            }
        }

        // What an answer may say.

        "a difference in a text says that it differs, and shows neither the text that was read nor the one expected" {
            val secret = "zq-marked-state"
            val case =
                goldenCase(
                    "it",
                    """{"recipe": "still_blocked", "key": {"block_id": 7}}""",
                    """{"decide": {"reads": {"$STATE_READ": [{"block_id": 7, "order_number": 10, "state": "$secret"}]}}}""",
                    """{"status": "done", "decisions": [{"step": "decide", "candidate": {"block_id": 7},
                        "route": "hand_over", "because": "zq-other-words"}]}""",
                )
            val answer = answer("recipe", "still_blocked", case)
            answer.case("it").diff("decisions") shouldBe
                listOf(json("""{"step": "decide", "key": {"block_id": 7}, "field": "because", "differs": true}"""))
            "$answer" shouldNotContain "zq-"
        }
    }) {
    private class Kind(
        val what: String,
        val workflow: String,
        val key: String,
        val write: String? = null,
        val says: String? = null,
    )

    private class Outcome(
        val what: String,
        val outcome: String,
        /** Its entry in the result, without the step; null when nothing was started. */
        val effect: String?,
        val ends: String = "done",
        val workflow: String = "write_release",
        val step: String = "release",
        val key: String = """{"block": 7}""",
    )
}

/** The differences of one part of the result. */
private fun JsonObject.diff(part: String): List<JsonObject> =
    getValue("diff")
        .jsonObject
        .getValue(part)
        .jsonArray
        .map { it.jsonObject }

/** The answer of `still_blocked` for [block]: one row that says [state]. */
private fun state(
    block: Long,
    state: String,
) = """{"reads": {"$STATE_READ": [{"block_id": $block, "order_number": 10, "state": "$state"}]}}"""

/** The answer of `line_fits`: one line whose limits are 6 and 9. */
private fun line(quantity: Long) =
    """{"reads": {"p_928e114d": [{"line_id": 1, "quantity": $quantity, "item": 1}],
        "p_6a0e5d27": [{"line_id": 1, "low": 6, "high": 9}]}}"""

/** A store as the service has it, whose disk takes nothing at the paths that [refused] says. */
private fun full(refused: (String) -> Boolean): StagingStore {
    val own = OwnStores.next()
    val disk =
        object : StagingStore by own {
            override fun putIfAbsent(
                path: String,
                bytes: ByteArray,
            ): Boolean = if (refused(path)) throw IOException("$HOST is full") else own.putIfAbsent(path, bytes)
        }
    return BoundedStagingStore(disk, 1_000_000)
}

/** A block with [state], a null when that is the word, and the route that is expected. */
private fun stateCase(
    name: String,
    block: Long,
    state: String,
    route: String,
    asOf: String = "2026-03-04T05:06:07Z",
): JsonObject {
    val said = if (state == "null") "null" else "\"$state\""
    return goldenCase(
        name,
        """{"recipe": "still_blocked", "key": {"block_id": $block}}""",
        """{"decide": {"reads": {"$STATE_READ": [{"block_id": $block, "order_number": 10, "state": $said}]}}}""",
        """{"status": "done", "decisions": [{"step": "decide", "candidate": {"block_id": $block}, "route": "$route"}]}""",
        asOf,
    )
}

/** What the queries of the workflows answer a dry run, by the step that asks. */
private fun blocks(query: DoorQuery): Table {
    fun table(
        vararg columns: Pair<String, String>,
        rows: List<List<Any?>>,
    ) = Table(columns.map { (name, type) -> ManifestColumn(name, type) }, rows)
    return if (query.label.substringAfterLast('/') == "lines") {
        table("block_id" to "int", "short_quantity" to "int", rows = listOf(listOf(5L, 2L)))
    } else {
        table("block_id" to "int", "block_type" to "text", rows = listOf(listOf(1L, "payment")))
    }
}

private val BLOCKS = listOf("block_id", "order_number", "state")

/** The one read of `still_blocked`; its name is a sum of its statement. */
private const val STATE_READ = "p_4f798033"
private const val DONE = """{"outcome": "Returned", "code": 0, "outs": {}}"""
private const val WRITE = """{"workflow": "write_release", "key": {"block": 7}}"""
private const val HOST = "staging-host-7"
private const val INVOICE =
    """{"invoice": 11, "amount": 1200.10, "paid_on": "2026-12-24", "paid_at": "2026-12-24T09:30:00+01:00",
        "rate": 0.1, "partial": false}"""
private const val NOTE = """{"block": 7, "note": "please wait"}"""
private const val REMARK = """"remark_type": "hold""""
private const val TYPED = "{$REMARK}"
private const val WISH = """{"rows": [{"wish": {"template": "cancel", "params": {}}, "remark_type": "change_order"}]}"""
