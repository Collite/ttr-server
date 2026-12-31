// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.llm.LlmFailure
import org.tatrman.automation.llm.LlmGateway
import org.tatrman.automation.llm.LlmQuestion
import org.tatrman.ttrp.cases.LlmCase
import java.time.Duration
import java.util.UUID

/** What came of a golden set. Nothing here has a text of it, a prompt or an answer. */
internal sealed interface Score {
    class Measured(
        val cases: Int,
        /** The cases that were not right, in the order of the set. */
        val wrong: List<JsonObject>,
        /** Every model that has answered, as the gateway names it. */
        val models: List<String>,
    ) : Score {
        val right: Int = cases - wrong.size
        val value: Double = right.toDouble() / cases

        /** What is kept as long as the check. */
        val outcome: JsonObject =
            buildJsonObject {
                put("cases", cases)
                put("right", right)
                put("score", value)
                put("models", JsonArray(models.map(::JsonPrimitive)))
            }
    }

    /** Something else than the call ended it. */
    class None(
        val reason: String,
        /** Of the gateway's client, when it was that. */
        val code: String? = null,
    ) : Score {
        override fun toString() = "None($code: $reason)"
    }
}

/**
 * Measures how many texts of a golden set an LLM call answers as they are expected. A text is asked as a run asks it, but
 * what the gateway keeps is no answer to it, and a text that a run would fail at is a wrong one here. All that this replica
 * measures shares one pace: the gateway's limit is the team's, and the runs have it too.
 */
class GoldenScore(
    private val gateway: LlmGateway,
    callsAtOnce: Int,
    /** The sends of a call that says nothing of them. */
    private val defaultSends: Int,
    private val config: ChecksConfig,
) {
    private val places = Semaphore(callsAtOnce)
    private val pace = Pace(config.scorePerMinute)
    private val asker = LlmGateway.Asker.Check(pace::turn)

    internal suspend fun measure(
        call: AskedLlmCall,
        set: List<LlmCase>,
        check: UUID,
    ): Score {
        if (set.size > config.maxScoreCases) {
            return Score.None(
                "the golden set has ${set.size} cases, more than checks.maxScoreCases, ${config.maxScoreCases}",
            )
        }
        val questions =
            try {
                set.map { GoldenQuestion(call, it) }
            } catch (e: CaseRefused) {
                return Score.None(e.message.orEmpty())
            }
        val end = System.nanoTime() + config.scoreTimeout.toNanos()
        val score =
            withTimeoutOrNull(config.scoreTimeout.toMillis()) {
                try {
                    score(questions) { judge(it, call, check, end) }
                } catch (e: NoScore) {
                    e.none
                }
            }
        return score ?: Score.None(
            "it was not measured to its end within checks.scoreTimeout, ${config.scoreTimeout}",
            LlmGateway.LATE,
        )
    }

    private class NoScore(
        val none: Score.None,
    ) : Exception(none.reason)

    private class Judged(
        /** Null when it is right. */
        val wrong: JsonObject?,
        /** Whether a model has answered, rightly or not. */
        val answered: Boolean = false,
        val model: String? = null,
        /** Why the text was refused. */
        val refused: Score.None? = null,
    )

    private suspend fun score(
        questions: List<GoldenQuestion>,
        judge: suspend (GoldenQuestion) -> Judged,
    ): Score {
        val judged = coroutineScope { questions.map { async { judge(it) } }.awaitAll() }
        val refused = judged.firstNotNullOfOrNull { it.refused }
        if (refused != null && judged.none { it.answered }) {
            return Score.None("each text that was sent was refused, so it is the call: ${refused.reason}", refused.code)
        }
        return Score.Measured(
            judged.size,
            judged.mapNotNull { it.wrong },
            judged.mapNotNull { it.model }.distinct().sorted(),
        )
    }

    private suspend fun judge(
        of: GoldenQuestion,
        call: AskedLlmCall,
        check: UUID,
        end: Long,
    ): Judged {
        val prompt = of.prompt ?: return Judged(of.wrongUnasked())
        val question = LlmQuestion(call.name, call.text.model, prompt, call.shape, call.text.sends ?: defaultSends)
        val time = call.text.timeout ?: config.caseTimeout
        while (true) {
            try {
                val answer = places.withPermit { gateway.ask(question, check, time, asker) }
                return Judged(of.wrong(answer.records), answered = true, answer.served)
            } catch (e: LlmFailure) {
                val none = Score.None("the case ${of.name}: ${e.message}", e.code)
                when {
                    e.code == LlmGateway.NO_FIT ->
                        return Judged(of.wrong(GoldenQuestion.UNFIT), answered = true, e.served)
                    e.isOfText -> return Judged(of.wrong(GoldenQuestion.REFUSED), refused = none)
                    e.code != LlmGateway.BUSY -> throw NoScore(none)
                }
                // No run would wait so long. A measurement can, and costs less than one more from the beginning.
                val pause = maxOf(e.after ?: PAUSE, SHORTEST)
                if (end - System.nanoTime() <= pause.toNanos()) throw NoScore(none)
                pace.hold(pause)
            }
        }
    }

    /** Lets so many sends leave in a minute, one after the other and evenly. */
    private class Pace(
        perMinute: Int,
    ) {
        private val step = Duration.ofMinutes(1).toNanos() / perMinute
        private var next = System.nanoTime()

        /** Waits for the next place, and says how long. */
        suspend fun turn(): Duration {
            val began = System.nanoTime()
            val wait = place(began)
            if (wait > 0) delay(Duration.ofNanos(wait + MILLISECOND - 1).toMillis())
            return Duration.ofNanos(System.nanoTime() - began)
        }

        @Synchronized
        private fun place(now: Long): Long {
            // Two readings of this clock may only be subtracted.
            val wait = (next - now).coerceAtLeast(0)
            next = now + wait + step
            return wait
        }

        /** Nothing leaves for so long. */
        @Synchronized
        fun hold(pause: Duration) {
            val until = System.nanoTime() + pause.toNanos()
            if (until - next > 0) next = until
        }

        private companion object {
            const val MILLISECOND = 1_000_000L
        }
    }

    private companion object {
        /** After a limit that the gateway names no pause for. */
        val PAUSE: Duration = Duration.ofSeconds(10)
        val SHORTEST: Duration = Duration.ofSeconds(1)
    }
}
