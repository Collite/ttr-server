// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.ttr.metadata.model.OperationReturn
import java.time.Duration

/** What an outcome of a write means, and how often and how long a step sends. Times are made up; nothing waits. */
class SendsSpec :
    StringSpec({
        val outcomes =
            Outcomes(mapOf("0" to OperationReturn.Done, "1" to OperationReturn.Refused("already released")), null)
        val strict = Outcomes(emptyMap(), "refused")

        fun Outcomes.of(outcome: CallOutcome) =
            sent(outcome) { outs -> JsonObject(outs.mapValues { JsonPrimitive(it.value as Long) }) }

        val back = mapOf("lines" to 4L)
        val lines = json("""{"lines": 4}""")

        "a declared success is confirmed and has its outputs, and the protocol has them too" {
            outcomes.of(CallOutcome.Returned(0, back)) shouldBe
                Sent.Final(
                    StepAnswer.Wrote(
                        "done_confirmed",
                        json("""{"code": "0"}"""),
                        lines,
                        evaluation = json("""{"code": 0, "returned": {"lines": 4}}"""),
                    ),
                )
        }

        "a declared refusal of the target has its reason; what came back is for the protocol only" {
            outcomes.of(CallOutcome.Returned(1, back)) shouldBe
                Sent.Final(
                    StepAnswer.Wrote(
                        "refused",
                        json("""{"refusedBy": "target", "reason": "already released", "code": "1"}"""),
                        evaluation = json("""{"code": 1, "returned": {"lines": 4}}"""),
                    ),
                )
        }

        "a code that is not declared, or none, is not confirmed" {
            for ((code, detail) in listOf(
                7 to """{"why": "undeclared_code", "code": "7"}""",
                null to """{"why": "undeclared_code"}""",
            )) {
                val answer = (outcomes.of(CallOutcome.Returned(code, back)) as Sent.Final).answer as StepAnswer.Wrote
                withClue("$code") {
                    Triple(answer.effect, answer.detail, answer.output) shouldBe
                        Triple("done_not_confirmed", json(detail), null)
                    answer.failure shouldBe null
                }
            }
        }

        "a text that the ledger cannot store is cut to what it can" {
            val zero = 0.toChar()
            val answer = outcomes.of(CallOutcome.Refused("rule 7", "no${zero}grant" + "x".repeat(1000)))
            val said = (answer as Sent.Final).answer.evaluation!!.getValue("message") as JsonPrimitive
            said.content shouldBe "nogrant" + "x".repeat(493)
        }

        "a refusal by the policy is an effect, and the step fails" {
            outcomes.of(CallOutcome.Refused("rule 7", "no grant")) shouldBe
                Sent.Final(
                    StepAnswer.Wrote(
                        "refused",
                        json(
                            """{"refusedBy": "policy", "whose": "rule 7", "reason": "PERMISSION_DENIED: the policy does not allow it"}""",
                        ),
                        failure =
                            StepAnswer.Failed("the call is refused: no grant", FailureCode.of("PERMISSION_DENIED")),
                        evaluation = json("""{"message": "no grant"}"""),
                    ),
                    ofThisSend = true,
                )
        }

        "an error of the database is what the operation says it is" {
            val error = CallOutcome.TargetError("SP001", "locked")
            outcomes.of(error) shouldBe
                Sent.Final(
                    StepAnswer.Wrote(
                        "done_not_confirmed",
                        json("""{"why": "target_error", "code": "SP001"}"""),
                        evaluation = json("""{"message": "locked"}"""),
                    ),
                    ofThisSend = true,
                )
            strict.of(error) shouldBe
                Sent.Final(
                    StepAnswer.Wrote(
                        "refused",
                        texts(
                            "refusedBy" to "target",
                            "reason" to FailureTexts.of("procedure_failed"),
                            "code" to "SP001",
                        ),
                        evaluation = json("""{"message": "locked"}"""),
                    ),
                    ofThisSend = true,
                )
        }

        "no answer may be sent again, and is not confirmed otherwise" {
            outcomes.of(CallOutcome.NoAnswer("cut")) shouldBe Sent.Again(unanswered())
        }

        "what was not sent has no effect; it is tried again only where a later try may pass" {
            val answer = StepAnswer.NotSent("the call was not sent: no worker", FailureCode.of("step-broken"))
            outcomes.of(CallOutcome.NotSent("no worker", again = true)) shouldBe Sent.Again(answer)
            outcomes.of(CallOutcome.NotSent("no worker", again = false)) shouldBe Sent.Final(answer, ofThisSend = true)
        }

        "the code that the door gave goes with the answer" {
            val refused = outcomes.of(CallOutcome.Refused("rule 7", "no grant", "procedure_not_decided")) as Sent.Final
            (refused.answer as StepAnswer.Wrote).let {
                it.failure!!.code shouldBe FailureCode.of("procedure_not_decided")
                it.detail["reason"] shouldBe
                    JsonPrimitive("procedure_not_decided: the policy gave no decision on the call")
            }
            val notSent = outcomes.of(CallOutcome.NotSent("db1", again = true, "no_procedure_worker")) as Sent.Again
            (notSent.otherwise as StepAnswer.NotSent).code shouldBe FailureCode.of("no_procedure_worker")
        }

        "a keyed write is sent until it has an answer" {
            val rig = Rig()
            rig.perform(LOST, LOST, DONE) shouldBe DONE.answer
            rig.sent shouldContainExactly listOf(1, 2, 3)
        }

        "the number of sends holds over all entries, and what the last one came to stays" {
            Rig().let {
                it.perform(LOST, LOST, LOST, DONE) shouldBe unanswered()
                it.sent shouldContainExactly listOf(1, 2, 3)
            }
            Rig(before = 2).let {
                // Of the two losses the first one is told.
                it.perform(LOST, DONE).effect() shouldBe
                    StepAnswer.Wrote("done_not_confirmed", json("""{"why": "restart"}"""))
                it.sent shouldContainExactly listOf(3)
            }
        }

        "a keyed write that comes back with no send left is not sent, and says why" {
            val rig = Rig(before = 3)
            rig.perform(DONE) shouldBe StepAnswer.Wrote("done_not_confirmed", json("""{"why": "restart"}"""))
            rig.sent shouldBe emptyList()
        }

        "sends of an earlier entry that never left are no loss" {
            Rig(before = 1, lost = false).let {
                it.perform(DONE) shouldBe DONE.answer
                it.sent shouldContainExactly listOf(2)
            }
            Rig(before = 1, lost = false).let {
                it.perform(NOT_SENT, NOT_SENT) shouldBe NOT_SENT.otherwise
                it.sent shouldContainExactly listOf(2, 3)
            }
            Rig(before = 1, lost = false).perform(LOST, LOST) shouldBe unanswered()
            // None is left, and the ledger knows what the last one met.
            Rig(before = 3, lost = false).let {
                it.perform(DONE) shouldBe StepAnswer.NotSent("no worker, says the ledger", WORKER)
                it.sent shouldBe emptyList()
            }
        }

        "after a lost answer, a send that was refused or not sent does not say that nothing ran" {
            val refused =
                Sent.Final(
                    StepAnswer.Wrote("refused", failure = StepAnswer.Failed("no grant", WORKER)),
                    ofThisSend = true,
                )
            for (second in listOf(refused, NOT_SENT)) {
                Rig().perform(LOST, second, NOT_SENT).effect() shouldBe unanswered().effect()
                // The lost one was sent by an entry before this.
                Rig(before = 1).perform(second, NOT_SENT).effect() shouldBe
                    StepAnswer.Wrote("done_not_confirmed", json("""{"why": "restart"}"""))
                Rig().perform(second, NOT_SENT, NOT_SENT) shouldBe
                    if (second is Sent.Final) second.answer else NOT_SENT.otherwise
            }
            Rig().perform(LOST, DONE) shouldBe DONE.answer
            Rig(before = 1).perform(DONE) shouldBe DONE.answer
        }

        "a lost answer, then a refusal, no send or an error: not confirmed, until the target answers" {
            val sequences =
                listOf(
                    CallOutcome.Refused("rule 7", "no grant"),
                    CallOutcome.NotSent("no worker", again = false),
                    CallOutcome.TargetError("SP001", "locked"),
                )
            for (table in listOf(outcomes, strict)) {
                val lost = table.of(CallOutcome.NoAnswer("cut"))
                for (second in sequences) {
                    withClue("$second") {
                        Rig().perform(lost, table.of(second)).effect() shouldBe unanswered().effect()
                    }
                }
                val answered = table.of(CallOutcome.Returned(1, back)) as Sent.Final
                Rig().perform(lost, answered) shouldBe answered.answer
            }
        }

        "the protocol keeps what the later send met" {
            fun later(outcome: CallOutcome): Map<String, String> {
                val answer = Rig(before = 1).perform(outcomes.of(outcome), outcomes.of(outcome))
                val later = answer.evaluation.orEmpty()["later"] as? JsonObject
                return later.orEmpty().mapValues { (it.value as JsonPrimitive).content }
            }
            later(CallOutcome.Refused("rule 7", "no grant")) shouldBe
                mapOf(
                    "outcome" to "refused",
                    "refusedBy" to "policy",
                    "whose" to "rule 7",
                    "reason" to "PERMISSION_DENIED: the policy does not allow it",
                    "message" to "no grant",
                )
            later(CallOutcome.NotSent("no worker", again = false)) shouldBe
                mapOf("outcome" to "not_sent", "message" to "the call was not sent: no worker")
            later(CallOutcome.NotSent("no worker", again = true)) shouldBe
                mapOf("outcome" to "not_sent", "message" to "the call was not sent: no worker")
            later(CallOutcome.TargetError("SP001", "locked")) shouldBe
                mapOf(
                    "outcome" to "done_not_confirmed",
                    "why" to "target_error",
                    "code" to "SP001",
                    "message" to "locked",
                )
        }

        "a write without a key is sent once, also when it was not sent at all" {
            for (first in listOf(LOST, NOT_SENT)) {
                val rig = Rig(repeatable = false)
                rig.perform(first, DONE) shouldBe first.otherwise
                rig.sent shouldContainExactly listOf(1)
            }
        }

        "a read that comes back is sent once more, whatever the count says, and only once" {
            val rig = Rig(before = 5, write = false)
            rig.perform(LOST, DONE) shouldBe LOST.otherwise
            rig.sent shouldContainExactly listOf(6)
        }

        "one time-out covers all sends of an entry, and each gets what is left of it" {
            val rig = Rig(timeout = 10, takes = 4)
            rig.perform(LOST, LOST, LOST, DONE) shouldBe unanswered()
            rig.sent shouldContainExactly listOf(1, 2, 3)
            rig.rests.map { it.toSeconds() } shouldContainExactly listOf(10, 5, 1)
        }

        "a send that another entry made in between may have run, whatever became of this entry's own" {
            val restart = StepAnswer.Wrote("done_not_confirmed", json("""{"why": "restart"}"""))
            val refused =
                Sent.Final(
                    StepAnswer.Wrote("refused", failure = StepAnswer.Failed("no grant", WORKER)),
                    ofThisSend = true,
                )
            for (second in listOf(refused, NOT_SENT)) {
                val rig = Rig(others = setOf(2))
                rig.perform(NOT_SENT, second).effect() shouldBe restart
                rig.sent shouldContainExactly listOf(1, 3)
            }
            val rig = Rig(others = setOf(2, 3))
            rig.perform(NOT_SENT).effect() shouldBe restart
            rig.sent shouldContainExactly listOf(1)
        }

        "the ledger hears what the entry knows of its sends" {
            val rig = Rig()
            rig.perform(NOT_SENT, LOST, DONE)
            rig.told shouldContainExactly
                listOf(
                    SoFar(),
                    SoFar(1, met = json("""{"message": "no worker"}""")),
                    SoFar(2, json("""{"message": "cut"}""")),
                )
            // Before each wait the ledger has what became of the send before it.
            rig.kept shouldContainExactly listOf(1 to NOT_SENT.otherwise, 2 to LOST.otherwise)
        }

        "an answer says which send it speaks of, and the target's own answer speaks of the write" {
            val refused =
                Sent.Final(
                    StepAnswer.Wrote("refused", failure = StepAnswer.Failed("no grant", WORKER)),
                    ofThisSend = true,
                )
            for ((script, own) in listOf(
                listOf(DONE) to null,
                listOf(LOST, DONE) to null,
                listOf(refused) to 1,
                listOf(NOT_SENT, refused) to 2,
                listOf(LOST, LOST, LOST) to 3,
                listOf(NOT_SENT, NOT_SENT, NOT_SENT) to 3,
            )) {
                val rig = Rig()
                rig.perform(*script.toTypedArray())
                withClue("$script") { rig.own shouldBe own }
            }
            // This one made no send: it answers for the entries before it.
            val none = Rig(before = 3)
            none.perform().effect() shouldBe StepAnswer.Wrote("done_not_confirmed", json("""{"why": "restart"}"""))
            none.own shouldBe null
        }

        "a send is given the smaller of the step's rest and the run's" {
            for ((step, run, given) in listOf(Triple(30L, 4L, 4L), Triple(3L, 40L, 3L))) {
                val rig = Rig(timeout = step, runRest = Duration.ofSeconds(run))
                rig.perform(DONE)
                rig.rests shouldContainExactly listOf(Duration.ofSeconds(given))
            }
            val none = Rig(runRest = Duration.ZERO)
            none.perform(DONE) shouldBe
                StepAnswer.NotSent("the call was not sent: the step's time was over", FailureCode.OWN)
            none.sent shouldBe emptyList()
        }

        "when the count took all the time that was left, nothing leaves" {
            val first = Rig(timeout = 5, slow = 6)
            first.perform(DONE) shouldBe
                StepAnswer.NotSent("the call was not sent: the step's time was over", FailureCode.OWN)
            first.sent shouldBe emptyList()
            val second = Rig(timeout = 10, slow = 6)
            second.perform(LOST, DONE) shouldBe unanswered()
            second.sent shouldContainExactly listOf(1)
        }

        "the pauses double without a longest one, for the number of sends ends them" {
            val rig = Rig(timeout = 1_000, retry = 10)
            rig.perform(*Array(10) { LOST })
            rig.sent.size shouldBe 10
            // The last one is before the ledger says that no send is left.
            rig.pauses shouldContainExactly
                listOf(200L, 400L, 800L, 1_600L, 3_200L, 6_400L, 12_800L, 25_600L, 51_200L, 102_400L)
        }

        "a pause gets up to half of its length more, and is measured against the time as it was drawn" {
            val rig = Rig(retry = 5, chance = { 0.5 })
            rig.perform(*Array(5) { LOST })
            rig.pauses shouldContainExactly listOf(250L, 500L, 1_000L, 2_000L, 4_000L)

            // In 2 s the third pause fits with 0.8 s and not with 1.16 s.
            for ((chance, sends) in listOf(0.0 to 4, 0.9 to 3)) {
                val short = Rig(timeout = 2, retry = 5, chance = { chance })
                short.perform(*Array(5) { LOST })
                withClue("chance $chance") { short.sent.size shouldBe sends }
            }
        }

        "a target that is silent for the whole time gets one send" {
            val rig = Rig(timeout = 10, takes = 10)
            rig.perform(LOST, DONE) shouldBe unanswered()
            rig.sent shouldContainExactly listOf(1)
        }

        "when the run is over before a send, the ledger's end is the step's" {
            val rig = Rig(overAt = 2)
            rig.perform(LOST, DONE) shouldBe StepAnswer.Settled("failed")
            rig.sent shouldContainExactly listOf(1)
        }
    })

