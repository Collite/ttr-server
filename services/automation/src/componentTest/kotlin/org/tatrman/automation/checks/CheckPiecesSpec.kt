// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.workflow.Changes
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.text
import java.nio.file.Path
import kotlin.io.path.writeText

/** Which pieces a check is of: what a preview changed, what uses that, and what somebody names. */
class CheckPiecesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val maya = checkNotNull(Caller.of(realm.person("maya", listOf(Changes.REFRESHER))))

        lateinit var main: Path
        lateinit var changed: Path
        beforeEach {
            WorkflowRig.reset()
            main = WorkflowBundles.compiledNow()
            changed = WorkflowBundles.compiledNow()
        }
        afterEach {
            listOf(main, changed).forEach { it.toFile().deleteRecursively() }
            OwnStores.clear()
        }

        /** The pieces that a check of the preview was of, with a case or a golden set, or without. */
        fun JsonObject.pieces(): List<String> =
            getValue("cases").jsonArray.map { it.jsonObject.text("piece") }.distinct() +
                getValue("scores").jsonArray.map { "llm_call:${it.jsonObject.text("llmCall")}" }.distinct() +
                getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content }

        fun preview(
            compared: Boolean = true,
            block: (CheckRig) -> Unit,
        ) = CheckRig(main, changed, compared = compared).use {
            it.preview(maya)
            block(it)
        }

        fun JsonObject.names(field: String): List<String> = getValue(field).jsonArray.map { it.jsonPrimitive.content }

        /** What a check of the preview finds by itself. */
        fun found(compared: Boolean = true): List<String> {
            lateinit var pieces: List<String>
            preview(compared) { pieces = it.checked(slot = CheckRig.SLOT).pieces() }
            return pieces
        }

        "a changed recipe is checked, and every workflow that decides by it" {
            changed.changed("recipe", "still_blocked")
            found() shouldContainExactlyInAnyOrder
                listOf(
                    "recipe:still_blocked",
                    "workflow:decide_state",
                    "workflow:decide_twice",
                    "workflow:judge_each",
                    "workflow:one_of_a_set",
                    "workflow:try_block",
                )
        }

        "a changed sentence of a recipe is a change, for it and for who decides by it: a case compares the sentence" {
            changed.relabelled("still_blocked")
            found() shouldContainExactlyInAnyOrder
                listOf(
                    "recipe:still_blocked",
                    "workflow:decide_state",
                    "workflow:decide_twice",
                    "workflow:judge_each",
                    "workflow:one_of_a_set",
                    "workflow:try_block",
                )
        }

        "a changed workflow is checked with those that run it, to any depth" {
            changed.changed("workflow", "write_release")
            // release_lines runs it, and release_lines_inside runs that one.
            found() shouldContainExactlyInAnyOrder
                listOf(
                    "workflow:write_release",
                    "workflow:write_inside",
                    "workflow:release_lines",
                    "workflow:release_lines_inside",
                )
        }

        "a parameter's new value is a change, though no text has moved" {
            changed.changedParameter()
            found() shouldContainExactlyInAnyOrder
                listOf(
                    "recipe:release_payment_block",
                    "workflow:decide_payment",
                    "workflow:release_blocked_order",
                    "workflow:release_order",
                )
        }

        /**
         * What the last check says to `main` of a piece whose text is the same in both: as `main` has it, and as the preview
         * has it, for the moment after a merge.
         */
        fun CheckRig.toMain(
            kind: String,
            name: String,
        ): Pair<CheckVerdict, CheckVerdict> {
            val both = listOf(bundleAt("main"), bundleAt(CheckRig.SLOT))
            val text =
                both
                    .map {
                        it.pieces
                            .getValue(name)
                            .manifest.fingerprints.text
                    }.distinct()
                    .single()
            return both.map { checks.last(kind, name, text, it, "main").verdict }.let { (served, merged) ->
                served to
                    merged
            }
        }

        "a preview that fails with another value says nothing of main, though the text is the same" {
            changed.changedParameter()
            changed.withFile("release_payment_block", "tests/bad.yaml", unreadable("recipe", "release_payment_block"))
            preview { rig ->
                rig.checked(slot = CheckRig.SLOT)
                rig.toMain("recipe", "release_payment_block") shouldBe (CheckVerdict.MISSING to CheckVerdict.FAILED)
            }
        }

        "a workflow that fails with another sentence of a recipe it uses says nothing of main's" {
            changed.relabelled("still_blocked")
            changed.withFile("decide_state", "tests/bad.yaml", unreadable("workflow", "decide_state"))
            preview { rig ->
                rig.checked(slot = CheckRig.SLOT)
                rig.toMain("workflow", "decide_state") shouldBe (CheckVerdict.MISSING to CheckVerdict.FAILED)
                rig.toMain("recipe", "still_blocked") shouldBe (CheckVerdict.MISSING to CheckVerdict.FAILED)
            }
        }

        "a changed rule set reaches the recipes that use it, and what uses them" {
            changed.changed("rule_set", "overdue_invoice")
            found() shouldContainExactlyInAnyOrder
                listOf(
                    "recipe:release_payment_block",
                    "workflow:decide_payment",
                    "workflow:release_blocked_order",
                    "workflow:release_order",
                )
        }

        "a changed LLM call is among them, and stands without a case while it has no golden set" {
            changed.changed("llm_call", "block_wish")
            preview(compared = false) { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("$answer") {
                    answer.getValue("cases").jsonArray.shouldBeEmpty()
                    val without = answer.getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content }
                    without shouldContainExactlyInAnyOrder
                        listOf("llm_call:block_wish", "recipe:wish_block", "workflow:decide_wish")
                }
                rig.gateway.asked.shouldBeEmpty()
            }
        }

        "a new piece is a change, and one that is gone is none" {
            main
                .resolve("automation/still_blocked")
                .toFile()
                .deleteRecursively()
            for (user in listOf("decide_state", "decide_twice", "judge_each", "one_of_a_set", "try_block")) {
                main.resolve("automation/$user").toFile().deleteRecursively()
            }
            changed.resolve("automation/write_once").toFile().deleteRecursively()
            found() shouldContainExactlyInAnyOrder
                listOf(
                    "recipe:still_blocked",
                    "workflow:decide_state",
                    "workflow:decide_twice",
                    "workflow:judge_each",
                    "workflow:one_of_a_set",
                    "workflow:try_block",
                )
        }

        "a changed piece that the service does not read is named as one without a case: the check is not empty" {
            changed.declares("write_once", "schemaVersion", JsonPrimitive(6))
            changed.declares("try_block", "kind", JsonPrimitive("job"))
            // Before the version that says a kind there were recipes alone.
            changed
                .resolve(WorkflowBundles.manifest("one_of_a_set"))
                .writeText("""{"schemaVersion": 3, "recipe": {"name": "one_of_a_set"}}""")
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("$answer") {
                    answer.getValue("cases").jsonArray.shouldBeEmpty()
                    val three = listOf("job:try_block", "recipe:one_of_a_set", "workflow:write_once")
                    answer.names("withoutCases") shouldBe three
                    answer.names("notRead") shouldBe three
                }
                withClue("pieces that are named are looked at alone") {
                    val named = rig.checked("workflow:write_release", slot = CheckRig.SLOT)
                    named.names("withoutCases") shouldBe listOf("workflow:write_release")
                    named.names("notRead").shouldBeEmpty()
                }
            }
        }

        "a file of cases for a piece that is not read says so, and one for a piece that is not there says that" {
            changed.declares("write_once", "schemaVersion", JsonPrimitive(6))
            changed.withCases("workflow", "write_once", released(), of = "write_release", file = "a.yaml")
            changed.withCases("workflow", "nobody", released(), of = "write_release", file = "b.yaml")
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("$answer") {
                    answer
                        .getValue("cases")
                        .jsonArray
                        .map { it.jsonObject.text("reason").substringAfter("tests/") } shouldBe
                        listOf(
                            "a.yaml is for the workflow `write_once`, which this version cannot read",
                            "b.yaml is for the workflow `nobody`, and the bundle has none",
                        )
                    answer.getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content } shouldBe
                        listOf("workflow:write_once")
                }
            }
        }

        "beside a piece that is not read, one that only has no case is not taken for such" {
            changed.declares("write_once", "schemaVersion", JsonPrimitive(6))
            changed.changed("workflow", "write_release")
            changed.withCases("workflow", "write_release", released())
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("$answer") {
                    answer.passed() shouldBe mapOf("released" to JsonPrimitive(true))
                    answer.names("withoutCases") shouldBe
                        listOf(
                            "workflow:release_lines",
                            "workflow:release_lines_inside",
                            "workflow:write_inside",
                            "workflow:write_once",
                        )
                    answer.names("notRead") shouldBe listOf("workflow:write_once")
                }
            }
        }

        "a piece that main has so too, and that is not read there either, is no change until something of it moves" {
            for (dir in listOf(main, changed)) {
                dir.declares("write_once", "schemaVersion", JsonPrimitive(6))
                dir.declares("try_block", "kind", JsonPrimitive("job"))
            }
            found().shouldBeEmpty()
            WorkflowRig.reset()
            changed.declares("write_once", "toolchain", JsonPrimitive("a later one"))
            found() shouldBe listOf("workflow:write_once")
        }

        "without a change there is nothing to check, on a preview and on main, and the check is done" {
            preview { rig ->
                for (slot in listOf(CheckRig.SLOT, "main")) {
                    val answer = rig.checked(slot = slot)
                    answer.text("state") shouldBe "done"
                    answer.pieces().shouldBeEmpty()
                }
            }
        }

        "what another compiler has built is checked though nothing else moved, and no golden set is measured for it" {
            for (dir in listOf(main, changed)) {
                dir.withCases("workflow", "write_release", released())
                dir.withFile("release_comment_block", "tests/remarks.yaml", REMARKS)
            }
            val built = listOf("workflow:write_release", "recipe:still_blocked", "recipe:release_comment_block")
            for (piece in built) {
                changed.declares(piece.substringAfter(':'), "toolchain", JsonPrimitive("org.tatrman:ttrp:0.99.0"))
            }
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("not those that use one of them: the same compiler built them as before. $answer") {
                    answer.pieces() shouldContainExactlyInAnyOrder built
                    answer.passed().values.toList() shouldBe listOf(JsonPrimitive(true))
                    answer.names("withoutCases") shouldContainExactlyInAnyOrder built - "workflow:write_release"
                }
                withClue("the compiler is in no verdict's sum: what passed in the preview has passed for main") {
                    rig.toMain("workflow", "write_release") shouldBe (CheckVerdict.PASSED to CheckVerdict.PASSED)
                }
                val named = rig.checked("recipe:still_blocked", slot = CheckRig.SLOT)
                named.pieces() shouldBe listOf("recipe:still_blocked")
                withClue("main against itself") { rig.checked(slot = "main").pieces().shouldBeEmpty() }
            }
        }

        "cases that main has too are no change" {
            for (dir in listOf(main, changed)) {
                dir.withCases("workflow", "write_release", released())
                dir.withFile("release_comment_block", "tests/remarks.yaml", REMARKS)
            }
            found().shouldBeEmpty()
        }

        "a changed case is checked though no text has moved, and nothing beside its piece" {
            main.withCases("workflow", "write_release", released())
            changed.withCases("workflow", "write_release", released(), released("again"))
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                answer.pieces() shouldBe listOf("workflow:write_release")
                answer.passed() shouldBe mapOf("released" to JsonPrimitive(true), "again" to JsonPrimitive(true))
            }
        }

        "a case that is gone is a change, and its piece has none now" {
            main.withCases("workflow", "write_release", released())
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                answer.getValue("cases").jsonArray.shouldBeEmpty()
                answer.getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content } shouldBe
                    listOf("workflow:write_release")
            }
        }

        "the same cases in another folder are no change" {
            main.withCases("workflow", "write_release", released())
            changed.withCases("workflow", "write_release", released(), of = "write_inside")
            found().shouldBeEmpty()
        }

        "a changed file that nobody can read is found, and fails" {
            changed.withFile("write_release", "tests/cases.yaml", unreadable("workflow", "write_release"))
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                answer.pieces() shouldBe listOf("workflow:write_release")
                answer.passed().values.toList() shouldBe listOf(JsonPrimitive(false))
            }
        }

        "a changed golden set is of its call, and of the piece that holds it when the bundle has no such call" {
            changed.withFile("release_comment_block", "tests/remarks.yaml", REMARKS)
            found() shouldBe listOf("llm_call:order_remark_type")
            WorkflowRig.reset()
            val nobodys = REMARKS.replace("order_remark_type", "nobody")
            changed.withFile("release_comment_block", "tests/remarks.yaml", nobodys)
            found() shouldBe listOf("recipe:release_comment_block")
        }

        "changed cases of a rule set are the compiler's, and no change here" {
            changed.withFile("write_release", "tests/rules.yaml", "rules: block_state\ncases: []\n")
            found().shouldBeEmpty()
        }

        "while no main is served a preview is not checked: an empty check would say that nothing has changed" {
            changed.withCases("workflow", "write_release", released())
            CheckRig(main, changed, served = false).use { rig ->
                rig.preview(maya)

                fun code(
                    slot: String,
                    pieces: List<String>?,
                ) = shouldThrow<RequestRefused> { rig.checks.ask(WorkflowRig.CALLER, slot, pieces) }.code
                for (pieces in listOf(null, listOf("workflow:write_release"))) {
                    code(CheckRig.SLOT, pieces) shouldBe RequestErrorCode.BUNDLE_NOT_LOADED
                    code("main", pieces) shouldBe RequestErrorCode.BUNDLE_NOT_LOADED
                    code("model/maya/2", pieces) shouldBe RequestErrorCode.SLOT_UNKNOWN
                }
            }
        }

        "a piece without a case is named and has not passed, and a case counts for its own piece alone" {
            changed.changed("workflow", "write_release")
            changed.withCases("workflow", "write_release", released())
            preview { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("$answer") {
                    answer.passed() shouldBe mapOf("released" to JsonPrimitive(true))
                    answer.case("released").text("piece") shouldBe "workflow:write_release"
                    val without = answer.getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content }
                    without shouldContainExactlyInAnyOrder
                        listOf("workflow:write_inside", "workflow:release_lines", "workflow:release_lines_inside")
                }
            }
        }

        "a golden set that travels in a recipe's bundle is no case of the recipe" {
            changed.withFile("release_comment_block", "tests/remarks.yaml", REMARKS)
            preview { rig ->
                val answer = rig.checked("recipe:release_comment_block", slot = CheckRig.SLOT)
                answer.getValue("cases").jsonArray.shouldBeEmpty()
                answer.getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content } shouldBe
                    listOf("recipe:release_comment_block")
                rig.gateway.asked.shouldBeEmpty()
            }
        }

        "the cases of a piece may stand in several files, and a file of a rule set's cases is passed over" {
            changed.withCases("workflow", "write_release", released(), file = "a.yaml")
            changed.withCases("workflow", "write_release", released("again"), file = "b.yml")
            changed.withFile("write_release", "tests/rules.yaml", "rules: block_state\ncases: []\n")
            preview { rig ->
                val answer = rig.checked("workflow:write_release", slot = CheckRig.SLOT)
                answer.passed() shouldBe mapOf("released" to JsonPrimitive(true), "again" to JsonPrimitive(true))
            }
        }

        "a file that cannot be read any more fails the piece, and names the file and the line" {
            // The build refuses it; a service with another reader's rules meets it here.
            changed.withFile(
                "write_release",
                "tests/cases.yaml",
                "piece: { kind: workflow, name: write_release }\ncases:\n  - name: one\n    wish: 1\n",
            )
            preview { rig ->
                val answer = rig.checked("workflow:write_release", slot = CheckRig.SLOT)
                val case =
                    answer
                        .getValue("cases")
                        .jsonArray
                        .single()
                        .jsonObject
                withClue("$answer") {
                    case.getValue("passed") shouldBe JsonPrimitive(false)
                    case.text("piece") shouldBe "workflow:write_release"
                    case.text("reason") shouldContain "tests/cases.yaml"
                    case.text("reason") shouldContain "line 4"
                }
            }
        }

        "a file for a piece that the bundle does not have fails the piece whose folder holds it" {
            changed.withCases("workflow", "write_nothing", released(), of = "write_release")
            preview { rig ->
                val answer = rig.checked("workflow:write_release", slot = CheckRig.SLOT)
                val case =
                    answer
                        .getValue("cases")
                        .jsonArray
                        .single()
                        .jsonObject
                withClue("$answer") {
                    case.getValue("passed") shouldBe JsonPrimitive(false)
                    case.text("piece") shouldBe "workflow:write_release"
                    case.text("case") shouldBe "tests/cases.yaml"
                    case.text("reason") shouldContain "write_nothing"
                }
            }
        }

        "a case and a file over the bound are not run, and the reason names the bound" {
            changed.withCases("workflow", "write_release", released())
            for ((config, bound) in listOf(
                ChecksConfig(maxCaseBytes = 50) to "checks.maxCaseBytes",
                ChecksConfig(maxFileBytes = 50) to "checks.maxFileBytes",
            )) {
                WorkflowRig.reset()
                CheckRig(main, changed, config = config).use { rig ->
                    rig.preview(maya)
                    val answer = rig.checked("workflow:write_release", slot = CheckRig.SLOT)
                    val case =
                        answer
                            .getValue("cases")
                            .jsonArray
                            .single()
                            .jsonObject
                    case.getValue("passed") shouldBe JsonPrimitive(false)
                    case.text("reason") shouldContain bound
                    rig.runs().shouldBeEmpty()
                }
            }
        }

        "a file over the bound is told, however late it names its piece, and one of a rule set's cases is passed over" {
            val much = "# a line that says nothing\n".repeat(4_000)
            val late = "cases: []\n${much}piece: { kind: workflow, name: write_release }\n"
            changed.withFile("write_release", "tests/late.yaml", late)
            changed.withFile("write_release", "tests/rules.yaml", "rules: block_state\n$much")
            changed.withFile("write_release", "tests/rules.json.yaml", "{\"rules\": \"block_state\"}\n$much")
            CheckRig(main, changed, config = ChecksConfig(maxFileBytes = 70_000)).use { rig ->
                rig.preview(maya)
                val answer = rig.checked("workflow:write_release", slot = CheckRig.SLOT)
                withClue("$answer") {
                    val case =
                        answer
                            .getValue("cases")
                            .jsonArray
                            .single()
                            .jsonObject
                    case.text("case") shouldBe "tests/late.yaml"
                    case.getValue("passed") shouldBe JsonPrimitive(false)
                    case.text("reason") shouldContain "checks.maxFileBytes"
                }
            }
        }

        "a named piece is checked alone; one that the slot does not have, or a slot that is not there, is refused" {
            changed.withCases("workflow", "write_release", released())
            preview { rig ->
                rig.checked("workflow:write_release", slot = CheckRig.SLOT).pieces() shouldBe
                    listOf("workflow:write_release")

                fun code(
                    piece: String,
                    slot: String,
                ) = shouldThrow<RequestRefused> { rig.checked(piece, slot = slot) }.code
                // A recipe is no workflow of the same name.
                for (piece in listOf("workflow:nobody", "recipe:write_release", "llm_call:nobody")) {
                    code(piece, CheckRig.SLOT) shouldBe RequestErrorCode.PIECE_UNKNOWN
                }
                code("workflow:write_release", "model/maya/2") shouldBe RequestErrorCode.SLOT_UNKNOWN
            }
        }
    })

/** A golden set, which travels with the recipe that asks the call. */
private val REMARKS =
    """
    piece: { kind: llm_call, name: order_remark_type }
    cases:
      - name: asks to wait
        text: "please wait with this one"
        result: { rows: [ { remark_type: hold } ] }
    """.trimIndent()

/** A file of cases for a piece that has none in it: it fails. */
private fun unreadable(
    kind: String,
    name: String,
) = "piece: { kind: $kind, name: $name }\n"

/** The case of a write that was done. */
private fun released(name: String = "released"): JsonObject =
    goldenCase(
        name,
        """{"workflow": "write_release", "key": {"block": 7}}""",
        """{"release": {"outcome": "Returned", "code": 0, "outs": {}}}""",
        """{"status": "done", "effects": [{"step": "release", "effect": "done_confirmed"}]}""",
    )
