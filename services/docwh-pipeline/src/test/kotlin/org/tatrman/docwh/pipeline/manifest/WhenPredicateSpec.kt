// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The `when:` grammar. The shared table `when-cases.json` (40 cases) is
 * the agreement with docproc's Python parser: every case runs here as it runs there.
 */
class WhenPredicateSpec :
    StringSpec({
        fun ann(
            type: String,
            payload: String,
        ) = PredicateAnnotation(type, Json.parseToJsonElement(payload).jsonObject)

        val cases =
            Json
                .parseToJsonElement(
                    TestPack.fixtures
                        .resolve("when-cases.json")
                        .toFile()
                        .readText(),
                ).jsonArray

        "the shared table has its 40 cases" {
            cases shouldHaveSize 40
        }

        "every case of when-cases.json answers as docproc's parser does" {
            for (c in cases.map { it.jsonObject }) {
                val expr = c.getValue("expr").jsonPrimitive.content
                val annotations =
                    c.getValue("annotations").jsonArray.map {
                        val a = it.jsonObject
                        PredicateAnnotation(
                            a.getValue("type").jsonPrimitive.content,
                            a.getValue("payload") as JsonObject,
                        )
                    }
                withClue("'$expr'") {
                    val error = c["error"]?.jsonPrimitive?.content
                    if (error != null) {
                        shouldThrow<PredicateSyntaxException> { WhenPredicate.parse(expr) }.code shouldBe error
                    } else {
                        WhenPredicate.parse(expr).evaluate(annotations) shouldBe
                            c.getValue("expected").jsonPrimitive.booleanOrNull
                    }
                }
            }
        }

        "the predicate shapes: a kind list, a field and a negated exists, a model key" {
            val review =
                listOf(
                    ann("SectionKind", """{"kind":"review_body"}"""),
                    ann("Mention", """{"kind":"product","surface":"x"}"""),
                )
            WhenPredicate.parse("SectionKind.kind in [review_body]").evaluate(review) shouldBe true
            WhenPredicate.parse("Mention.kind = \"product\" and not exists(Verdict)").evaluate(review) shouldBe true
            WhenPredicate
                .parse("Mention.kind = \"product\" and not exists(Verdict)")
                .evaluate(review + ann("Verdict", """{"rule":"r","ok":false,"message":"m"}""")) shouldBe false
            WhenPredicate.parse("exists(Statement[review])").evaluate(listOf(ann("Statement[review]", "{}"))) shouldBe
                true
            WhenPredicate.parse("exists(Statement[review])").evaluate(review) shouldBe false
        }

        "and binds tighter than or; parentheses and not override it" {
            val one = listOf(ann("A", "{}"))
            WhenPredicate.parse("exists(B) and exists(C) or exists(A)").evaluate(one) shouldBe true
            WhenPredicate.parse("exists(B) and (exists(C) or exists(A))").evaluate(one) shouldBe false
            WhenPredicate.parse("not exists(B) and exists(A)").evaluate(one) shouldBe true
            WhenPredicate.parse("not (exists(B) or exists(A))").evaluate(one) shouldBe false
        }

        "literals are JSON-typed: int and float compare exactly, a boolean is no number, strings by code point" {
            val a = listOf(ann("T", """{"n":2,"f":2.0,"b":true,"s":"\uD83D\uDE42","z":null}"""))
            WhenPredicate.parse("T.n = 2.0").evaluate(a) shouldBe true
            WhenPredicate.parse("T.f = 2").evaluate(a) shouldBe true
            WhenPredicate.parse("T.n < 2.5").evaluate(a) shouldBe true
            WhenPredicate.parse("T.b = 1").evaluate(a) shouldBe false
            WhenPredicate.parse("T.b = true").evaluate(a) shouldBe true
            WhenPredicate.parse("T.z = null").evaluate(a) shouldBe true
            WhenPredicate.parse("T.missing != 1").evaluate(a) shouldBe false
            // U+1F642 is a surrogate pair: a UTF-16 compare would put it before U+FF01.
            WhenPredicate.parse("T.s > \"\\uFF01\"").evaluate(a) shouldBe true
            WhenPredicate.parse("T.s = 'x\\'y'").evaluate(listOf(ann("T", """{"s":"x'y"}"""))) shouldBe true
        }

        "a parse error names its position and what was expected" {
            val e = shouldThrow<PredicateSyntaxException> { WhenPredicate.parse("exists(Mention") }
            e.position shouldBe 14
            e.expected shouldBe ")"
            shouldThrow<PredicateSyntaxException> { WhenPredicate.parse("SectionKind.kind in [a") }.expected shouldBe
                "]"
            shouldThrow<PredicateSyntaxException> { WhenPredicate.parse("Section ~ x") }.position shouldBe 7
        }

        "referencedNames lists what the planner waits for, as written" {
            WhenPredicate
                .parse("exists(Import.review) and SectionKind.kind in [a] or Mention[item].surface = x")
                .referencedNames shouldContainExactly
                listOf("Import.review", "SectionKind.kind", "Mention[item].surface")
            WhenPredicate.parse("").referencedNames shouldBe emptyList()
            WhenPredicate.parse("   ").evaluate(emptyList()) shouldBe true
        }
    })
