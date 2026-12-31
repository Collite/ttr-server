// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.ApprovalRecord
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.workflow.Changes
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.text
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.io.path.readText

/** The golden set of an LLM call in a check: which is measured, what the check answers of it, and what is kept. */
class GoldenSetChecksSpec :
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
        afterEach { listOf(main, changed).forEach { it.toFile().deleteRecursively() } }

        /** A replica with the preview, whose gateway takes every remark for one that asks to wait. */
        fun rig(
            config: ChecksConfig = ChecksConfig(roles = setOf(CheckRig.CHECKER)),
            name: String = "r0",
            start: Boolean = true,
            compared: Boolean = true,
            block: (CheckRig) -> Unit,
        ) = CheckRig(main, changed, config = config, name = name, start = start, compared = compared).use {
            it.preview(maya)
            it.gateway.answering = { HOLD }
            block(it)
        }

        fun CheckRig.measured(vararg pieces: String): List<JsonObject> = checked(*pieces, slot = CheckRig.SLOT).scores()

        "a call that is named is measured, and stands among the scores with the checksum of its set" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), wait("two"), thanks("three"), of = RECIPE)
            rig { rig ->
                val answer = rig.checked("$CALL:$REMARK_TYPE", slot = CheckRig.SLOT)
                withClue("$answer") {
                    val score = answer.scores().single()
                    score.text("llmCall") shouldBe REMARK_TYPE
                    score.text("goldenSet") shouldBe changed.sum(RECIPE)
                    score.text("fingerprint") shouldBe changed.fingerprint(REMARK_TYPE)
                    score.text("form") shouldBe
                        rig.gateway.asked
                            .first()
                            .form
                    listOf("cases", "right").map { score.getValue(it) } shouldBe listOf(3, 2).map(::JsonPrimitive)
                    val wrong = score.getValue("wrong").jsonArray.map { it.jsonObject.text("case") }
                    wrong shouldBe listOf("three")
                    // It is no case, and the call is not without one.
                    answer.getValue("cases").jsonArray.shouldBeEmpty()
                    answer.getValue("withoutCases").jsonArray.shouldBeEmpty()
                }
                rig.gateway.asked shouldHaveSize 3
                // Nothing was run for it, and nothing else was reached.
                rig.runs().shouldBeEmpty()
                rig.outside.met.shouldBeEmpty()
            }
        }

        "a set that lies in the bundles of two pieces is measured once, and two sets of a call have a score each" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = WORKFLOW)
            rig { rig ->
                rig.measured("$CALL:$REMARK_TYPE") shouldHaveSize 1
                rig.gateway.asked shouldHaveSize 1
            }
            changed.withCases(CALL, REMARK_TYPE, thanks("other"), of = WORKFLOW)
            WorkflowRig.reset()
            rig { rig ->
                val scores = rig.measured("$CALL:$REMARK_TYPE")
                scores.associate { it.text("goldenSet") to it.getValue("right") } shouldBe
                    mapOf(changed.sum(RECIPE) to JsonPrimitive(1), changed.sum(WORKFLOW) to JsonPrimitive(0))
            }
        }

        "a check of everything sends no set to a model that nobody has approved, and says so" {
            changed.changed(CALL, WISH)
            changed.withCases(CALL, WISH, *NO_WISH, of = "wish_block")
            rig(compared = false) { rig ->
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("$answer") {
                    val score = answer.scores().single()
                    score.getValue("score") shouldBe JsonNull
                    score.text("reason") shouldContain "typing-small"
                    score.keys.intersect(setOf("right", "models", "wrong")).shouldBeEmpty()
                    val without = answer.getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content }
                    without shouldContainExactlyInAnyOrder listOf("recipe:wish_block", "workflow:decide_wish")
                }
                rig.gateway.asked.shouldBeEmpty()
                val fingerprint = changed.fingerprint(WISH, "wish_block")
                val bundle = rig.bundleAt(CheckRig.SLOT)
                rig.checks.last(CALL, WISH, fingerprint, bundle, CheckRig.SLOT).verdict shouldBe CheckVerdict.MISSING
                // Whoever names the call lets its texts go there.
                rig.gateway.answering = { """{"rows": [{"wish": null, "remark_type": null}]}""" }
                rig.measured("$CALL:$WISH").single().right() shouldBe 1
            }
        }

        "a call whose set alone has changed is measured unasked when an approved call of main asks its model" {
            main.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            changed.withCases(CALL, REMARK_TYPE, wait("one"), wait("two"), of = RECIPE)
            rig { rig ->
                val fps = ApprovalFps(fp = main.fingerprint(REMARK_TYPE))
                val now = Instant.now().toString()
                LedgerBundles().approve(ApprovalRecord("${UUID.randomUUID()}", CALL, REMARK_TYPE, CALL, fps, "po", now))
                val answer = rig.checked(slot = CheckRig.SLOT)
                withClue("$answer") {
                    answer.scores().single().right() shouldBe 2
                    answer.getValue("cases").jsonArray.shouldBeEmpty()
                    answer.getValue("withoutCases").jsonArray.shouldBeEmpty()
                }
            }
        }

        "a finished measurement is enough for the call, whatever its score, and none is not" {
            changed.withCases(CALL, REMARK_TYPE, thanks("one"), of = RECIPE)
            rig { rig ->
                val fingerprint = changed.fingerprint(REMARK_TYPE)
                val bundle = rig.bundleAt(CheckRig.SLOT)

                fun verdict() = rig.checks.last(CALL, REMARK_TYPE, fingerprint, bundle, CheckRig.SLOT).verdict
                verdict() shouldBe CheckVerdict.MISSING
                rig.gateway.answers(404, "")
                rig.measured("$CALL:$REMARK_TYPE").single().getValue("score") shouldBe JsonNull
                verdict() shouldBe CheckVerdict.MISSING
                rig.measured("$CALL:$REMARK_TYPE").single().right() shouldBe 0
                verdict() shouldBe CheckVerdict.PASSED
            }
        }

        "a set that cannot be read has no score, and the reason has the line and no word of the set" {
            val top = "piece: { kind: $CALL, name: $REMARK_TYPE }"
            // A name that no case has, and no YAML.
            for (text in listOf("$top\ncases: [ { name: a, $MARKED: 1 } ]", "$top\ncases: [ $MARKED")) {
                WorkflowRig.reset()
                changed.withFile(RECIPE, SET, text)
                rig { rig ->
                    val score = rig.measured("$CALL:$REMARK_TYPE").single()
                    score.getValue("score") shouldBe JsonNull
                    score.text("reason") shouldContain SET
                    score.text("reason") shouldContain "line 2"
                    "$score" shouldNotContain MARKED
                    rig.gateway.asked.shouldBeEmpty()
                }
            }
        }

        "nor is a word of it told when the bundle has no such call" {
            // A name that no case has, a mark that is not there, and no YAML.
            for (cases in listOf("[ { name: a, $MARKED: 1 } ]", "[ { name: a, text: *$MARKED } ]", "[ $MARKED")) {
                WorkflowRig.reset()
                changed.withFile(RECIPE, SET, "piece: { kind: $CALL, name: order_remark_typ }\ncases: $cases")
                rig { rig ->
                    val answer = rig.checked("recipe:$RECIPE", slot = CheckRig.SLOT)
                    withClue("$answer") {
                        val case =
                            answer
                                .getValue("cases")
                                .jsonArray
                                .single()
                                .jsonObject
                        case.getValue("passed") shouldBe JsonPrimitive(false)
                        case.text("reason") shouldContain SET
                        case.text("reason") shouldContain "line 2"
                        "$answer" shouldNotContain MARKED
                    }
                    val rows = rig.replica.rig.rows("SELECT reason FROM automation.check_items") { it.getString(1) }
                    rows.forEach { it shouldNotContain MARKED }
                }
            }
        }

        "a set that the reader of another version takes no more has no score, and is begun once" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            rig(start = false) { rig ->
                val id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE"))
                val text = "piece: { kind: $CALL, name: $REMARK_TYPE }\ncases: [ { name: a, $MARKED: 1 } ]"
                rig.replica.rig.execute(
                    "UPDATE automation.bundle_files SET content = ? WHERE path LIKE ?",
                    text.toByteArray(),
                    "%$RECIPE.bundle/$SET",
                ) shouldBe 1
                rig.checks.start()
                val score = rig.done(id).scores().single()
                withClue("$score") {
                    score.getValue("score") shouldBe JsonNull
                    score.text("reason") shouldContain "line 2"
                    "$score" shouldNotContain MARKED
                }
                rig.replica.rig.rows("SELECT attempts FROM automation.check_items") { it.getInt(1) } shouldBe listOf(1)
            }
        }

        "a set over a bound is not measured, and the reason names the bound" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), wait("two"), of = RECIPE)
            for ((config, bound) in listOf(
                ChecksConfig(maxFileBytes = 50) to "checks.maxFileBytes",
                ChecksConfig(maxScoreCases = 1) to "checks.maxScoreCases",
            )) {
                WorkflowRig.reset()
                rig(config) { rig ->
                    val score = rig.measured("$CALL:$REMARK_TYPE").single()
                    score.getValue("score") shouldBe JsonNull
                    score.text("reason") shouldContain bound
                    rig.gateway.asked.shouldBeEmpty()
                }
            }
        }

        "two replicas measure a set once" {
            changed.withCases(CALL, REMARK_TYPE, *Array(5) { wait("$it") }, of = RECIPE)
            rig { one ->
                rig(name = "r1") { two ->
                    one.measured("$CALL:$REMARK_TYPE").single().right() shouldBe 5
                    one.gateway.asked.size + two.gateway.asked.size shouldBe 5
                }
            }
        }

        "a set whose replica stops is measured by the next one from its beginning" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), wait("two"), of = RECIPE)
            lateinit var id: UUID
            rig { rig ->
                rig.gateway.stays(Duration.ofSeconds(30))
                id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE"))
                await("the first text is asked") { Unit.takeIf { rig.gateway.asked.isNotEmpty() } }
            }
            rig(name = "r1") { rig ->
                rig
                    .done(id)
                    .scores()
                    .single()
                    .right() shouldBe 2
                rig.gateway.asked shouldHaveSize 2
            }
        }

        "a set that a killed replica held is taken when the lease has lapsed, and three times at most" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            for ((attempts, asked) in listOf(1 to 1, 2 to 1, 3 to 0)) {
                WorkflowRig.reset()
                lateinit var id: UUID
                // As the row stands when a replica is gone without a word.
                rig(start = false) { rig ->
                    id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE"))
                    rig.replica.rig.execute(
                        "UPDATE automation.check_items SET state = 'running', attempts = ?, " +
                            "lease = now() + interval '2 seconds'",
                        attempts,
                    )
                }
                val held = Instant.now().plusSeconds(1)
                rig(name = "r1") { rig ->
                    val score = rig.done(id).scores().single()
                    withClue("$attempts: $score") {
                        Instant.now().isAfter(held) shouldBe true
                        rig.gateway.asked shouldHaveSize asked
                        if (asked == 0) score.text("reason") shouldContain "3" else score.right() shouldBe 1
                    }
                }
            }
        }

        "a replica that has lost its set to another one writes nothing of it" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            // The second one is built first: it has to take the set before the first one ends.
            rig(name = "r1", start = false) { two ->
                // And it is still measuring then.
                two.gateway.stays(Duration.ofSeconds(7), HOLD)
                rig { one ->
                    one.gateway.stays(Duration.ofSeconds(3), """{"remark_type": "no_request"}""")
                    val id = one.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE"))
                    await("the first replica asks") { one.gateway.asked.firstOrNull() }
                    two.replica.rig.execute("UPDATE automation.check_items SET lease = now() - interval '1 second'")
                    two.checks.start()
                    await("the second replica asks") { two.gateway.asked.firstOrNull() }
                    val score = two.done(id).scores().single()
                    withClue("$score") { score.right() shouldBe 1 }
                    one.gateway.asked shouldHaveSize 1
                }
            }
        }

        "a set that was begun too often is given up while another one is measured" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            changed.withCases(CALL, REMARK_TYPE, thanks("other"), of = WORKFLOW)
            rig(start = false) { rig ->
                rig.gateway.stays(Duration.ofSeconds(6), HOLD)
                rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE"))

                fun states() =
                    rig.replica.rig.rows("SELECT state FROM automation.check_items ORDER BY seq") { it.getString(1) }
                states() shouldHaveSize 2
                rig.checks.start()
                await("the first set is measured") { rig.gateway.asked.firstOrNull() }
                rig.replica.rig.execute(
                    "UPDATE automation.check_items SET state = 'running', attempts = 3, " +
                        "lease = now() - interval '1 second' WHERE state = 'waiting'",
                ) shouldBe 1
                // Not only when the first one has ended.
                val given = await("the other one is given up") { states().takeIf { "done" in it } }
                given shouldBe listOf("running", "done")
            }
        }

        "a score that cannot be written at once is written later, and nothing is asked anew" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            rig { rig ->
                rig.gateway.stays(Duration.ofSeconds(1), HOLD)
                val id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE"))
                await("the text is asked") { rig.gateway.asked.firstOrNull() }
                rig.replica.rig.execute("ALTER TABLE automation.check_items RENAME COLUMN outcome TO away")
                try {
                    Thread.sleep(2_500)
                } finally {
                    rig.replica.rig.execute("ALTER TABLE automation.check_items RENAME COLUMN away TO outcome")
                }
                rig
                    .done(id)
                    .scores()
                    .single()
                    .right() shouldBe 1
                rig.gateway.asked shouldHaveSize 1
            }
        }

        "which cases were wrong goes with the protocols, and the score with all that it is a score of stays" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), thanks("two"), of = RECIPE)
            rig { rig ->
                val id = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE"))
                val fresh = rig.done(id).scores().single()
                fresh.getValue("wrong").jsonArray shouldHaveSize 1
                rig.checks.forget(Instant.now().plusSeconds(1))
                val later = checkNotNull(rig.read(id)).scores().single()
                later - "wrong" shouldBe fresh - "wrong"
                later["wrong"]?.jsonArray.orEmpty().shouldBeEmpty()
            }
        }

        "no text of a set is in a row of the check, nor in what it answers" {
            val part = """{"rows": [{"part": "$MARKED 1", "remark_type": "hold"}]}"""
            changed.withCases(CALL, SPLIT, golden("one", "$MARKED 2", part), of = "ask_parts")
            rig { rig ->
                rig.gateway.says("""{"rows": [{"part": "$MARKED 3", "remark_type": "hold"}]}""")
                rig.gateway.answering = { MARKED }
                repeat(2) {
                    val score = rig.measured("$CALL:$SPLIT").single()
                    score.right() shouldBe 0
                    "$score" shouldNotContain MARKED
                }
                rig.gateway.asked
                    .first()
                    .body shouldContain MARKED
                for (table in listOf("checks", "check_pieces", "check_items")) {
                    val sql = "SELECT to_jsonb(t)::text FROM automation.$table t"
                    val rows = rig.replica.rig.rows(sql) { it.getString(1) }
                    rows shouldNotBe emptyList<String>()
                    rows.forEach { it shouldNotContain MARKED }
                }
            }
        }
    })

