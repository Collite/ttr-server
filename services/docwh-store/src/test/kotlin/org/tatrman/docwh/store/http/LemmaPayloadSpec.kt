// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import com.google.protobuf.util.JsonFormat
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import org.tatrman.docwh.store.v1.LoadLemmasRequest
import org.tatrman.dx.protocol.DxReadJson

class LemmaPayloadSpec :
    FunSpec({
        test("the old request and an unknown future alignment shape both leave the raw payload intact") {
            val legacy = read("""{"unitId":17,"contentLemmas":"ventilátor 4,2 .","lang":"cs","lemmatizer":"nlp:v1"}""")
            legacy.contentLemmas shouldBe "ventilátor 4,2 ."
            legacy.wordLemmaAlignment shouldBe null
            read(
                """{"unitId":17,"contentLemmas":"ventilátor 4,2 .","lang":"cs","lemmatizer":"nlp:v1","wordLemmaAlignment":{"version":2,"slots":"a future format"}}""",
            ) shouldBe legacy
        }

        test("REST and proto accept v1 known and unknown slots including an omitted zero start") {
            val body =
                """{"runId":"r","lemmas":[{"unitId":17,"contentLemmas":"ventilátor 4,2 .","wordLemmaAlignment":{"version":1,"contentHash":"sha256:fixture","slots":[{"end":11,"lemma":"ventilátor"},{"start":12,"end":13},{"start":14,"end":15,"lemma":null}]}}]}"""
            val expected = listOf(WordLemmaSlot(0, 11, "ventilátor"), WordLemmaSlot(12, 13), WordLemmaSlot(14, 15))
            DxReadJson
                .decodeFromString(
                    LoadLemmasRequestDto.serializer(),
                    body,
                ).lemmas
                .single()
                .toInput()
                .wordLemmaAlignment shouldBe
                WordLemmaAlignment(1, "sha256:fixture", expected)
            val proto = LoadLemmasRequest.newBuilder()
            JsonFormat.parser().merge(body, proto)
            val slots = proto.getLemmas(0).wordLemmaAlignment.slotsList
            slots.map { WordLemmaSlot(it.start, it.end, it.lemma.takeIf { _ -> it.hasLemma() }) } shouldBe expected
        }

        test("a present alignment with no words is distinguishable from an absent alignment") {
            read("""{"unitId":17,"wordLemmaAlignment":{"version":1,"contentHash":"sha256:fixture"}}""")
                .wordLemmaAlignment shouldBe WordLemmaAlignment(1, "sha256:fixture")
        }
    })

private fun read(body: String) = DxReadJson.decodeFromString(LemmaDto.serializer(), body).toInput()
