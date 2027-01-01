// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.storable
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.ttr.metadata.model.OperationReturn
import java.time.Duration

/** What one send came to. */
sealed interface Sent {
    /** The step's answer, whatever sends are left. */
    data class Final(
        val answer: StepAnswer,
        /** True when it says only what became of this send, and nothing of one before it whose answer was lost. */
        val ofThisSend: Boolean = false,
    ) : Sent

    /** Another send may do better; [otherwise] is the answer when there is none. */
    data class Again(
        val otherwise: StepAnswer,
    ) : Sent
}

/** What an entry into a step knows of its own sends when it asks for the next one. */
data class SoFar(
    /** The number of its last send, 0 before the first. A higher one in the ledger is another entry's. */
    val last: Int = 0,
    /** What the last send met, for the protocol. */
    val met: JsonObject? = null,
)

/** What the ledger says before a send leaves. */
sealed interface Leave {
    /**
     * Send number [attempt] of the step is counted, and the count is committed. [why] an earlier one is not confirmed, if
     * there was one; null when all of them are known not to have left. [rest] is what is left of the run's time.
     */
    data class Go(
        val attempt: Int,
        val why: String?,
        val rest: Duration? = null,
    ) : Leave

    /**
     * All the sends are used up, the last with the number [attempt]; [why] as in [Go]. [last] is the answer when none of
     * them has left.
     */
    data class NoneLeft(
        val attempt: Int,
        val why: String?,
        val last: StepAnswer.NotSent? = null,
    ) : Leave

    /** The run is sealed, or the gate holds the step; the ledger has given it its [outcome]. */
    data class Over(
        val outcome: String,
    ) : Leave
}

/** What the ledger keeps of a step's sends. */
interface Counting {
    /** Counts a send before it leaves. With [limit] null it is not refused for their number. */
    fun leave(
        limit: Int?,
        so: SoFar,
    ): Leave

    /** What send [attempt] of a write met, before the wait for the next one: the run can end while the step waits. */
    fun met(
        attempt: Int,
        answer: StepAnswer,
    )
}

/** What a write's outcome means, by what its operation declares. */
class Outcomes(
    private val returns: Map<String, OperationReturn>,
    private val onError: String?,
) {
    /** [outputs] turns what came back into the step's outputs. */
    fun sent(
        outcome: CallOutcome,
        outputs: (Map<String, Any?>) -> JsonObject,
    ): Sent =
        when (outcome) {
            is CallOutcome.Returned -> Sent.Final(returned(outcome, outputs(outcome.outs)))
            is CallOutcome.Refused ->
                Sent.Final(
                    StepAnswer.Wrote(
                        REFUSED,
                        (outcome.code ?: FailureTexts.DENIED).let {
                            detail("refusedBy" to "policy", "whose" to outcome.by, "reason" to FailureTexts.of(it))
                        },
                        failure =
                            StepAnswer.Failed(
                                "the call is refused: ${outcome.reason}",
                                FailureCode.of(outcome.code ?: FailureTexts.DENIED),
                            ),
                        evaluation = said(outcome.reason),
                    ),
                    ofThisSend = true,
                )
            is CallOutcome.TargetError -> Sent.Final(raised(outcome), ofThisSend = true)
            is CallOutcome.NoAnswer ->
                Sent.Again(
                    StepAnswer.Wrote(
                        Journal.NOT_CONFIRMED,
                        Journal.why("no_answer"),
                        evaluation = said(outcome.reason),
                    ),
                )
            is CallOutcome.NotSent ->
                StepAnswer.NotSent("the call was not sent: ${outcome.reason}", FailureCode.of(outcome.code)).let {
                    if (outcome.again) Sent.Again(it) else Sent.Final(it, ofThisSend = true)
                }
        }

    private fun returned(
        outcome: CallOutcome.Returned,
        outputs: JsonObject,
    ): StepAnswer {
        val code = outcome.code?.toString()
        // What came back is in the protocol by every code; the workflow reads it by one that is a success.
        val kept = JsonObject(mapOf("code" to JsonPrimitive(outcome.code), "returned" to outputs))
        return when (val meaning = code?.let(returns::get)) {
            OperationReturn.Done ->
                StepAnswer.Wrote(
                    Journal.CONFIRMED,
                    detail("code" to code),
                    outputs,
                    evaluation = kept,
                )
            is OperationReturn.Refused ->
                StepAnswer.Wrote(
                    REFUSED,
                    detail("refusedBy" to "target", "reason" to meaning.reason, "code" to code),
                    evaluation = kept,
                )
            null ->
                StepAnswer.Wrote(
                    Journal.NOT_CONFIRMED,
                    detail("why" to "undeclared_code", "code" to code),
                    evaluation = kept,
                )
        }
    }

    private fun raised(error: CallOutcome.TargetError): StepAnswer =
        if (onError == REFUSED) {
            StepAnswer.Wrote(
                REFUSED,
                detail(
                    "refusedBy" to "target",
                    "reason" to FailureTexts.of(FailureTexts.TARGET_ERROR),
                    "code" to error.code,
                ),
                evaluation = said(error.message),
            )
        } else {
            StepAnswer.Wrote(
                Journal.NOT_CONFIRMED,
                detail("why" to "target_error", "code" to error.code),
                evaluation = said(error.message),
            )
        }

    private fun said(message: String) = detail("message" to message)

    private fun detail(vararg values: Pair<String, String?>) =
        JsonObject(values.mapNotNull { (name, value) -> value?.let { name to JsonPrimitive(storable(it)) } }.toMap())

    companion object {
        const val REFUSED = "refused"
    }
}