private const val CALL = "llm_call"
private const val REMARK_TYPE = "order_remark_type"
private const val SPLIT = "remark_split"
private const val WISH = "block_wish"

/** A recipe and a workflow that ask [REMARK_TYPE]. */
private const val RECIPE = "release_comment_block"
private const val WORKFLOW = "ask_kind"
private const val SET = "tests/cases.yaml"
private const val HOLD = """{"remark_type": "hold"}"""
private const val MARKED = "PLEASE-WAIT-4711"
private val NO_WISH = arrayOf(golden("one", "x", """{"rows": [{"wish": "unknown", "remark_type": "unknown"}]}"""))

private fun golden(
    name: String,
    text: String,
    result: String,
) = JsonObject(
    mapOf("name" to JsonPrimitive(name), "text" to JsonPrimitive(text), "result" to json(result)),
)

/** A remark that asks to wait, as the gateway of the rig says of each. */
private fun wait(name: String) = golden(name, "please wait, $name", """{"rows": [$HOLD]}""")

/** One that asks for nothing. */
private fun thanks(name: String) = golden(name, "thank you, $name", """{"rows": [{"remark_type": "no_request"}]}""")

private fun JsonObject.scores(): List<JsonObject> = getValue("scores").jsonArray.map { it.jsonObject }

private fun JsonObject.right(): Int = getValue("right").jsonPrimitive.content.toInt()

/** The checksum of the set in the bundle of [piece]. */
private fun Path.sum(piece: String): String =
    Fingerprints.sha256(resolve("automation/$piece/$piece.bundle/$SET").readText())

/** The fingerprint of the LLM call [name], as [piece] uses it. */
private fun Path.fingerprint(
    name: String,
    piece: String = RECIPE,
): String =
    json(resolve(WorkflowBundles.manifest(piece)).readText())
        .getValue("uses")
        .jsonArray
        .map { it.jsonObject }
        .single { it.text("kind") == CALL && it.text("name") == name }
        .text("fingerprint")
