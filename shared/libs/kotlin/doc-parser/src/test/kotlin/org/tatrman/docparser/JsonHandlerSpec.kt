// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docparser

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** Checks JSON sections and raw code-point offsets, including escapes and surrogate pairs. */
class JsonHandlerSpec :
    StringSpec({
        "an array is one section per element: the text fields joined, the title field the title" {
            val s = parseJsonSections("""[{"body":"b1","title":"t1","x":1},{"title":"t2"},{"body":"only"}]""")
            s.map { it.title } shouldBe listOf("t1", "t2", null)
            s.map { it.text } shouldBe listOf("t1\n\nb1", "t2", "only")
        }

        "an object is one section; text_fields and title_field are the manifest's" {
            val s =
                parseJsonSections(
                    """{"headline":"H","summary":"S","text":"T"}""",
                    listOf("summary", "text"),
                    "headline",
                )
            s.single().title shouldBe "H"
            s.single().text shouldBe "S\n\nT"
        }

        "every code point maps to its raw code point; an escape maps to its backslash" {
            val raw = "{\"title\":\"a\\\"b\",\"body\":\"é\\u00e9😤\\ud83d\\ude24\"}"
            val s = parseJsonSections(raw).single()
            s.text shouldBe "a\"b\n\néé😤😤"
            val cps = raw.codePoints().toArray()
            val text = s.text.codePoints().toArray()
            for (i in text.indices) {
                val at = s.rawOffsets[i]
                if (at < 0) continue
                if (cps[at] == '\\'.code) continue // an escape: its first raw code point
                cps[at] shouldBe text[i]
            }
            s.rawOffsets.count { it == -1 } shouldBe 2 // the "\n\n" between the fields
            // the surrogate-pair escape is one code point mapping to the first "\u"
            String(cps, s.rawOffsets.last(), 6) shouldBe "\\ud83d"
        }

        "not JSON, or not objects, is refused" {
            shouldThrow<JsonShapeException> { parseJsonSections("""[{"title": "x"}""") }
            shouldThrow<JsonShapeException> { parseJsonSections("""["a", "b"]""") }
            shouldThrow<JsonShapeException> { parseJsonSections("42") }
            shouldThrow<JsonShapeException> { parseJsonSections("""{"title": "x"} trailing""") }
        }
    })
