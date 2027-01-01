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

        "a word without a lemma leaves the whole phrase without a base form" {
            base(form("čerpacích", "čerpací"), form("stanic", "")) shouldBe null
            base() shouldBe null
        }
    })
