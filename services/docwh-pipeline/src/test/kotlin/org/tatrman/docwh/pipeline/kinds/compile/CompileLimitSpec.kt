// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds.compile

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import com.typesafe.config.ConfigFactory
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.clients.ChatAnswer
import org.tatrman.docwh.pipeline.clients.CorpusPageWriter
import org.tatrman.docwh.pipeline.clients.LlmGatewayClient
import org.tatrman.docwh.pipeline.clients.LlmGatewayRefusedException
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.compile.CallMeter
import org.tatrman.docwh.pipeline.compile.CompileCost
import org.tatrman.docwh.pipeline.compile.ContradictionDetector
import org.tatrman.docwh.pipeline.compile.CostLimitException
import org.tatrman.docwh.pipeline.compile.EdgeDraft
import org.tatrman.docwh.pipeline.compile.ModelPrices
import org.tatrman.docwh.pipeline.compile.RunSpend
import org.tatrman.docwh.pipeline.compile.WikiCompiler
import org.tatrman.docwh.pipeline.compileCostOf
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.resolve.ResolvedPage
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.unkeptLimits
import org.tatrman.docwh.pipeline.v1.StepState

/**
 * `budget.max_cost_per_run_usd` of the compile family: a call that could pass it is not made, the step fails for good
 * with its reason and writes nothing, and what a run spent is reported, a failed one's too.
 */