private val DONE = Sent.Final(StepAnswer.Wrote("done_confirmed"))
private val LOST = Sent.Again(unanswered())
private val WORKER = FailureCode.of("no_procedure_worker")
private val NOT_SENT = Sent.Again(StepAnswer.NotSent("no worker", WORKER))

/** The answer without what is for the protocol only. */
private fun StepAnswer.effect() = (this as StepAnswer.Wrote).copy(evaluation = null)

private fun unanswered() =
    StepAnswer.Wrote(
        "done_not_confirmed",
        json("""{"why": "no_answer"}"""),
        evaluation = json("""{"message": "cut"}"""),
    )

private fun texts(vararg values: Pair<String, String>) =
    JsonObject(
        values.toMap().mapValues {
            JsonPrimitive(it.value)
        },
    )

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

/** A step whose earlier entries made [before] sends; each send [takes] some seconds of a clock of its own. */
private class Rig(
    private var before: Int = 0,
    timeout: Long = 60,
    private val takes: Long = 0,
    repeatable: Boolean = true,
    write: Boolean = true,
    private val overAt: Int? = null,
    /** The numbers of the sends that an entry beside this one makes. */
    private val others: Set<Int> = emptySet(),
    /** The seconds that the ledger takes for each count. */
    private val slow: Long = 0,
    private val runRest: Duration? = null,
    /** False when the ledger knows that no send of an earlier entry has left. */
    private val lost: Boolean = true,
    retry: Int = 3,
    /** What each pause gets more, 1 for half of it. */
    chance: () -> Double = { 0.0 },
) {
    private var clock = 0L
    val pauses = mutableListOf<Long>()
    val sent = mutableListOf<Int>()
    val rests = mutableListOf<Duration>()
    val told = mutableListOf<SoFar>()
    val kept = mutableListOf<Pair<Int, StepAnswer>>()

    /** The number the last answer carries, when it speaks only of this entry's sends. */
    var own: Int? = null
        private set
    private val sends =
        Sends(retry, Duration.ofSeconds(timeout), repeatable, write, now = { clock }, chance = chance) {
            pauses += it.toMillis()
            clock += it.toNanos()
        }

    fun perform(vararg script: Sent): StepAnswer {
        val left = script.toMutableList()
        val counting =
            object : Counting {
                override fun leave(
                    limit: Int?,
                    so: SoFar,
                ): Leave {
                    told += so
                    clock += Duration.ofSeconds(slow).toNanos()
                    while (before + 1 in others) before++
                    val why = "restart".takeIf { lost }
                    val last = StepAnswer.NotSent("no worker, says the ledger", WORKER).takeIf { !lost }
                    return when {
                        before + 1 == overAt -> Leave.Over("failed")
                        limit != null && before >= limit -> Leave.NoneLeft(before, why, last)
                        else -> Leave.Go(++before, why, runRest)
                    }
                }

                override fun met(
                    attempt: Int,
                    answer: StepAnswer,
                ) {
                    kept += attempt to answer
                }
            }
        val answer =
            sends.perform(counting) { attempt, rest ->
                sent += attempt
                rests += rest
                clock += Duration.ofSeconds(takes).toNanos()
                left.removeFirst()
            }
        own = (answer as? StepAnswer.Wrote)?.own ?: (answer as? StepAnswer.NotSent)?.own
        return when (answer) {
            is StepAnswer.Wrote -> answer.copy(own = null)
            is StepAnswer.NotSent -> answer.copy(own = null)
            else -> answer
        }
    }
}
