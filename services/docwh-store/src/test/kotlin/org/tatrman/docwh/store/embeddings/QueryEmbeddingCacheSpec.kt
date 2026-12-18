// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.embeddings

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.minutes

/**
 * The question's embedding, remembered: one gateway call per question within the ttl, least recently asked
 * out first, batches and failures passing through, size 0 off, hits and misses counted.
 */
class QueryEmbeddingCacheSpec :
    FunSpec({
        /** The gateway: records each call's texts; a text "fail" throws. */
        class Gateway : EmbeddingsPort {
            val calls = mutableListOf<List<String>>()

            override suspend fun embed(texts: List<String>): EmbedResult {
                calls += texts
                if ("fail" in texts) throw IllegalStateException("429 Too Many Requests")
                return EmbedResult(texts.map { floatArrayOf(it.length.toFloat()) }, "model-a", "1", 1)
            }
        }

        class Fx(
            size: Int = 8,
        ) {
            val gateway = Gateway()
            var now = 0L
            val meters = SimpleMeterRegistry()
            val cache = QueryEmbeddingCache(gateway, size, 10.minutes, meters) { now }

            fun ask(vararg texts: String) = runBlocking { cache.embed(texts.toList()) }

            fun count(result: String) = meters.counter(QueryEmbeddingCache.LOOKUPS, "result", result).count()
        }

        test("a question asked again costs no gateway call, and the hit is the first answer, its model with it") {
            val f = Fx()
            val first = f.ask("Kolik váží ventilátor?")
            val again = f.ask("Kolik váží ventilátor?")

            f.gateway.calls shouldContainExactly listOf(listOf("Kolik váží ventilátor?"))
            again shouldBeSameInstanceAs first
            again.modelId shouldBe "model-a"
            f.count("miss") shouldBe 1.0
            f.count("hit") shouldBe 1.0
        }

        test("the key is the exact text: another question, or the same with other spacing, embeds") {
            val f = Fx()
            f.ask("lamp")
            f.ask("lamp ")
            f.ask("fan")
            f.gateway.calls.size shouldBe 3
        }

        test("an answer older than the ttl embeds again") {
            val f = Fx()
            f.ask("lamp")
            f.now += 10.minutes.inWholeNanoseconds - 1
            f.ask("lamp")
            f.gateway.calls.size shouldBe 1
            f.now += 1
            f.ask("lamp")
            f.gateway.calls.size shouldBe 2
        }

        test("at most size questions: the least recently asked goes first") {
            val f = Fx(size = 2)
            f.ask("a")
            f.ask("b")
            f.ask("a") // a is now the most recent
            f.ask("c") // evicts b
            f.ask("a")
            f.ask("b")
            f.gateway.calls.map { it.single() } shouldContainExactly listOf("a", "b", "c", "b")
        }

        test("a batch passes through uncached; size 0 is off") {
            val f = Fx()
            f.ask("a", "b")
            f.ask("a", "b")
            f.ask("a")
            f.gateway.calls.size shouldBe 3

            val off = Fx(size = 0)
            off.ask("a")
            off.ask("a")
            off.gateway.calls.size shouldBe 2
            off.count("miss") shouldBe 0.0
        }

        test("a failed embed is not remembered: the next ask tries the gateway again") {
            val f = Fx()
            shouldThrow<IllegalStateException> { f.ask("fail") }
            shouldThrow<IllegalStateException> { f.ask("fail") }
            f.gateway.calls.size shouldBe 2
        }
    })