/**
 * The sends of one entry into a step. All of them together take no longer than [timeout]; [retry] counts the sends of the
 * step over all its entries, and the ledger counts each before it leaves.
 */
class Sends(
    private val retry: Int,
    private val timeout: Duration,
    /** False for a write without a key: it is sent once, whatever [retry] says. */
    private val repeatable: Boolean,
    private val write: Boolean,
    private val now: () -> Long = System::nanoTime,
    /** Scatters the waits between two sends, see [Waits]. */
    private val chance: () -> Double = Waits.AT_RANDOM,
    private val pause: (Duration) -> Unit = { Thread.sleep(it) },
) {
    fun perform(
        counting: Counting,
        send: (attempt: Int, rest: Duration) -> Sent,
    ): StepAnswer {
        val end = now() + timeout.toNanos()
        val limit = if (repeatable) retry else 1
        var last: StepAnswer? = null
        // What the last send itself came to; [last] says what stands after it.
        var met: StepAnswer? = null
        // The answer that stands for a send that may have run, until the target itself says what became of it.
        var unknown: StepAnswer.Wrote? = null
        // The number of this entry's last send. Any other number is of another entry, before this one or beside it.
        var own = 0
        // No longest one: here [retry] ends the sending, and shorter waits would only use its sends up sooner.
        val waits = Waits(chance = chance)
        var wait = waits.next()
        while (true) {
            val rest = Duration.ofNanos(end - now())
            if (last != null && (!rest.isPositive || rest <= wait)) return last.of(own)
            if (last != null) {
                if (write) counting.met(own, checkNotNull(met))
                pause(wait)
                wait = waits.next()
            }
            // A read that comes back after a restart is sent once more, however often it was sent before.
            val so = SoFar(own, last?.met())
            val left: Duration
            when (val counted = counting.leave(if (!write && last == null) null else limit, so)) {
                is Leave.Go -> {
                    left = listOfNotNull(Duration.ofNanos(end - now()), counted.rest).min()
                    if (write && counted.attempt > own + 1) unknown = unknown ?: counted.why?.let(::unconfirmed)
                    own = counted.attempt
                }
                is Leave.NoneLeft -> {
                    if (write && counted.attempt > own) unknown = unknown ?: counted.why?.let(::unconfirmed)
                    return standing(unknown, last ?: counted.last).of(own)
                }
                is Leave.Over -> return StepAnswer.Settled(counted.outcome)
            }
            if (!left.isPositive) {
                val over = StepAnswer.NotSent("the call was not sent: the step's time was over", FailureCode.OWN)
                return standing(unknown, last ?: over).of(own)
            }
            when (val sent = send(own, left)) {
                is Sent.Final ->
                    return if (sent.ofThisSend) (unknown?.after(sent.answer) ?: sent.answer).of(own) else sent.answer
                is Sent.Again -> {
                    met = sent.otherwise
                    // The first loss stands, whatever a later send met.
                    val lost = sent.otherwise as? StepAnswer.Wrote
                    if (lost != null && (unknown == null || unknown.detail == lost.detail)) unknown = lost
                    last = unknown?.takeIf { it !== sent.otherwise }?.after(sent.otherwise) ?: sent.otherwise
                }
            }
        }
    }

    /** The answer when nothing more is sent. */
    private fun standing(
        unknown: StepAnswer.Wrote?,
        last: StepAnswer?,
    ): StepAnswer =
        if (last is StepAnswer.NotSent &&
            unknown != null
        ) {
            unknown.after(last)
        } else {
            checkNotNull(last ?: unknown)
        }

    /** [own] is this entry's last send, 0 when it made none: then it answers for the entries before it. */
    private fun StepAnswer.of(own: Int): StepAnswer =
        when {
            own == 0 -> this
            this is StepAnswer.Wrote -> copy(own = own)
            this is StepAnswer.NotSent -> copy(own = own)
            else -> this
        }

    private fun StepAnswer.met(): JsonObject? =
        evaluation ?: when (this) {
            is StepAnswer.NotSent -> JsonObject(mapOf("message" to JsonPrimitive(storable(message))))
            else -> null
        }

    /** This answer stands, and the protocol has what a [later] send met beside it. */
    private fun StepAnswer.Wrote.after(later: StepAnswer): StepAnswer {
        val met =
            when (later) {
                is StepAnswer.Wrote -> mapOf("outcome" to JsonPrimitive(later.effect)) + later.detail.orEmpty()
                is StepAnswer.NotSent ->
                    mapOf("outcome" to JsonPrimitive("not_sent"), "message" to JsonPrimitive(storable(later.message)))
                else -> emptyMap()
            }
        val all = JsonObject(met + later.evaluation.orEmpty())
        return copy(evaluation = JsonObject(evaluation.orEmpty() + ("later" to all)))
    }

    private fun unconfirmed(why: String) = StepAnswer.Wrote(Journal.NOT_CONFIRMED, Journal.why(why))
}
