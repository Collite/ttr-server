// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.fuzzy.config.AppConfig
import org.tatrman.fuzzy.loader.LoaderSource
import org.tatrman.nlp.v1.BatchLemmatizeResponse
import org.tatrman.nlp.v1.LemmaFeatures
import org.tatrman.nlp.v1.LemmaList

/** A declared value label is met by its base form: loaded by the repository, asked for by [SpanQuery.wordForms]. */
class LabelBaseFormTest :
    StringSpec({

        fun label(
            value: String,
            method: String = "EXACT",
            source: SourceTag = SourceTag.METADATA,
            targetClass: TargetClass = TargetClass.MEMBER,
        ) = Candidate.vocabulary("$CATEGORY.$value", value, "$CATEGORY.$value", source, method, targetClass)

        val words =
            listOf(
                WordForm("otevřená", "otevřený", "Pos", "Pos"),
                WordForm("doručená", "doručený", "Pos", "Pos"),
                WordForm("nedoručená", "doručený", "Neg", "Pos"),
                WordForm("čerpací", "čerpací", "Pos", "Pos"),
                WordForm("stanice", "stanice"),
            ).associateBy { it.word }

        suspend fun matcher(
            rows: List<Candidate>,
            known: Map<String, WordForm> = words,
        ): FuzzyMatcher {
            val lemmatizer =
                object : Lemmatizer {
                    override suspend fun lemmatize(tokens: Collection<String>) = NoopLemmatizer.lemmatize(tokens)

                    override suspend fun wordForms(words: Collection<String>) = known.filterKeys { it in words }
                }
            val repository =
                StringRepository(
                    AppConfig(serverPort = 0, grpcPort = 0, grpcReflectionEnabled = false, refreshIntervalSeconds = 0),
                    object : LoaderSource {
                        override suspend fun loadNextCache() = mapOf(CATEGORY to rows)
                    },
                    lemmatizer = lemmatizer,
                )
            repository.forceRefresh()
            return FuzzyMatcher(repository)
        }

        suspend fun FuzzyMatcher.ask(
            text: String,
            vararg forms: WordForm,
            categories: List<String> = listOf(CATEGORY),
        ) = batchMatch(listOf(SpanQuery(text, categories, 10, forms.toList()))).results.single().matches

        val open = WordForm("otevřených", "otevřený", "Pos", "Pos")

        "a feminine label is met by a plural genitive, and says how" {
            val hit = matcher(listOf(label("Otevřená"))).ask("otevřených", open).single()

            hit.candidate shouldBe "Otevřená"
            hit.provenance?.norm shouldBe "lemma"
            hit.provenance?.algorithm shouldBe null
            hit.provenance?.method shouldBe "BASE_FORM"
        }

        "„nedoručených“ meets the undelivered alone" {
            matcher(listOf(label("Doručená"), label("Nedoručená")))
                .ask("nedoručených", WordForm("nedoručených", "doručený", "Neg", "Pos"))
                .map { it.candidate } shouldContainExactly listOf("Nedoručená")
        }

        "several words are met word by word, and a part of them is not enough" {
            val m = matcher(listOf(label("Čerpací stanice")))
            val stations = WordForm("stanic", "stanice")
            m.ask("čerpacích stanic", WordForm("čerpacích", "čerpací", "Pos", "Pos"), stations).map {
                it.candidate
            } shouldContainExactly
                listOf("Čerpací stanice")
            m.ask("stanic", stations).shouldBeEmpty()
        }

        "without word forms, and without a category, nothing is met by its base form" {
            val m = matcher(listOf(label("Otevřená")))
            m.ask("otevřených").shouldBeEmpty()
            m
                .ask(
                    "otevřených",
                    open,
                    categories = emptyList(),
                ).filter { it.provenance?.norm == "lemma" }
                .shouldBeEmpty()
        }

        "only a declared label held to its written form has one" {
            listOf(
                label("Otevřená", method = "TOKENS"),
                label("Otevřená", source = SourceTag.MEMBER),
                label("Otevřená", targetClass = TargetClass.MODEL_OBJECT),
            ).forEach { row ->
                matcher(listOf(row)).ask("otevřených", open).filter { it.provenance?.norm == "lemma" }.shouldBeEmpty()
            }
        }

        "a word the lemmatiser does not know leaves its label as written" {
            matcher(listOf(label("Otevřená")), known = emptyMap()).ask("otevřených", open).shouldBeEmpty()
        }

        "a label met as written keeps that reading, and comes once" {
            val hit = matcher(listOf(label("Otevřená"))).ask("Otevřená", words.getValue("otevřená")).single()
            hit.provenance?.norm shouldBe null
        }

        "nlp's answer is read one word a slot, the token that is not plain speaks for the word" {
            fun list(vararg read: Triple<String, String, String>) =
                LemmaList
                    .newBuilder()
                    .addAllLemmas(read.map { it.first })
                    .addAllFeatures(
                        read.map {
                            LemmaFeatures
                                .newBuilder()
                                .setPolarity(it.second)
                                .setDegree(it.third)
                                .build()
                        },
                    ).build()

            val response =
                BatchLemmatizeResponse
                    .newBuilder()
                    .addResults(list(Triple("e", "", ""), Triple("-", "", ""), Triple("shop", "", "")))
                    .addResults(list(Triple("doručený", "Neg", "Pos")))
                    .addResults(list(Triple("malý", "Neg", "Cmp"), Triple("/", "", ""), Triple("velký", "Pos", "Pos")))
                    .build()
            GrpcNlpBatchClient.wordForms(listOf("e-shop", "nedoručená", "nemenší/velká"), response) shouldBe
                listOf(
                    WordForm("e-shop", "e - shop"),
                    WordForm("nedoručená", "doručený", "Neg", "Pos"),
                    WordForm("nemenší/velká", "malý / velký", "Neg", "Cmp"),
                )
        }

        "an nlp that does not know the features gives no base forms, rather than the opposite" {
            val old =
                BatchLemmatizeResponse
                    .newBuilder()
                    .addResults(
                        LemmaList.newBuilder().addLemmas("doručený"),
                    ).build()
            GrpcNlpBatchClient.wordForms(listOf("nedoručená"), old) shouldBe null
        }
    }) {
    private companion object {
        const val CATEGORY = "er.entity.shipment.status"
    }
}
