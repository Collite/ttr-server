// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.v1.PlanStatus

/**
 * C-11's affected set over the PX pack: the families a bump re-runs (the planner's dependency rule,
 * producer selectors honoured) and the documents whose current plans hold them.
 */
class AffectedSetsSpec :
    StringSpec({
        "bump chunk-recursive: [chunk-recursive, embed-chunks] — embed selects it; chunk-sentence does not follow" {
            val h = Harness()
            val sets = AffectedSets(h.pack, h.planner)
            sets.familiesTransitive("chunk-recursive") shouldBe listOf("chunk-recursive", "embed-chunks")
            sets.familiesTransitive("chunk-recursive") shouldNotContain "chunk-sentence"
        }

        "bump lemmatize: [lemmatize] only — content_lemmas is a column, no consumer declares it" {
            val h = Harness()
            AffectedSets(h.pack, h.planner).familiesTransitive("lemmatize") shouldBe listOf("lemmatize")
        }

        "a mentor only follows; cz-mentions reaches compile and the embed of its pages" {
            val h = Harness()
            val sets = AffectedSets(h.pack, h.planner)
            sets.familiesTransitive("llm-mentions") shouldBe listOf("llm-mentions")
            val fromMentions = sets.familiesTransitive("cz-mentions")
            fromMentions.first() shouldBe "cz-mentions"
            fromMentions shouldContainExactlyInAnyOrder
                listOf(
                    "cz-mentions",
                    "link-mentions",
                    "normalize-review",
                    "review-extract",
                    "consolidate-review",
                    "records-review",
                    "compile",
                    "embed-chunks", // what: [chunks, pages] — it reads compile's pages
                )
        }

        "the documents: the newest version of each whose current plan holds a step of the change" {
            val h = Harness()
            Reprocessing.sheets(h)
            val review = h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.plan(review.planId).status shouldBe PlanStatus.PLAN_COMPLETE
            val sets = AffectedSets(h.pack, h.planner)
            h.state
                .tx { sets.documents(this, sets.familiesTransitive("chunk-recursive")) }
                .map { it.document.documentId } shouldBe
                listOf("reviews:HL-1001:2026-09", "sheet:HL-1001:en", "sheet:HL-2040:cs")
            h.state
                .tx { sets.documents(this, sets.familiesTransitive("normalize-review")) }
                .map { it.document.documentId } shouldBe listOf("reviews:HL-1001:2026-09")
            // a scope narrows it
            h.state
                .tx {
                    sets.documents(
                        this,
                        sets.familiesTransitive("chunk-recursive"),
                        ReprocessScope(feed = "mini-rag"),
                    )
                }.map { it.document.documentId } shouldBe listOf("sheet:HL-1001:en", "sheet:HL-2040:cs")
        }

        "a newer version replaces the older one in the set" {
            val h = Harness()
            Reprocessing.sheets(h)
            h.register(
                Registrations.of("sheet-001.en") {
                    document = document.toBuilder().setVersion("2").build()
                    content =
                        com.google.protobuf.ByteString
                            .copyFromUtf8("<html><body><h1>v2</h1><p>Two.</p></body></html>")
                },
            )
            h.runToEnd()
            val sets = AffectedSets(h.pack, h.planner)
            h.state
                .tx { sets.documents(this, listOf("chunk-recursive", "embed-chunks")) }
                .map { it.document.documentId to it.document.version } shouldBe
                listOf("sheet:HL-1001:en" to "2", "sheet:HL-2040:cs" to "1")
        }

        "a subject-level family follows: every member of an affected subject is affected, whatever the scope" {
            val h = Harness()
            val first = h.register(Registrations.of("review-001.en"))
            val second =
                h.register(
                    Registrations.of("review-001.en") {
                        document = document.toBuilder().setDocumentId("reviews:HL-1001:2026-10").build()
                    },
                )
            h.runToEnd()
            listOf(first, second).forEach { h.plan(it.planId).status shouldBe PlanStatus.PLAN_COMPLETE }
            val sets = AffectedSets(h.pack, h.planner)
            val docs =
                h.state.tx {
                    sets.documents(
                        this,
                        sets.familiesTransitive("consolidate-review"),
                        ReprocessScope(documentIds = setOf("reviews:HL-1001:2026-09")),
                    )
                }
            docs.map { it.document.documentId } shouldBe listOf("reviews:HL-1001:2026-09", "reviews:HL-1001:2026-10")
            // the subject's steps count once: on its first member
            docs.flatMap { d -> d.steps.map { it.family } } shouldContainExactlyInAnyOrder
                listOf("consolidate-review", "records-review")
        }
    })
