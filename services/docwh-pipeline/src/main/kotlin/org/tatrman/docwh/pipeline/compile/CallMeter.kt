// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.compile

import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.clients.ChatAnswer
import org.tatrman.docwh.pipeline.clients.LlmGatewayClient
import org.tatrman.docwh.pipeline.clients.LlmGatewayRefusedException
import org.tatrman.docwh.pipeline.kinds.KindRefusedException
import org.tatrman.dx.protocol.Usage
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * What a deployment says about the compile's model, for the limit of a run: its prices in USD per million tokens — of
 * the dearest model the gateway's route can reach, its fallbacks included — and the cap on the tokens of one answer.
 * They plan and never replace what the gateway says it billed. Each may be missing; a limit needs both.
 */
class ModelPrices(
    val inPerM: Double,
    val outPerM: Double,
) {
    init {
        require(inPerM.isFinite() && inPerM >= 0 && outPerM.isFinite() && outPerM >= 0) {
            "the compile model's prices must be finite and not negative (were $inPerM and $outPerM)"
        }
    }

    fun of(
        tokensIn: Long,
        tokensOut: Long,
    ): Double = (tokensIn * inPerM + tokensOut * outPerM) / PER_MILLION

    private companion object {
        const val PER_MILLION = 1_000_000.0
    }
}

class CompileCost(
    val prices: ModelPrices? = null,
    val maxOutputTokens: Int? = null,
) {
    init {
        require(maxOutputTokens == null || maxOutputTokens > 0) {
            "the compile's cap on output tokens must be above 0 (was $maxOutputTokens)"
        }
    }

    /**
     * The most a call can cost: a token is never shorter than one byte, so the prompt's UTF-8 bytes are a bound on its
     * tokens; [ENVELOPE_TOKENS] are for what the provider adds around the messages; the answer ends at the cap. Null
     * without prices or a cap.
     */
    fun worstCase(vararg messages: String): Double? {
        val prices = prices ?: return null
        val cap = maxOutputTokens ?: return null
        return prices.of(messages.sumOf { it.toByteArray().size.toLong() } + ENVELOPE_TOKENS, cap.toLong())
    }

    private companion object {
        const val ENVELOPE_TOKENS = 100L
    }
}

/** A call that could take the run past its limit was not made, or the limit cannot be kept: the step fails for good. */
class CostLimitException(
    slug: String,
    message: String,
) : KindRefusedException(slug, message)

/** What one compile run has spent, over its redeliveries: [counted] against its limit, and what it reports. */
class RunSpend {
    var counted = 0.0
        internal set
    var usage = Usage()
        internal set
}

/**
 * The calls of one compile run: each is counted in [spend], and with a limit ([limitUsd], the manifest's
 * `budget.max_cost_per_run_usd`) a call whose worst case would pass it is not made ([CostLimitException]).
 *
 * A call counts what the gateway billed for it; nothing when its cache answered; its tokens at the deployment's prices
 * when the gateway names no cost; its worst case when it broke off or came without any usage, since the provider may have charged for it. A call
 * the gateway refused with a 4xx counts nothing.
 */
class CallMeter(
    private val runId: String,
    private val limitUsd: Double?,
    private val cost: CompileCost,
    val spend: RunSpend,
) {
    private val log = LoggerFactory.getLogger(CallMeter::class.java)

    /** The last call's answer, null when it broke off. */
    var last: ChatAnswer? = null
        private set
    var lastMs = 0L
        private set

    suspend fun call(
        llm: LlmGatewayClient,
        systemPrompt: String,
        userPrompt: String,
    ): ChatAnswer {
        last = null
        lastMs = 0
        val worst = cost.worstCase(systemPrompt, userPrompt)
        refuseOverLimit(worst)
        val started = System.nanoTime()
        val answer =
            try {
                llm.chat(systemPrompt, userPrompt, cost.maxOutputTokens)
            } catch (e: Exception) {
                lastMs = (System.nanoTime() - started) / NANOS_PER_MS
                spend.usage = spend.usage.copy(llmCalls = spend.usage.llmCalls + 1)
                if (e !is LlmGatewayRefusedException) spend.counted += worst ?: 0.0
                throw e
            }
        lastMs = (System.nanoTime() - started) / NANOS_PER_MS
        last = answer
        val billed =
            when {
                answer.cached -> 0.0
                answer.costUsd > 0 -> answer.costUsd
                else -> cost.prices?.of(answer.tokensIn, answer.tokensOut) ?: 0.0
            }
        // no tokens for a prompt that was sent: the provider reported no usage, so what it charged is unknown
        val unreported = !answer.cached && answer.costUsd <= 0 && answer.tokensIn == 0L
        spend.counted += if (unreported) worst ?: 0.0 else billed
        spend.usage =
            spend.usage.let {
                it.copy(
                    tokensIn = it.tokensIn + answer.tokensIn,
                    tokensOut = it.tokensOut + answer.tokensOut,
                    costUsd = it.costUsd + billed,
                    modelEcho = answer.model.ifEmpty { it.modelEcho },
                    llmCalls = it.llmCalls + 1,
                )
            }
        if (answer.cutAtCap) {
            log.warn("{}: an answer was cut at the cap of {} output tokens", runId, cost.maxOutputTokens)
        }
        return answer
    }

    private fun refuseOverLimit(worst: Double?) {
        val limit = limitUsd ?: return
        if (worst == null) {
            throw CostLimitException(
                "compile/limit-not-configured",
                "the manifest limits a run to ${usd(
                    limit,
                )} USD, and this deployment has no prices or no cap on output tokens",
            )
        }
        if (spend.counted + worst > limit) {
            throw CostLimitException(
                "compile/cost-limit",
                "the next call could cost ${usd(
                    worst,
                )} USD; with ${usd(spend.counted)} USD counted so far it could pass " +
                    "the run's limit of ${usd(limit)} USD",
            )
        }
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000

        /** Up to six decimals, no exponent. */
        fun usd(v: Double): String =
            BigDecimal(v).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }
}

/** The spends of the runs seen last, by run id, in memory: a redelivered run goes on counting, a restart forgets. */
class SpendBook(
    private val size: Int = 1000,
) {
    private val spends =
        object : LinkedHashMap<String, RunSpend>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RunSpend>) =
                this.size > this@SpendBook.size
        }

    @Synchronized
    fun of(runId: String): RunSpend = spends.getOrPut(runId) { RunSpend() }

    @Synchronized
    fun find(runId: String): RunSpend? = spends[runId]
}
