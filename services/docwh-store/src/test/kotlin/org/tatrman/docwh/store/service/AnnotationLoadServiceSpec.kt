// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.corpus.AnnotationTier
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.insertSections
import org.tatrman.dx.protocol.RunVisibility
import java.io.File

/**
 * The checks of `LoadApi.annotations` before anything is written: the type is in the registry, the payload fits its schema (the JSON pointer named), each span lies in its
 * unit's code points, lineage exists, the run is named. A refused batch writes nothing — not even its run.
 */
class AnnotationLoadServiceSpec :
    FunSpec({
        // unit.json's text: 80 code points, an emoji first (two UTF-16 units)
        val unitText = "🙂 Recenze: Sluchátka Voltaic jsou skvělá, jen objednávka byla týden pozastavená."

        fun corpus(): Pair<TestCorpus, UnitRecord> {
            val c = TestCorpus()
            val s = c.relational.insertSource(NewSource(title = "Recenze"))
            val units =
                c.relational.insertUnits(
                    s.id,
                    listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, ""), NewUnit(-2, -1, 1, UnitKind.SECTION, unitText)),
                )
            return c to units[1]
        }

        fun mention(
            u: UnitRecord,
            payload: String = """{"surface":"pozastavená"}""",
            spans: List<SpanRecord> = listOf(SpanRecord(u.id, 68, 79)),
        ) = AnnotationInput(NewAnnotation(u.id, spans, "Mention", payload, "cz-mentions"))

        fun refused(block: () -> Unit): LoadRefusedException = shouldThrow<LoadRefusedException> { block() }

        test("a valid Mention loads; its span slices its surface by code points") {
            val (c, u) = corpus()
            val r = c.annotationLoad.load("step-1/1", RunVisibility.CANDIDATE, listOf(mention(u)))
            r.ids.size shouldBe 1
            r.mentionsLinked shouldBe 0
            val a = c.annotations.get(r.ids.single()).shouldNotBeNull()
            val s = a.spans.single()
            unitText.substring(unitText.offsetByCodePoints(0, s.start), unitText.offsetByCodePoints(0, s.end)) shouldBe
                "pozastavená"
        }

        test("the shared loadAnnotations fixture loads against unit.json's text") {
            val (c, u) = corpus()
            val fixture =
                Json.parseToJsonElement(
                    File(requireNotNull(System.getProperty("dx.fixtures")), "loadAnnotations.json").readText(),
                )
            val annotations =
                fixture.jsonObject.getValue("request").jsonObject.getValue("annotations").jsonArray.map {
                    // the fixture's unit 101 is this corpus's section
                    val text = it.toString().replace("\"unitId\":101", "\"unitId\":${u.id}")
                    org.tatrman.dx.protocol.DxReadJson
                        .decodeFromString(
                            org.tatrman.docwh.store.http.AnnotationDto
                                .serializer(),
                            text,
                        )
                }
            val inputs =
                annotations.map {
                    AnnotationInput(
                        NewAnnotation(
                            it.unitId,
                            it.spans.map { s ->
                                SpanRecord(s.unitId, s.start, s.end)
                            },
                            it.type,
                            it.payloadJson,
                            it.producer,
                            it.producerVersion,
                            confidence = it.confidence,
                        ),
                        it.runId,
                    )
                }
            c.annotationLoad
                .load("step-1/1", RunVisibility.CANDIDATE, inputs)
                .ids.size shouldBe 3
        }

        test("a payload its schema refuses → 422 annotation/schema naming the JSON pointer") {
            val (c, u) = corpus()
            val e =
                refused {
                    c.annotationLoad.load(
                        "r",
                        RunVisibility.ACTIVE,
                        listOf(mention(u, payload = """{"surface":5}""")),
                    )
                }
            e.status shouldBe 422
            e.slug shouldBe "annotation/schema"
            e.detail shouldContain "/surface"
            val missing =
                refused {
                    c.annotationLoad.load(
                        "r",
                        RunVisibility.ACTIVE,
                        listOf(mention(u, payload = """{"lemma":"x"}""")),
                    )
                }
            missing.slug shouldBe "annotation/schema"
            missing.detail shouldContain "surface"
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.ACTIVE,
                    listOf(mention(u, payload = "not json")),
                )
            }.slug shouldBe
                "annotation/schema"
        }

        test("an unknown type → 422 annotation/unknown-type") {
            val (c, u) = corpus()
            val e =
                refused {
                    c.annotationLoad.load(
                        "r",
                        RunVisibility.ACTIVE,
                        listOf(AnnotationInput(NewAnnotation(u.id, emptyList(), "Mood", "{}", "p"))),
                    )
                }
            e.status shouldBe 422
            e.slug shouldBe "annotation/unknown-type"
        }

        test("a span outside the unit's code points → 422 annotation/span") {
            val (c, u) = corpus()
            // 81 > 80 code points (but < 81 UTF-16 units + 1: the UTF-16 length is 81)
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.ACTIVE,
                    listOf(mention(u, spans = listOf(SpanRecord(u.id, 70, 81)))),
                )
            }.slug shouldBe
                "annotation/span"
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.ACTIVE,
                    listOf(mention(u, spans = listOf(SpanRecord(u.id, 5, 5)))),
                )
            }.slug shouldBe
                "annotation/span"
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.ACTIVE,
                    listOf(mention(u, spans = listOf(SpanRecord(u.id, -1, 3)))),
                )
            }.slug shouldBe
                "annotation/span"
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.ACTIVE,
                    listOf(mention(u, spans = listOf(SpanRecord(999_999, 0, 3)))),
                )
            }.slug shouldBe
                "annotation/span"
            // the last code point is reachable
            c.annotationLoad
                .load(
                    "ok",
                    RunVisibility.ACTIVE,
                    listOf(mention(u, payload = """{"surface":"."}""", spans = listOf(SpanRecord(u.id, 79, 80)))),
                ).ids.size shouldBe
                1
        }

        test("derived_from naming a missing annotation → 422 annotation/lineage") {
            val (c, u) = corpus()
            val bad = mention(u).let { it.copy(annotation = it.annotation.copy(derivedFrom = listOf(424_242))) }
            refused { c.annotationLoad.load("r", RunVisibility.ACTIVE, listOf(bad)) }.slug shouldBe "annotation/lineage"
        }

        test("an empty runId or no visibility → 400; a mismatched runId or a missing unit → 422") {
            val (c, u) = corpus()
            refused { c.annotationLoad.load("", RunVisibility.ACTIVE, listOf(mention(u))) }.status shouldBe 400
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.RUN_VISIBILITY_UNSPECIFIED,
                    listOf(mention(u)),
                )
            }.status shouldBe
                400
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.ACTIVE,
                    listOf(mention(u).copy(runId = "other")),
                )
            }.slug shouldBe
                "annotation/run"
            refused {
                c.annotationLoad.load(
                    "r",
                    RunVisibility.ACTIVE,
                    listOf(
                        AnnotationInput(
                            NewAnnotation(
                                999_999,
                                emptyList(),
                                "Verdict",
                                """{"rule":"r","ok":true,"message":"m"}""",
                                "p",
                            ),
                        ),
                    ),
                )
            }.slug shouldBe "unit/not-found"
        }

        test("a refused batch writes nothing, not even its run") {
            val (c, u) = corpus()
            refused { c.annotationLoad.load("r", RunVisibility.ACTIVE, listOf(mention(u), mention(u, payload = "{}"))) }
            c.annotations
                .list(
                    AnnotationFilter(allowedSourceIds = null, activeOnly = false),
                    null,
                    10,
                ).annotations
                .shouldBeEmpty()
            c.annotations.runState("r").shouldBeNull()
        }

        test("Import.<name> validates against Import and is stored under its own key") {
            val (c, u) = corpus()
            val facts =
                """{"createdAt":"2026-09-14T08:12:00Z","rating":2,"recorded":true,"reviewId":"R-1",""" +
                    """"source":"json-reviews"}"""
            val id =
                c.annotationLoad
                    .load(
                        "imp",
                        RunVisibility.ACTIVE,
                        listOf(
                            AnnotationInput(
                                NewAnnotation(u.id, emptyList(), "Import.review", facts, "import:json-reviews@1"),
                            ),
                        ),
                    ).ids
                    .single()
            c.annotations.get(id)!!.type shouldBe "Import.review"
            c.annotations.type("Import.review")!!.schemaJson shouldBe c.annotations.type("Import")!!.schemaJson
            refused {
                c.annotationLoad.load(
                    "imp2",
                    RunVisibility.ACTIVE,
                    listOf(
                        AnnotationInput(
                            NewAnnotation(u.id, emptyList(), "Import.review", """{"recorded":true}""", "import:x"),
                        ),
                    ),
                )
            }.slug shouldBe "annotation/schema"
        }

        test("a second load of the same run is a no-op returning its ids") {
            val (c, u) = corpus()
            val first = c.annotationLoad.load("step-1/1", RunVisibility.CANDIDATE, listOf(mention(u)))
            c.annotationLoad.load("step-1/1", RunVisibility.CANDIDATE, listOf(mention(u), mention(u))).ids shouldBe
                first.ids
        }

        test(
            "the registry: a structural type may not feed records, a schema must compile; a pack's model type validates its statements",
        ) {
            val (c, u) = corpus()

            fun type(
                key: String,
                tier: AnnotationTier,
                schema: String,
                feeds: Boolean,
            ) = AnnotationTypeRecord(key, tier, schema, "section", feeds, "")
            refused {
                c.annotationLoad.upsertTypes("pack-1", listOf(type("Mood", AnnotationTier.STRUCTURAL, "{}", true)))
            }.slug shouldBe
                "annotation/registry"
            refused {
                c.annotationLoad.upsertTypes(
                    "pack-1",
                    listOf(type("Mood", AnnotationTier.STRUCTURAL, "not json", false)),
                )
            }.slug shouldBe
                "annotation/registry"
            refused {
                c.annotationLoad.upsertTypes("pack-1", listOf(type("Mood", AnnotationTier.STRUCTURAL, "[1]", false)))
            }.slug shouldBe
                "annotation/registry"
            c.annotations.type("Mood").shouldBeNull() // a refused registry writes nothing
            refused {
                c.annotationLoad.upsertTypes("", listOf(type("Mood", AnnotationTier.STRUCTURAL, "{}", false)))
            }.status shouldBe
                400

            // hartland-mini's rendered Statement[review] and the golden statement st0
            val pack = File(requireNotNull(System.getProperty("dx.pack.dir")))
            val schema = File(pack, "types/generated/Statement.review.schema.json").readText()
            c.annotationLoad.upsertTypes(
                "hartland-mini-1",
                listOf(type("Statement[review]", AnnotationTier.MODEL, schema, false)),
            )
            c.annotations.type("Statement[review]")!!.version shouldBe "hartland-mini-1"
            val golden =
                Json
                    .parseToJsonElement(
                        File(pack, "golden/mini-gold-v1/review-001.en.json.expected.json").readText(),
                    ).jsonObject
            val st0 =
                golden
                    .getValue("statements")
                    .jsonArray
                    .first()
                    .jsonObject
                    .getValue("payload")
                    .toString()
            val section =
                c.relational.insertUnits(
                    u.sourceId,
                    listOf(
                        NewUnit(-1, null, 0, UnitKind.DOCUMENT, ""),
                        NewUnit(-2, -1, 0, UnitKind.SECTION, "x".repeat(400)),
                    ),
                )[1]
            val spans = listOf(SpanRecord(section.id, 0, 30))
            c.annotationLoad
                .load(
                    "st",
                    RunVisibility.ACTIVE,
                    listOf(
                        AnnotationInput(NewAnnotation(section.id, spans, "Statement[review]", st0, "review-extract")),
                    ),
                ).ids.size shouldBe
                1
            // and one its schema refuses
            refused {
                c.annotationLoad.load(
                    "st2",
                    RunVisibility.ACTIVE,
                    listOf(
                        AnnotationInput(
                            NewAnnotation(
                                section.id,
                                spans,
                                "Statement[review]",
                                """{"verbatim":"x"}""",
                                "review-extract",
                            ),
                        ),
                    ),
                )
            }.slug shouldBe "annotation/schema"
        }

        test("the engine registry is upserted as engine-1, idempotently") {
            val c = TestCorpus()
            c.annotationLoad.upsertEngineTypes()
            c.annotationLoad.upsertEngineTypes()
            c.annotations
                .types()
                .map {
                    it.key
                }.toSet()
                .containsAll(setOf("Chunk", "Mention", "Import", "SectionKind", "UnitDiff")) shouldBe
                true
            c.annotations.type("Chunk")!!.version shouldBe "engine-1"
        }

        // ── Run visibility transitions ──────────────────────────────────────────────────────────────────────────────────────────────

        test("F2: SUPERSEDED is terminal — promoting it again, or superseding it twice, is 422 run/supersede") {
            val (c, u) = corpus()
            c.annotationLoad.load("A", RunVisibility.ACTIVE, listOf(mention(u)))
            val b = c.annotationLoad.load("B", RunVisibility.CANDIDATE, listOf(mention(u))).ids
            c.annotationLoad.load("C", RunVisibility.CANDIDATE, listOf(mention(u)))
            c.annotationLoad.supersede("A", "B")
            refused { c.annotationLoad.supersede("B", "A") }.let {
                it.status shouldBe 422
                it.slug shouldBe "run/supersede"
                it.detail shouldContain "promote a new run"
            }
            refused { c.annotationLoad.supersede(null, "A") }.slug shouldBe "run/supersede"
            refused { c.annotationLoad.supersede("A", "C") }.slug shouldBe "run/supersede"
            // nothing moved: B is still the active set
            c.annotations.runState("A") shouldBe RunState.SUPERSEDED
            c.annotations.runState("B") shouldBe RunState.ACTIVE
            c.annotations.runState("C") shouldBe RunState.CANDIDATE
            c.annotations
                .list(AnnotationFilter(allowedSourceIds = null, unitId = u.id), null, 50)
                .annotations
                .map { it.id } shouldBe b
        }

        test("F3: a span stays in its annotation's source; a Chunk spans something, a Mention need not") {
            val (c, u) = corpus()
            val sibling = c.relational.insertSections(u.sourceId, "sibling section").single()
            val other = c.relational.insertSource(NewSource(title = "other"))
            val foreign = c.relational.insertSections(other.id, "a section of another source").single()
            val own = SpanRecord(u.id, 68, 79)
            refused {
                c.annotationLoad.load(
                    "x1",
                    RunVisibility.CANDIDATE,
                    listOf(mention(u, spans = listOf(own, SpanRecord(foreign.id, 0, 7)))),
                )
            }.let {
                it.slug shouldBe "annotation/span"
                it.detail shouldContain "span on unit ${foreign.id} is outside source ${u.sourceId}"
            }
            c.annotationLoad
                .load(
                    "x2",
                    RunVisibility.CANDIDATE,
                    listOf(mention(u, spans = listOf(own, SpanRecord(sibling.id, 0, 7)))),
                ).ids.size shouldBe 1

            fun chunk(spans: List<SpanRecord>) =
                AnnotationInput(NewAnnotation(u.id, spans, "Chunk", """{"ordinal":0,"strategy":"s"}""", "chunker"))
            refused { c.annotationLoad.load("x3", RunVisibility.CANDIDATE, listOf(chunk(emptyList()))) }.let {
                it.slug shouldBe "annotation/span"
                it.detail shouldContain "a Chunk spans its text"
            }
            c.annotationLoad
                .load("x4", RunVisibility.CANDIDATE, listOf(chunk(listOf(own))))
                .ids.size shouldBe 1
            c.annotationLoad
                .load(
                    "x5",
                    RunVisibility.CANDIDATE,
                    listOf(mention(u, spans = emptyList())),
                ).ids.size shouldBe
                1
        }

        test(
            "F5: a pack cannot redefine an engine type (Import.<name> is its to declare); an older engine leaves a newer",
        ) {
            val c = TestCorpus()

            fun pack(key: String) =
                AnnotationTypeRecord(key, AnnotationTier.MODEL, """{"type":"object"}""", "section", false, "")
            refused { c.annotationLoad.upsertTypes("pack-1", listOf(pack("Mention"))) }.let {
                it.slug shouldBe "annotation/registry"
                it.detail shouldContain "Mention is an engine type"
            }
            refused { c.annotationLoad.upsertTypes("pack-1", listOf(pack("Import"))) }.slug shouldBe
                "annotation/registry"
            refused { c.annotationLoad.upsertTypes("derived:x", listOf(pack("Review"))) }.slug shouldBe
                "annotation/registry"
            c.annotationLoad.upsertTypes("pack-1", listOf(pack("Import.erp")))
            c.annotations.type("Import.erp")!!.version shouldBe "pack-1"
            c.annotations.type("Mention")!!.version shouldBe "engine-1"

            // a newer image wrote engine-2, then this one (engine-1) boots
            val newer = c.annotations.type("Mention")!!.copy(schemaJson = """{"type":"object"}""", version = "engine-2")
            c.annotations.upsertTypes(listOf(newer))
            c.annotationLoad.upsertEngineTypes()
            c.annotations.type("Mention") shouldBe newer
        }

        test("F7: a type re-loaded at the same version with a changed schema validates against the new schema") {
            val (c, u) = corpus()

            fun review(required: String) =
                AnnotationTypeRecord(
                    "Review",
                    AnnotationTier.MODEL,
                    """{"type":"object","required":["$required"]}""",
                    "section",
                    false,
                    "",
                )

            fun input() = AnnotationInput(NewAnnotation(u.id, emptyList(), "Review", """{"a":1}""", "llm"))
            c.annotationLoad.upsertTypes("p1", listOf(review("a")))
            c.annotationLoad
                .load("r1", RunVisibility.CANDIDATE, listOf(input()))
                .ids.size shouldBe 1
            c.annotationLoad.upsertTypes("p1", listOf(review("b")))
            refused { c.annotationLoad.load("r2", RunVisibility.CANDIDATE, listOf(input())) }.slug shouldBe
                "annotation/schema"
        }

        test("F8: an undeclared Import.<name> is derived — it follows Import, and a boot refreshes it") {
            val (c, u) = corpus()
            val facts = """{"recorded":true,"source":"erp"}"""

            fun imp(run: String) =
                c.annotationLoad.load(
                    run,
                    RunVisibility.ACTIVE,
                    listOf(AnnotationInput(NewAnnotation(u.id, emptyList(), "Import.erp", facts, "import:erp@1"))),
                )
            imp("i1")
            c.annotations.type("Import.erp")!!.version shouldBe "derived:engine-1"

            // a boot refreshes a derived row from the engine's Import
            c.annotations.upsertTypes(
                listOf(c.annotations.type("Import.erp")!!.copy(schemaJson = """{"type":"object"}""")),
            )
            c.annotationLoad.upsertEngineTypes()
            c.annotations.type("Import.erp")!!.schemaJson shouldBe c.annotations.type("Import")!!.schemaJson

            // a newer engine's Import requires one more field: the next Import.erp validates against it
            val import = c.annotations.type("Import")!!
            val schema = Json.parseToJsonElement(import.schemaJson).jsonObject
            val stricter =
                JsonObject(
                    schema + ("required" to JsonArray(schema.getValue("required").jsonArray + JsonPrimitive("batch"))),
                )
            c.annotations.upsertTypes(listOf(import.copy(schemaJson = stricter.toString(), version = "engine-2")))
            refused { imp("i2") }.let {
                it.slug shouldBe "annotation/schema"
                it.detail shouldContain "batch"
            }
        }

        test(
            "F10: a payload with trailing tokens, or carrying U+0000, is 422 annotation/schema, not a 500 from the write",
        ) {
            val (c, u) = corpus()
            refused {
                c.annotationLoad.load(
                    "t1",
                    RunVisibility.CANDIDATE,
                    listOf(mention(u, payload = """{"surface":"x"} trailing""")),
                )
            }.let {
                it.slug shouldBe "annotation/schema"
                it.detail shouldContain "not JSON"
            }
            refused {
                c.annotationLoad.load(
                    "t2",
                    RunVisibility.CANDIDATE,
                    listOf(mention(u, payload = """{"surface":"x\u0000y"}""")),
                )
            }.let {
                it.slug shouldBe "annotation/schema"
                it.detail shouldContain "U+0000"
            }
            c.annotations.runState("t1").shouldBeNull()
            c.annotations.runState("t2").shouldBeNull()
        }

        test(
            "R1: what Jackson's limits, the nesting bound or jsonb's numeric range refuse is 422 annotation/schema, " +
                "not a 500; jsonb's range loads on both of its sides",
        ) {
            val (c, u) = corpus()
            c.annotationLoad.upsertTypes(
                "pack-1",
                listOf(AnnotationTypeRecord("Open", AnnotationTier.MODEL, "{}", "section", false, "")),
            )

            fun open(payload: String) =
                AnnotationInput(NewAnnotation(u.id, listOf(SpanRecord(u.id, 0, 1)), "Open", payload, "p"))

            // depth objects, the outermost counted
            fun nested(depth: Int) = """{"x":""".repeat(depth) + "1" + "}".repeat(depth)
            listOf(
                """{"x":1${"0".repeat(1000)}}""" to "not JSON", // a number token of 1001 characters
                nested(PayloadSchemas.MAX_DEPTH + 1) to "not JSON",
                nested(100_000) to "not JSON",
                """{"x":1e131072}""" to "numeric range",
                """{"x":1e-16384}""" to "numeric range",
                """{"x":1e200000}""" to "numeric range",
                """{"x":1e400000000}""" to "numeric range", // 17 bytes, 400 M digits
                """{"x":1e2147483647}""" to "numeric range", // precision − scale overflows an Int
                """{"x":1e2147483648}""" to "numeric range", // the scale is Int.MIN_VALUE
                """{"x":1e99999999999}""" to "numeric range", // BigDecimal's NumberFormatException
            ).forEachIndexed { i, (payload, detail) ->
                refused {
                    c.annotationLoad.load("r1/$i", RunVisibility.CANDIDATE, listOf(open(payload)))
                }.let {
                    it.slug shouldBe "annotation/schema"
                    it.detail shouldContain detail
                }
                c.annotations.runState("r1/$i").shouldBeNull()
            }

            val loaded =
                c.annotationLoad.load(
                    "r1/ok",
                    RunVisibility.CANDIDATE,
                    listOf(
                        open(nested(PayloadSchemas.MAX_DEPTH)),
                        open("""{"x":1e1000}"""),
                        open("""{"x":1e131071}"""),
                        open("""{"x":1e-16383}"""),
                    ),
                )
            loaded.ids.map { c.annotations.get(it)!!.payloadJson } shouldBe
                listOf(
                    nested(PayloadSchemas.MAX_DEPTH),
                    """{"x":1${"0".repeat(1000)}}""", // longer than Jackson's number limit, inside jsonb's range
                    """{"x":1${"0".repeat(131071)}}""",
                    """{"x":0.${"0".repeat(16382)}1}""",
                )
        }

        // ── MENTIONS ────────────────────────────────────────────────────────────────────────────────────
        val review = GraphNodeRef.concept("cn.Review")

        fun mentionOf(
            u: UnitRecord,
            concept: String?,
            start: Int = 68,
            confidence: Double? = null,
        ) = AnnotationInput(
            NewAnnotation(
                u.id,
                listOf(SpanRecord(u.id, start, start + 1)),
                "Mention",
                if (concept == null) """{"surface":"x"}""" else """{"concept":"$concept","surface":"x"}""",
                "cz-mentions",
                confidence = confidence,
            ),
        )

        fun mentions(c: TestCorpus) = c.graph.incoming(review, setOf(GraphEdgeKind.MENTIONS))

        test("MENTIONS: an ACTIVE load links each Mention's unit to its mirrored concept, one edge per annotation") {
            val (c, u) = corpus()
            c.mirror("cn.Review")
            val r =
                c.annotationLoad.load(
                    "m/1",
                    RunVisibility.ACTIVE,
                    listOf(
                        mentionOf(u, "cn.Review", confidence = 0.9),
                        mentionOf(u, null),
                        mentionOf(u, "cn.Review", 2),
                    ),
                )
            r.mentionsLinked shouldBe 2
            r.notices.shouldBeEmpty()
            mentions(c) shouldContainExactlyInAnyOrder
                listOf(
                    GraphEdgeRef(
                        GraphNodeRef(GraphNodeRef.UNIT, u.id),
                        review,
                        GraphEdgeKind.MENTIONS,
                        properties =
                            mapOf(
                                "annotation_id" to r.ids[0],
                                "span_unit_id" to u.id,
                                "span_start" to 68L,
                                "span_end" to 69L,
                                "confidence" to 0.9,
                                "producer" to "cz-mentions",
                            ),
                    ),
                    GraphEdgeRef(
                        GraphNodeRef(GraphNodeRef.UNIT, u.id),
                        review,
                        GraphEdgeKind.MENTIONS,
                        properties =
                            mapOf(
                                "annotation_id" to r.ids[2],
                                "span_unit_id" to u.id,
                                "span_start" to 2L,
                                "span_end" to 3L,
                                "producer" to "cz-mentions",
                            ),
                    ),
                )
            // a redelivered load re-writes nothing, edges included
            val again = c.annotationLoad.load("m/1", RunVisibility.ACTIVE, listOf(mentionOf(u, "cn.Review")))
            again.ids shouldBe r.ids
            again.mentionsLinked shouldBe 0
            mentions(c).size shouldBe 2
        }

        test("MENTIONS: the edge names the unit its span offsets index, which may be another unit") {
            val (c, section) = corpus()
            c.mirror("cn.Review")
            val root = c.relational.unitsOfSource(section.sourceId).single { it.id != section.id }
            val r =
                c.annotationLoad.load(
                    "m/f5",
                    RunVisibility.ACTIVE,
                    // a document-level Mention whose span sits on its section — the same source
                    listOf(
                        AnnotationInput(
                            NewAnnotation(
                                root.id,
                                listOf(SpanRecord(section.id, 4, 9)),
                                "Mention",
                                """{"concept":"cn.Review","surface":"x"}""",
                                "cz-mentions",
                            ),
                        ),
                    ),
                )
            mentions(c).single().let {
                it.from shouldBe GraphNodeRef(GraphNodeRef.UNIT, root.id)
                it.properties shouldBe
                    mapOf(
                        "annotation_id" to r.ids.single(),
                        "span_unit_id" to section.id,
                        "span_start" to 4L,
                        "span_end" to 9L,
                        "producer" to "cz-mentions",
                    )
            }
        }

        test(
            "MENTIONS: an unknown qname writes no edge and never a node; the load answers annotation/concept-unknown",
        ) {
            val (c, u) = corpus()
            val r =
                c.annotationLoad.load(
                    "m/2",
                    RunVisibility.ACTIVE,
                    listOf(mentionOf(u, "cn.Ghost"), mentionOf(u, "cn.Ghost", 2)),
                )
            r.ids.size shouldBe 2 // the annotations load; only the edge is withheld
            r.mentionsLinked shouldBe 0
            r.notices.map { it.code } shouldBe listOf("annotation/concept-unknown")
            r.notices.single().message shouldContain "cn.Ghost"
            r.notices.single().message shouldContain "2 Mention"
            r.notices.single().message shouldContain "linked when the mirror holds the concept"
            c.graph
                .allNodes()
                .filter { it.kind == GraphNodeRef.CONCEPT }
                .shouldBeEmpty()
        }

        test("MENTIONS: a refused batch writes no edge (the schema check comes first, in the same transaction)") {
            val (c, u) = corpus()
            c.mirror("cn.Review")
            refused {
                c.annotationLoad.load(
                    "m/3",
                    RunVisibility.ACTIVE,
                    listOf(mentionOf(u, "cn.Review"), mention(u, payload = """{"concept":"cn.Review"}""")),
                )
            }.slug shouldBe "annotation/schema"
            mentions(c).shouldBeEmpty()
            c.annotations.runState("m/3").shouldBeNull()
        }

        test("MENTIONS follow the visible set: a CANDIDATE run links when promoted, a supersede moves the edges") {
            val (c, u) = corpus()
            c.mirror("cn.Review")
            val first = c.annotationLoad.load("m/c1", RunVisibility.CANDIDATE, listOf(mentionOf(u, "cn.Review")))
            first.mentionsLinked shouldBe 0
            mentions(c).shouldBeEmpty()

            c.annotationLoad.supersede(null, "m/c1")
            mentions(c).map { it.properties["annotation_id"] } shouldBe listOf(first.ids.single())

            val second = c.annotationLoad.load("m/c2", RunVisibility.CANDIDATE, listOf(mentionOf(u, "cn.Review", 5)))
            mentions(c).map { it.properties["annotation_id"] } shouldBe listOf(first.ids.single())
            c.annotationLoad.supersede("m/c1", "m/c2")
            mentions(c).map { it.properties["annotation_id"] } shouldBe listOf(second.ids.single())
        }

        // ── in-request lineage, `derived_from_local` ───────────────────────────────────────────
        fun decision(
            u: UnitRecord,
            local: List<Int> = emptyList(),
            stored: List<Long> = emptyList(),
        ) = AnnotationInput(
            NewAnnotation(
                u.id,
                emptyList(),
                "Decision",
                """{"decider":"link-pick","score":0.9,"factors":{}}""",
                "decide",
                derivedFrom = stored,
                derivedFromLocal = local,
            ),
        )

        fun AnnotationInput.local(vararg i: Int) = copy(annotation = annotation.copy(derivedFromLocal = i.toList()))

        test("lineage (a): derived_from_local resolves to the ids this request assigns; MENTIONS as before") {
            val (c, u) = corpus()
            c.mirror("cn.Review")
            val r =
                c.annotationLoad.load(
                    "decide/1",
                    RunVisibility.ACTIVE,
                    listOf(
                        mentionOf(u, "cn.Review"),
                        decision(u, local = listOf(0)),
                        mentionOf(u, "cn.Review", 2).local(0, 1),
                    ),
                )
            r.ids.size shouldBe 3
            c.annotations
                .get(r.ids[0])!!
                .derivedFrom
                .shouldBeEmpty()
            c.annotations.get(r.ids[1])!!.derivedFrom shouldBe listOf(r.ids[0])
            c.annotations.get(r.ids[2])!!.derivedFrom shouldBe listOf(r.ids[0], r.ids[1])
            r.mentionsLinked shouldBe 2
            mentions(c).map { it.properties["annotation_id"] } shouldContainExactlyInAnyOrder listOf(r.ids[0], r.ids[2])
        }

        test("lineage (b): a forward index → 422 annotation/lineage, nothing loaded") {
            val (c, u) = corpus()
            val e =
                refused {
                    c.annotationLoad.load(
                        "decide/fwd",
                        RunVisibility.ACTIVE,
                        listOf(mention(u).local(1), decision(u)),
                    )
                }
            e.status shouldBe 422
            e.slug shouldBe "annotation/lineage"
            e.detail shouldBe
                "annotation 0 (Mention): derived_from_local 1 is not an earlier annotation of this request"
            // its own index is not earlier either
            refused {
                c.annotationLoad.load("decide/self", RunVisibility.ACTIVE, listOf(mention(u), decision(u, listOf(1))))
            }.slug shouldBe "annotation/lineage"
            c.annotations
                .list(AnnotationFilter(allowedSourceIds = null, activeOnly = false), null, 10)
                .annotations
                .shouldBeEmpty()
            c.annotations.runState("decide/fwd").shouldBeNull()
            c.annotations.runState("decide/self").shouldBeNull()
        }

        test("lineage (c): an out-of-range index → the same 422") {
            val (c, u) = corpus()
            for (i in listOf(7, -1)) {
                val e =
                    refused {
                        c.annotationLoad.load(
                            "decide/oor",
                            RunVisibility.ACTIVE,
                            listOf(mention(u), decision(u, listOf(i))),
                        )
                    }
                e.slug shouldBe "annotation/lineage"
                e.detail shouldBe
                    "annotation 1 (Decision): derived_from_local $i is not an earlier annotation of this request"
            }
            c.annotations.runState("decide/oor").shouldBeNull()
        }

        test("lineage (d): derived_from and derived_from_local on one annotation are both resolved, stored ids first") {
            val (c, u) = corpus()
            val earlier =
                c.annotationLoad
                    .load("step-1/1", RunVisibility.ACTIVE, listOf(mention(u)))
                    .ids
                    .single()
            val r =
                c.annotationLoad.load(
                    "decide/2",
                    RunVisibility.ACTIVE,
                    listOf(mention(u), decision(u, local = listOf(0), stored = listOf(earlier))),
                )
            c.annotations.get(r.ids[1])!!.derivedFrom shouldBe listOf(earlier, r.ids[0])
            // a missing stored id still refuses, local lineage or not
            refused {
                c.annotationLoad.load(
                    "decide/3",
                    RunVisibility.ACTIVE,
                    listOf(mention(u), decision(u, local = listOf(0), stored = listOf(424_242))),
                )
            }.detail shouldContain "derived_from 424242 does not exist"
        }

        test("lineage (e): a second load of the same run returns the first load, its lineage unchanged") {
            val (c, u) = corpus()
            val batch = listOf(mention(u), decision(u, local = listOf(0)))
            val first = c.annotationLoad.load("decide/4", RunVisibility.CANDIDATE, batch)
            // a redelivery — even one whose local lineage would now be refused — writes nothing and answers the first ids
            c.annotationLoad
                .load("decide/4", RunVisibility.CANDIDATE, listOf(mention(u).local(3), decision(u)))
                .ids shouldBe first.ids
            c.annotations.get(first.ids[1])!!.derivedFrom shouldBe listOf(first.ids[0])
            c.annotations
                .list(AnnotationFilter(allowedSourceIds = null, activeOnly = false), null, 10)
                .annotations
                .size shouldBe 2
        }

        test("lineage (g): duplicate local indices are accepted and stored twice, as stored ids are") {
            val (c, u) = corpus()
            val r =
                c.annotationLoad.load(
                    "decide/dup",
                    RunVisibility.ACTIVE,
                    listOf(mention(u), decision(u, local = listOf(0, 0))),
                )
            c.annotations.get(r.ids[1])!!.derivedFrom shouldBe listOf(r.ids[0], r.ids[0])
        }
    })
