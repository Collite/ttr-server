// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.ApprovalRecord
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.checks.GoldenCases.HOLD
import org.tatrman.automation.checks.GoldenCases.golden
import org.tatrman.automation.checks.GoldenCases.thanks
import org.tatrman.automation.checks.GoldenCases.wait
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.workflow.Changes
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.text
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/** The LLM calls that a check is told to measure beside what has changed: what is sent, and what is known already. */
class MeasuredCallsSpec :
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

        /** A replica with the preview, whose gateway takes every remark for one that asks to wait. */
        fun rig(
            start: Boolean = true,
            compared: Boolean = true,
            block: (CheckRig) -> Unit,
        ) = CheckRig(main, changed, start = start, compared = compared).use {
            it.preview(maya)
            it.gateway.answering = { HOLD }
            block(it)
        }

        /** The set of [REMARK_TYPE] that `main` and the preview have alike. */
        fun alike(vararg cases: JsonObject) =
            listOf(main, changed).forEach { it.withCases(CALL, REMARK_TYPE, *cases, of = RECIPE) }

        /** The call of `main` is approved, and so its model. */
        fun approved() {
            val fps = ApprovalFps(fp = main.fingerprint(REMARK_TYPE))
            val now = Instant.now().toString()
            LedgerBundles().approve(ApprovalRecord("${UUID.randomUUID()}", CALL, REMARK_TYPE, CALL, fps, "po", now))
        }

        /** Begins a check of what has changed, and of [measure] beside it. */
        fun CheckRig.begun(
            vararg measure: MeasuredCall,
            slot: String = CheckRig.SLOT,
        ): UUID = checks.ask(WorkflowRig.CALLER, slot, null, measure.toList())

        fun CheckRig.measured(
            vararg measure: MeasuredCall,
            slot: String = CheckRig.SLOT,
        ): JsonObject = done(begun(*measure, slot = slot))

        /** Somebody names the call as a piece: it is measured whatever is known of it. */
        fun CheckRig.named(): UUID =
            checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK_TYPE")).also { done(it) }

        "a new estate's first change has a score for its new call by one entry, and is else as without it" {
            changed.changed(CALL, WISH)
            changed.withCases(CALL, WISH, NO_WISH, of = "wish_block")
            rig(compared = false) { rig ->
                rig.gateway.answering = { """{"rows": [{"wish": null, "remark_type": null}]}""" }
                val before = rig.checked(slot = CheckRig.SLOT)
                before.scores().single().getValue("score") shouldBe JsonNull
                rig.gateway.asked.shouldBeEmpty()
                val answer = rig.measured(MeasuredCall(WISH, SMALL))
                withClue("$answer") {
                    answer.scores().single().right() shouldBe 1
                    answer - "scores" shouldBe before - "scores"
                }
                rig.gateway.asked shouldHaveSize 1
            }
        }

        "an unchanged call is measured by its entry, and nothing else of the slot is checked" {
            alike(wait("one"), thanks("two"))
            for (slot in listOf(CheckRig.SLOT, "main")) {
                WorkflowRig.reset()
                rig { rig ->
                    rig.checked(slot = slot).scores().shouldBeEmpty()
                    val answer = rig.measured(ENTRY, slot = slot)
                    withClue("$slot: $answer") {
                        val score = answer.scores().single()
                        score.right() shouldBe 1
                        score.getValue("wrong").jsonArray shouldHaveSize 1
                        // It is of this check itself.
                        score["checkId"] shouldBe null
                        listOf("cases", "withoutCases").forEach { answer.getValue(it).jsonArray.shouldBeEmpty() }
                    }
                }
            }
        }

        "an entry lets no text go to another model than it names, and the reason has both" {
            alike(wait("one"))
            rig { rig ->
                val score = rig.measured(MeasuredCall(REMARK_TYPE, OTHER)).scores().single()
                withClue("$score") {
                    score.getValue("score") shouldBe JsonNull
                    score.text("reason") shouldContain SMALL
                    score.text("reason") shouldContain OTHER
                }
                rig.gateway.asked.shouldBeEmpty()
                // As a pipeline has them while a change of the model is on its way.
                val both = rig.measured(MeasuredCall(REMARK_TYPE, OTHER), ENTRY)
                both.scores().single().right() shouldBe 1
            }
        }

        "an entry forbids nothing: a model that an approved call of main asks is asked whatever the entry says" {
            alike(wait("one"))
            rig { rig ->
                approved()
                rig
                    .measured(MeasuredCall(REMARK_TYPE, OTHER))
                    .scores()
                    .single()
                    .right() shouldBe 1
            }
        }

        "what is measured is not paid twice: the answer has the score, and the check that it is from" {
            alike(wait("one"), thanks("two"))
            rig { rig ->
                val first = rig.named()
                val paid = rig.read(first).scores().single()
                rig.gateway.asked.clear()
                // The score outlives the protocols; which cases were wrong does not.
                rig.forget()
                // The second entry would let nothing be sent, and nothing has to be. The third is of another slot.
                // The later ones find a score that was itself taken over.
                for ((model, slot) in listOf(SMALL to CheckRig.SLOT, OTHER to CheckRig.SLOT, SMALL to "main")) {
                    val score = rig.measured(MeasuredCall(REMARK_TYPE, model), slot = slot).scores().single()
                    withClue("$model, $slot: $score") {
                        score - "checkId" shouldBe paid - "wrong"
                        score.text("checkId") shouldBe "$first"
                    }
                }
                rig.gateway.asked.shouldBeEmpty()
            }
        }

        "a score that is taken over is a finished measurement of the call for an approval" {
            alike(wait("one"))
            rig { rig ->
                rig.named()
                val second = rig.begun(ENTRY).also { rig.done(it) }
                val fingerprint = changed.fingerprint(REMARK_TYPE)
                rig.checks.last(CALL, REMARK_TYPE, fingerprint, rig.bundleAt(CheckRig.SLOT), CheckRig.SLOT) shouldBe
                    LastCheck(CheckVerdict.PASSED, second, CheckRig.SLOT)
            }
        }

        "of several measurements the last one is taken over" {
            alike(wait("one"))
            rig { rig ->
                rig.named()
                rig.gateway.says("""{"remark_type": "no_request"}""")
                val second = rig.named()
                val score = rig.measured(ENTRY).scores().single()
                withClue("$score") {
                    score.right() shouldBe 0
                    score.text("checkId") shouldBe "$second"
                }
            }
        }

        "a score that was taken over hides no later measurement, whichever of the checks ended last" {
            alike(wait("one"))
            rig { rig ->
                rig.named()
                val copy = rig.begun(ENTRY, slot = "main").also { rig.done(it) }
                rig.gateway.says("""{"remark_type": "no_request"}""")
                val second = rig.named()

                // As when the other two still had cases to run while the second one measured.
                fun later(
                    time: String,
                    of: String,
                ) = rig.replica.rig.execute("UPDATE automation.checks SET $time = $time + interval '1 hour' WHERE $of")
                later("ended_at", "id <> '$second'") shouldBe 2
                later("started_at", "id = '$copy'") shouldBe 1
                val score = rig.measured(ENTRY).scores().single()
                withClue("$score") {
                    score.right() shouldBe 0
                    score.text("checkId") shouldBe "$second"
                }
            }
        }

        "of two sets the changed one alone is sent, and only to the model that the entry names" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            changed.withCases(CALL, REMARK_TYPE, wait("two"), of = WORKFLOW)
            rig { rig ->
                val first = rig.begun(ENTRY)
                rig.done(first).scores() shouldHaveSize 2
                changed.withCases(CALL, REMARK_TYPE, wait("three"), thanks("four"), of = WORKFLOW)
                rig.preview(maya)
                rig.gateway.asked.clear()

                fun scores(model: String) =
                    rig.measured(MeasuredCall(REMARK_TYPE, model)).scores().associateBy { it.text("goldenSet") }
                scores(OTHER).let {
                    it.getValue(changed.sum(RECIPE)).text("checkId") shouldBe "$first"
                    it.getValue(changed.sum(WORKFLOW)).getValue("score") shouldBe JsonNull
                }
                rig.gateway.asked.shouldBeEmpty()
                scores(SMALL).let {
                    it.getValue(changed.sum(RECIPE)).text("checkId") shouldBe "$first"
                    val fresh = it.getValue(changed.sum(WORKFLOW))
                    fresh.right() shouldBe 1
                    fresh["checkId"] shouldBe null
                }
                rig.gateway.asked shouldHaveSize 2
            }
        }

        "nothing is taken over from a try without a score, from another form, nor from another text of the call" {
            alike(wait("one"))
            rig(compared = false) { rig ->
                fun sent(): JsonObject {
                    rig.gateway.asked.clear()
                    val score = rig.measured(ENTRY).scores().single()
                    rig.gateway.asked shouldHaveSize 1
                    score["checkId"] shouldBe null
                    return score
                }
                rig.gateway.answers(404, "")
                sent().getValue("score") shouldBe JsonNull
                sent().right() shouldBe 1
                // As another version of the service would have sent it.
                val other = "UPDATE automation.check_items SET form = 'sha256:other' WHERE passed"
                rig.replica.rig.execute(other) shouldBe 1
                sent().right() shouldBe 1
                changed.changed(CALL, REMARK_TYPE)
                rig.preview(maya)
                sent().right() shouldBe 1
            }
        }

        "a changed call that no entry names is measured by each check, and one without a set is without a case" {
            changed.withCases(CALL, REMARK_TYPE, wait("one"), of = RECIPE)
            rig { rig ->
                approved()
                repeat(2) {
                    val answer = rig.measured(MeasuredCall(SPLIT, SMALL))
                    withClue("$answer") {
                        val score = answer.scores().single()
                        score.text("llmCall") shouldBe REMARK_TYPE
                        score["checkId"] shouldBe null
                        answer.getValue("withoutCases").jsonArray.map { it.jsonPrimitive.content } shouldBe
                            listOf("$CALL:$SPLIT")
                    }
                }
                rig.gateway.asked shouldHaveSize 2
            }
        }

        "the same entries again, in whatever order, are the check that runs; others are another check" {
            rig(start = false) { rig ->
                val wish = MeasuredCall(WISH, SMALL)
                val id = rig.begun(ENTRY, wish)
                rig.begun(wish, ENTRY, wish) shouldBe id
                val pieces = listOf("$CALL:$REMARK_TYPE", "$CALL:$WISH")
                for (other in listOf<() -> UUID>(
                    { rig.begun() },
                    { rig.begun(ENTRY) },
                    { rig.begun(ENTRY, MeasuredCall(WISH, OTHER)) },
                    { rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, pieces) },
                )) {
                    val refused = shouldThrow<RequestRefused> { other() }
                    refused.code shouldBe RequestErrorCode.CHECK_RUNNING
                    checkNotNull(refused.detail).text("checkId") shouldBe "$id"
                }
            }
        }

        "an entry for a call that the slot does not have is refused, and no check is begun" {
            rig { rig ->
                // A recipe is no call.
                for (name in listOf("nobody", RECIPE)) {
                    shouldThrow<RequestRefused> { rig.begun(ENTRY, MeasuredCall(name, SMALL)) }.code shouldBe
                        RequestErrorCode.PIECE_UNKNOWN
                }
                val checks = rig.replica.rig.rows("SELECT id FROM automation.checks") { it.getString(1) }
                checks.shouldBeEmpty()
            }
        }
    })

private const val CALL = "llm_call"
private const val REMARK_TYPE = "order_remark_type"
private const val SPLIT = "remark_split"
private const val WISH = "block_wish"

/** The model that every call of the sample asks, and one that none asks. */
private const val SMALL = "typing-small"
private const val OTHER = "typing-large"
private val ENTRY = MeasuredCall(REMARK_TYPE, SMALL)

/** A recipe and a workflow that ask [REMARK_TYPE]. */
private const val RECIPE = "release_comment_block"
private const val WORKFLOW = "ask_kind"
private val NO_WISH = golden("one", "x", """{"rows": [{"wish": "unknown", "remark_type": "unknown"}]}""")