class CompileLimitSpec :
    StringSpec({
        val page = """[{"kind":"SUMMARY","title":"S","contentMd":"x"}]"""

        fun limited(usd: Double?): Pack =
            if (usd == null) {
                TestPack.pack
            } else {
                PackLoader.load(
                    TestPack.with("processors/compile.yaml") {
                        require("budget: { timeout_s: 120, retries: 2 }" in it)
                        it.replace("budget: { timeout_s", "budget: { max_cost_per_run_usd: $usd, timeout_s")
                    },
                )
            }

        /** One review document taken to its compile step over the real worker, consumer and planner. */
        class World(
            limit: Double?,
            cost: CompileCost,
            val answer: (Int) -> ChatAnswer,
        ) {
            var calls = 0
            val written = mutableListOf<ResolvedPage>()
            var writeFails = 0
            val llm =
                object : LlmGatewayClient {
                    override suspend fun complete(
                        systemPrompt: String,
                        userPrompt: String,
                    ) = error("chat is what the compile calls")

                    override suspend fun chat(
                        systemPrompt: String,
                        userPrompt: String,
                        maxOutputTokens: Int?,
                    ): ChatAnswer = answer(++calls)
                }
            private val writer =
                object : CorpusPageWriter {
                    override suspend fun writePages(
                        notebookId: String,
                        sourceId: Long,
                        resolved: List<ResolvedPage>,
                        edges: List<EdgeDraft>,
                        loadKey: String,
                    ): List<Long> {
                        if (resolved.isEmpty()) return emptyList()
                        if (writeFails-- > 0) throw StoreException(503, "store/http-503", "busy")
                        written += resolved
                        return resolved.indices.map { 9000L + it }
                    }
                }
            private var compile: HostedKind? = null
            val h: Harness =
                Harness(
                    limited(limit),
                    extraKinds =
                        mapOf(
                            "embed" to HostedKind { item, _ -> HostedResult(Harness.succeeded(item)) },
                            "compile" to
                                object : HostedKind {
                                    override fun run(
                                        item: org.tatrman.dx.protocol.WorkItem,
                                        def: org.tatrman.docwh.pipeline.manifest.ProcessorDef,
                                    ) = compile!!.run(item, def)

                                    override fun spent(item: org.tatrman.dx.protocol.WorkItem) = compile!!.spent(item)
                                },
                        ),
                )

            init {
                compile =
                    CompileKind(
                        h.store,
                        h.catalog,
                        writer,
                        WikiCompiler(llm, systemPrompt = "compile"),
                        ContradictionDetector(llm),
                        cost = cost,
                    )
            }

            private val planId = h.register(Registrations.of("review-001.en")).planId
            val step: StepRow get() = h.steps(planId).single { it.family == "compile" }

            fun counted(): Double =
                h.meters
                    .find("pipeline_run_cost_usd")
                    .tag("family", "compile")
                    .counter()
                    ?.count() ?: 0.0
        }

        val cost = CompileCost(ModelPrices(1.0, 10.0), maxOutputTokens = 1000) // an answer at the cap: 0.01 USD

        fun paid(
            usd: Double,
            content: String = page,
        ) = ChatAnswer(content, tokensIn = 100, tokensOut = 20, costUsd = usd, model = "m-1")

        "a call that could pass the limit is not made: FAILED compile/cost-limit, permanent, no page written" {
            val w = World(0.005, cost) { paid(0.001) }
            w.h.runToEnd()
            w.calls shouldBe 0
            w.step.state shouldBe StepState.STEP_FAILED
            w.step.attempt shouldBe 1 // of 3: none is tried again
            w.step.error!! shouldStartWith "compile/cost-limit"
            w.step.error!! shouldContain "limit of 0.005 USD"
            w.written.shouldBeEmpty()
        }

        "a run within its limit writes its pages and reports tokens and cost" {
            val w = World(0.05, cost) { paid(0.002) }
            w.h.runToEnd()
            w.step.state shouldBe StepState.STEP_DONE
            w.written shouldHaveSize 1
            w.counted() shouldBe (0.002 * w.calls plusOrMinus 1e-9)
        }

        "a redelivered run goes on counting where it stopped" {
            // the store refuses the pages, so each delivery pays for a compile again
            val w = World(0.03, cost) { paid(0.009) }
            w.writeFails = 100
            repeat(4) {
                w.h.runToEnd()
                w.h.clock.advance(300)
            }
            // 0 and 0.009 and 0.018 + about 0.01 stay within 0.03; the next could pass it
            w.calls shouldBe 3
            w.step.error!! shouldStartWith "compile/cost-limit"
            w.counted() shouldBe (0.027 plusOrMinus 1e-9) // the failed run's cost is recorded
        }

        "without a limit nothing is refused, and the cost is still reported" {
            val w = World(null, CompileCost()) { paid(0.7) }
            w.h.runToEnd()
            w.step.state shouldBe StepState.STEP_DONE
            w.counted() shouldBe (0.7 * w.calls plusOrMinus 1e-9)
        }

        "a limit without prices or without a cap fails compile/limit-not-configured, with no call made" {
            val prices = ModelPrices(1.0, 10.0)
            for (missing in listOf(CompileCost(), CompileCost(prices), CompileCost(maxOutputTokens = 10))) {
                val w = World(5.0, missing) { paid(0.001) }
                w.h.runToEnd()
                w.calls shouldBe 0
                w.step.error!! shouldStartWith "compile/limit-not-configured"
                unkeptLimits(limited(5.0), missing) shouldBe listOf("compile")
            }
            unkeptLimits(limited(5.0), cost).shouldBeEmpty()
            unkeptLimits(limited(null), CompileCost()).shouldBeEmpty()
        }

        "an answer cut at the cap degrades and names the cap" {
            val w = World(null, cost) { paid(0.001, content = "[{\"kind\":\"SUMM").copy(finishReason = "length") }
            w.h.runToEnd()
            w.step.state shouldBe StepState.STEP_DONE
            w.h.state.tx { artefact(w.step.runId!!)!! } shouldContain "degraded (output cap)"
        }

        // ── the meter alone ───────────────────────────────────────────────────────────────────────────────────────

        fun meter(
            limit: Double?,
            spend: RunSpend = RunSpend(),
        ) = CallMeter("r/1", limit, cost, spend)

        fun gateway(answer: () -> ChatAnswer) =
            object : LlmGatewayClient {
                override suspend fun complete(
                    systemPrompt: String,
                    userPrompt: String,
                ) = answer().content

                override suspend fun chat(
                    systemPrompt: String,
                    userPrompt: String,
                    maxOutputTokens: Int?,
                ) = answer()
            }

        "a cached answer counts nothing; a call that broke off counts its worst case; a refused one nothing" {
            val m = meter(1.0)
            m.call(gateway { paid(0.4).copy(cached = true) }, "s", "u")
            m.spend.counted shouldBe 0.0
            m.spend.usage.costUsd shouldBe 0.0
            shouldThrow<IllegalStateException> { m.call(gateway { error("timeout") }, "s", "u") }
            m.spend.counted shouldBe (cost.worstCase("s", "u")!! plusOrMinus 1e-12)
            m.spend.usage.costUsd shouldBe 0.0 // counted against the limit, not reported as billed
            shouldThrow<LlmGatewayRefusedException> {
                m.call(gateway { throw LlmGatewayRefusedException("429") }, "s", "u")
            }
            m.spend.counted shouldBe (cost.worstCase("s", "u")!! plusOrMinus 1e-12)
            m.spend.usage.llmCalls shouldBe 3
        }

        "an answer whose cost the gateway does not name counts its tokens at the deployment's prices" {
            val m = meter(1.0)
            m.call(gateway { paid(0.0) }, "s", "u")
            m.spend.counted shouldBe ((100 * 1.0 + 20 * 10.0) / 1e6 plusOrMinus 1e-12)
        }

        "an answer without usage counts its worst case, unless it came from the cache" {
            val m = meter(1.0)
            m.call(gateway { ChatAnswer(page, cached = true) }, "s", "u")
            m.spend.counted shouldBe 0.0
            m.call(gateway { ChatAnswer(page) }, "s", "u")
            m.spend.counted shouldBe (cost.worstCase("s", "u")!! plusOrMinus 1e-12)
            m.spend.usage.costUsd shouldBe 0.0
        }

        "the first contradiction call that could pass the limit fails the run, and the calls before it are counted" {
            val m = meter(0.015)
            m.call(gateway { paid(0.008) }, "s", "u")
            val pages =
                (0..1).map {
                    ResolvedPage(
                        org.tatrman.docwh.pipeline.compile.PageDraft(
                            it,
                            org.tatrman.docwh.store.v1.PageKind.ENTITY,
                            "t",
                            "x",
                            emptyList(),
                        ),
                        org.tatrman.docwh.pipeline.resolve.ResolveOutcome.NEW,
                        null,
                    )
                }
            var asked = false
            val detector =
                ContradictionDetector(
                    gateway {
                        asked = true
                        paid(0.001, "[]")
                    },
                )
            shouldThrow<CostLimitException> { detector.detect(pages, m) }.slug shouldBe "compile/cost-limit"
            asked shouldBe false
            m.spend.usage.costUsd shouldBe 0.008
        }

        "the worst case of Czech text is not below its tokens" {
            // the densest a tokenizer can be: one token per byte; Czech letters with diacritics have two
            val text = "Příliš žluťoučký kůň úpěl ďábelské ódy"
            val worst = CompileCost(ModelPrices(1e6, 0.0), 1).worstCase("", text)!!
            (worst >= text.toByteArray().size) shouldBe true
            (text.toByteArray().size > text.length) shouldBe true
        }

        "prices and cap are read from the environment; a negative one, half a pair or a word is refused" {
            fun of(vararg env: Pair<String, String>) =
                compileCostOf(
                    ConfigFactory
                        .parseString(
                            CompileLimitSpec::class.java
                                .getResource("/application.conf")!!
                                .readText(),
                        ).withFallback(ConfigFactory.parseMap(env.toMap()))
                        .resolve(),
                )
            val pin = "DOCWH_PIPELINE_LLM_GATEWAY_PRICE_IN_PER_M"
            val pout = "DOCWH_PIPELINE_LLM_GATEWAY_PRICE_OUT_PER_M"
            val cap = "DOCWH_PIPELINE_COMPILE_MAX_OUTPUT_TOKENS"
            of().let {
                it.prices shouldBe null
                it.maxOutputTokens shouldBe null
            }
            of(pin to "0.25", pout to "2.0", cap to "8000").let {
                it.prices!!.inPerM shouldBe 0.25
                it.prices!!.outPerM shouldBe 2.0
                it.maxOutputTokens shouldBe 8000
            }
            for (bad in listOf(
                arrayOf(pin to "-1", pout to "2"),
                arrayOf(pin to "NaN", pout to "2"),
                arrayOf(pin to "1"),
                arrayOf(cap to "0"),
                arrayOf(cap to "many"),
            )) {
                shouldThrow<IllegalArgumentException> { of(*bad) }
            }
        }
    })
