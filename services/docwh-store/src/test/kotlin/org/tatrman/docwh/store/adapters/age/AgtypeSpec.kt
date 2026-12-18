// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.age

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.math.BigDecimal

/**
 * The agtype text reader on the literal forms AGE 1.8.0 (PG18)
 * actually emitted over psql/JDBC during the spike (vertex, edge, path, numeric,
 * floats, string escapes incl. an emoji, null), and the parameter writer.
 */
class AgtypeSpec :
    StringSpec({
        "a vertex" {
            val v = Agtype.parse("""{"id": 844424930131969, "label": "Source", "properties": {"id": 1}}::vertex""")
            v shouldBe AgtypeValue.Vertex(844424930131969, "Source", mapOf("id" to AgtypeValue.Integer(1)))
        }

        "an edge with mixed property types" {
            val e =
                Agtype.parse(
                    """{"id": 1970324836974593, "label": "MENTIONS", "end_id": 1688849860263937, """ +
                        """"start_id": 1125899906842625, "properties": {"producer": "cz-mentions", "span_end": 9, """ +
                        """"confidence": 0.91, "span_start": 3, "annotation_id": 5}}::edge""",
                )
            e.shouldBeInstanceOf<AgtypeValue.Edge>()
            e.label shouldBe "MENTIONS"
            e.startId shouldBe 1125899906842625
            e.endId shouldBe 1688849860263937
            e.properties["confidence"]!!.scalar() shouldBe 0.91
            e.properties["span_start"]!!.scalar() shouldBe 3L
            e.properties["producer"]!!.scalar() shouldBe "cz-mentions"
        }

        "a path alternates vertex, edge, vertex" {
            val p =
                Agtype.parse(
                    """[{"id": 1, "label": "Concept", "properties": {"qname": "cn.BlockedOrder"}}::vertex, """ +
                        """{"id": 2, "label": "MENTIONS", "end_id": 1, "start_id": 3, "properties": {}}::edge, """ +
                        """{"id": 3, "label": "Unit", "properties": {"id": 10}}::vertex]::path""",
                )
            p.shouldBeInstanceOf<AgtypeValue.Path>()
            p.elements.map { it::class.simpleName } shouldBe listOf("Vertex", "Edge", "Vertex")
            (p.elements[0] as AgtypeValue.Vertex).properties["qname"]!!.scalar() shouldBe "cn.BlockedOrder"
        }

        "scalars: integer, float, exponent, numeric, booleans, null" {
            Agtype.parse("2") shouldBe AgtypeValue.Integer(2)
            Agtype.parse("1.5") shouldBe AgtypeValue.Float(1.5)
            Agtype.parse("1e+300") shouldBe AgtypeValue.Float(1e300)
            Agtype.parse("-0.25") shouldBe AgtypeValue.Float(-0.25)
            Agtype.parse("3::numeric") shouldBe AgtypeValue.Numeric(BigDecimal(3))
            Agtype.parse("12.50::numeric") shouldBe AgtypeValue.Numeric(BigDecimal("12.5"))
            Agtype.parse("true") shouldBe AgtypeValue.Bool(true)
            Agtype.parse("null") shouldBe AgtypeValue.Null
            Agtype.parseOrNull(null) shouldBe AgtypeValue.Null // an SQL NULL column = Cypher null
            (Agtype.parse("NaN") as AgtypeValue.Float).value.isNaN() shouldBe true
            Agtype.parse("-Infinity") shouldBe AgtypeValue.Float(Double.NEGATIVE_INFINITY)
            Agtype.parse("99999999999999999999") shouldBe AgtypeValue.Numeric(BigDecimal("99999999999999999999"))
        }

        "strings with escapes and non-BMP characters" {
            Agtype.parse(""""a \"q\" \\ é 😀"""") shouldBe AgtypeValue.Str("a \"q\" \\ é 😀")
            Agtype.parse(""""tab\there\nnl é"""") shouldBe AgtypeValue.Str("tab\there\nnl é")
        }

        "lists and maps" {
            Agtype.parse("""[1, "x"]""") shouldBe
                AgtypeValue.AList(listOf(AgtypeValue.Integer(1), AgtypeValue.Str("x")))
            Agtype.parse("""{"k": 1, "nested": {"z": []}}""") shouldBe
                AgtypeValue.AMap(
                    mapOf(
                        "k" to AgtypeValue.Integer(1),
                        "nested" to AgtypeValue.AMap(mapOf("z" to AgtypeValue.AList(emptyList()))),
                    ),
                )
        }

        "malformed input is refused with the position" {
            shouldThrow<AgtypeParseException> { Agtype.parse("""{"id": 1""") }
            shouldThrow<AgtypeParseException> { Agtype.parse("""{"id": 1}::table""") }
            shouldThrow<AgtypeParseException> { Agtype.parse("1 2") }
        }

        "parameter literals round-trip through the reader" {
            val params =
                mapOf(
                    "id" to 10L,
                    "q" to "cn.\"Quoted\" \\ Ž 😀\n",
                    "w" to 0.5,
                    "ids" to listOf(1L, 2L),
                    "labels" to mapOf("cs" to "zablokovaná objednávka"),
                    "none" to null,
                    "ok" to true,
                )
            val lit = Agtype.literal(params)
            val back = Agtype.parse(lit) as AgtypeValue.AMap
            back.entries["id"]!!.scalar() shouldBe 10L
            back.entries["q"]!!.scalar() shouldBe "cn.\"Quoted\" \\ Ž 😀\n"
            back.entries["w"]!!.scalar() shouldBe 0.5
            back.entries["none"] shouldBe AgtypeValue.Null
            (back.entries["labels"] as AgtypeValue.AMap).entries["cs"]!!.scalar() shouldBe "zablokovaná objednávka"
            shouldThrow<IllegalArgumentException> { Agtype.literal(mapOf("x" to Double.NaN)) }
        }
    })
