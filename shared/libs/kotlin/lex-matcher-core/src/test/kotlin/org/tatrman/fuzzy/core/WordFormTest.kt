// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class WordFormTest :
    StringSpec({

        fun form(
            word: String,
            lemma: String,
            polarity: String = "Pos",
            degree: String = "Pos",
        ) = WordForm(word, lemma, polarity, degree)

        fun base(vararg words: WordForm) = WordForm.baseForm(words.toList())

        "two forms of one word have one base form, in gender, number and case" {
            base(form("otevřených", "otevřený")) shouldBe base(form("Otevřená", "otevřený"))
            base(form("čerpacích", "čerpací"), form("stanic", "stanice", "", "")) shouldBe
                base(form("čerpací", "čerpací"), form("stanice", "stanice", "", ""))
        }

        "a negated word never has the base form of its opposite, whether the analyser says so or the word does" {
            val delivered = base(form("doručená", "doručený"))
            base(form("nedoručených", "doručený", "Neg")) shouldNotBe delivered
            base(form("nedoručených", "doručený", "")) shouldNotBe delivered
            base(form("nedoručených", "doručený", "Neg")) shouldBe base(form("nedoručená", "nedoručený", "Neg"))
            base(form("nenemocných", "nemocný", "Neg")) shouldNotBe base(form("nemocní", "nemocný"))
        }

        "a comparative and a superlative are words of their own" {
            val active = base(form("aktivní", "aktivní"))
            base(form("aktivnějších", "aktivní", "Pos", "Cmp")) shouldNotBe active
            base(form("nejaktivnější", "aktivní", "Pos", "Sup")) shouldNotBe active
            base(form("nejaktivnější", "aktivní", "Pos", "")) shouldNotBe active
        }

        "the number and the order of the words count, punctuation alone does not" {
            val a = form("a", "a")
            val b = form("b", "b")
            base(a, b) shouldNotBe base(b, a)
            base(a, b) shouldNotBe base(a)
            base(a, form("/", "/", "", ""), b) shouldBe base(a, b)
            base(form("e-shopu", "e - shop", "", "")) shouldBe base(form("E-shop", "e - shop", "", ""))
        }

        // The words below are as MorphoDiTa reads them: every token's lemma, and the token that is not plain for the word.
        fun noun(
            word: String,
            lemma: String = word,
        ) = form(word, lemma, "", "")

        "a negation behind a bracket counts" {
            val unpaid = base(noun("Faktura", "faktura"), form("(nezaplacená)", "( zaplacený )", "Neg"))
            unpaid shouldNotBe base(noun("faktur", "faktura"), form("zaplacených", "zaplacený"))
            unpaid shouldBe base(noun("faktur", "faktura"), form("nezaplacených", "zaplacený", "Neg"))
            base(noun("Plán", "plán"), noun("(rozpočet)", "( rozpočet )")) shouldBe
                base(noun("plánu", "plán"), noun("rozpočtu,", "rozpočet ,"))
        }

        "a word of several parts is compared only when every part is plain" {
            val both = base(form("zaplaceno/doručeno", "zaplatit / doručit"))
            both shouldNotBe null
            listOf(
                form("Zaplaceno/nedoručeno", "zaplatit / doručit", "Neg"),
                form("Nezaplaceno/doručeno", "zaplatit / doručit", "Neg"),
                // …and when the analyser has lost it on the way
                form("Zaplaceno/nedoručeno", "zaplatit / doručit"),
                form("Nezaplaceno/doručeno", "zaplatit / doručit"),
                form("Finančně-nezávislý", "finančně - závislý"),
                form("Menší/velká", "malý / velký", "Pos", "Cmp"),
                form("nejaktivnější/nová", "aktivní / nový"),
                form("ne-člen", "ne - člen"),
                form("zaplaceno/doručeno", "zaplaceno/doručit x"),
            ).forEach { base(it) shouldBe null }
            base(form("e-mailových", "e - mailový")) shouldBe base(form("E-mailová", "e - mailový"))
        }

        "a word with a digit, and a sign that says something, are compared as they are written" {
            base(noun("7,5")) shouldNotBe base(noun("75"))
            base(noun("7,5")) shouldBe base(noun("7,5"))
            base(noun("-5")) shouldNotBe base(noun("5"))
            base(noun("<30", "< 30")) shouldNotBe base(noun(">30", "> 30"))
            base(noun("<"), noun("30")) shouldNotBe base(noun(">"), noun("30"))
            base(noun("5"), noun("%")) shouldNotBe base(noun("5"))
            base(noun("A+", "A +")) shouldNotBe base(noun("A", "a"))
            base(noun("A+", "A +")) shouldNotBe base(noun("A-", "A -"))
            base(noun("A+", "A +")) shouldBe base(noun("A+", "A +"))
        }

        "a dash or a slash of its own is dropped between two words, and nowhere else" {
            val a = noun("a")
            val b = noun("b")
            base(a, noun("–"), b) shouldBe base(a, b)
            base(a, noun("-"), noun("5")) shouldBe null
            base(noun("5"), noun("/"), noun("3")) shouldBe null
            base(a, noun("-")) shouldBe null
            base(noun("-"), a) shouldBe null
        }

        "a word without a lemma leaves the whole phrase without a base form" {
            base(form("čerpacích", "čerpací"), form("stanic", "")) shouldBe null
            base() shouldBe null
        }
    })
