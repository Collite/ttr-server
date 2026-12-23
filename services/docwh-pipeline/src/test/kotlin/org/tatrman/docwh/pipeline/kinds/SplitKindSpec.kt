// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.protobuf.ByteString
import io.kotest.assertions.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.FakeStore
import org.tatrman.docwh.pipeline.MemoryStage
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.catalog.AssetRecord
import org.tatrman.docwh.pipeline.catalog.CatalogDocument
import org.tatrman.docwh.pipeline.catalog.InMemoryAssetCatalog
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.clients.StoreUnit
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.docwh.store.v1.Annotation
import org.tatrman.docwh.store.v1.Span
import org.tatrman.dx.protocol.InputSelector
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.WorkItem
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * `split` against the PX golden (`golden/mini-gold-v1/<doc>.expected.json`): for all six documents
 * the section count, NFC text, title, `sectionPath` and content hash; the review files' `Import.review` facts
 * re-anchored onto their sections, slicing the golden's claimed text (code points: the emoji of `.cs.json`
 * before a span does not shift it); and the kind's own rules — idempotent reuse of a loaded tree, a span across two
 * sections, a span that maps nowhere, the format and mart refusals.
 */
class SplitKindSpec :
    StringSpec({
        val def = TestPack.pack.processors.getValue("split")
        val docs =
            listOf(
                "sheet-001.en.html",
                "sheet-002.cs.html",
                "review-001.en.json",
                "review-002.cs.json",
                "claim-001.cs.txt",
                "claim-002.en.md",
            )

        class Rig {
            val catalog = InMemoryAssetCatalog()
            val stage = MemoryStage()
            val store = FakeStore()
            val kind = SplitKind(catalog, stage, store)

            fun register(req: RegisterAssetRequest): WorkItem {
                val d = req.document
                val assetId = RegisterAssetService.assetIdOf(d.documentId, d.version)
                val ref = stage.put(d.feed, assetId, d.originalName, d.mimeType, req.content.toByteArray())
                catalog.register(
                    AssetRecord(assetId, ref, d.feed, d.mimeType, d.originalName),
                    CatalogDocument(d, assetId, "sha", req.initialBundleList),
                )
                return WorkItem(
                    stepId = "p-test.split.doc",
                    attempt = 1,
                    runId = "p-test.split.doc/1",
                    family = "split",
                    versionHash = def.versionHash,
                    kind = "split",
                    documentId = d.documentId,
                    version = d.version,
                    planId = "p-test",
                    generation = "g0",
                    unitIds = emptyList(),
                    consume = InputSelector(emptyList(), "active"),
                    visibility = RunVisibility.ACTIVE,
                    priority = "hi",
                    deadlineAt = "2026-10-31T10:01:00Z",
                )
            }
        }

        fun golden(doc: String): JsonObject =
            Json
                .parseToJsonElement(
                    Files.readString(TestPack.dir.resolve("golden/mini-gold-v1/$doc.expected.json")),
                ).jsonObject

        fun sha(text: String) =
            "sha256:" +
                MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        val pretty =
            Json {
                prettyPrint = true
                prettyPrintIndent = "  "
            }

        fun metadataJson(unit: StoreUnit): JsonObject =
            buildJsonObject {
                for ((key, value) in unit.metadata.toSortedMap()) {
                    val single = value.single
                    if (single != null) {
                        put(key, single)
                    } else {
                        putJsonArray(key) {
                            value.list
                                ?.values
                                .orEmpty()
                                .forEach { add(it) }
                        }
                    }
                }
            }

        fun StoreUnit.list(key: String) = metadata[key]?.list?.values.orEmpty()

        fun cpSlice(
            text: String,
            start: Int,
            end: Int,
        ) = text.substring(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end))

        for (doc in docs) {
            "$doc: the sections are the golden's — count, text, title, sectionPath, content hash" {
                val rig = Rig()
                val registration = Registrations.of(doc.substringBeforeLast('.'))
                val out = rig.kind.run(rig.register(registration), def)
                val expected = golden(doc)["sections"]!!.jsonArray.map { it.jsonObject }
                val units = rig.store.unitsOfSource(out.sourceId)
                val sections = units.filter { it.kind == "SECTION" }.sortedBy { it.idx }
                sections shouldHaveSize expected.size
                out.sectionUnitIds shouldBe sections.map { it.id }
                units.single { it.kind == "DOCUMENT" }.contentText shouldBe ""
                for ((s, g) in sections.zip(expected)) {
                    withClue("${g["id"]}") {
                        s.idx shouldBe g["idx"]!!.jsonPrimitive.int
                        s.contentText shouldBe g["text"]!!.jsonPrimitive.content
                        sha(s.contentText) shouldBe g["contentHash"]!!.jsonPrimitive.content
                        s.metadata["title"]?.single shouldBe g["title"]?.jsonPrimitive?.content
                        s.list("sectionPath") shouldBe
                            g["sectionPath"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                    }
                }
                // one Section label per section, under split's run
                val labels = rig.store.annotations.filter { it.type == "Section" }
                labels.map { it.unitId } shouldBe sections.map { it.id }
                labels.all { it.runId == "p-test.split.doc/1" && it.producer == "split" } shouldBe true
                // Source.metadata is the registration's six keys, blanks omitted — the producer pin for
                // the keys the store's units answer serves and docproc reads (diff: documentId, version, recordedAt;
                // consolidate: subjectId). Its hand copies name this case: docwh-store's UnitRoutesSpec
                // SPLIT_SOURCE_METADATA and ttr-server worker-docproc's tests/fakes.py split_source_metadata.
                val d = registration.document
                val written =
                    mapOf(
                        "documentId" to d.documentId,
                        "version" to d.version,
                        "recordedAt" to d.recordedAt,
                        "feed" to d.feed,
                        "subjectId" to d.subjectId,
                        "lang" to d.lang,
                    ).filterValues { it.isNotEmpty() }
                if (doc.startsWith("review")) written.keys shouldContain "subjectId" // a subject step's members
                rig.store.sources
                    .getValue(out.sourceId)
                    .source.metadata
                    .mapValues { it.value.single } shouldBe written
            }
        }

        "split-units.json is what split writes: the units' metadata and the facts it anchored, for every document" {
            // The worker's tests build their units from this file, so a key split does not write cannot reach them.
            val written =
                buildJsonObject {
                    for (doc in docs.sorted()) {
                        val rig = Rig()
                        val out = rig.kind.run(rig.register(Registrations.of(doc.substringBeforeLast('.'))), def)
                        val units = rig.store.unitsOfSource(out.sourceId)
                        val sections = units.filter { it.kind == "SECTION" }.sortedBy { it.idx }
                        val idxOf = sections.associate { it.id to it.idx }
                        put(
                            doc,
                            buildJsonObject {
                                putJsonArray("anchors") {
                                    for (a in out.bundle?.annotations.orEmpty()) {
                                        addJsonObject {
                                            put("section", idxOf.getValue(a.unitId))
                                            putJsonArray("spans") {
                                                for (s in a.spans) {
                                                    addJsonObject {
                                                        put("end", s.end)
                                                        put("section", idxOf.getValue(s.unitId))
                                                        put("start", s.start)
                                                    }
                                                }
                                            }
                                            put("type", a.type)
                                        }
                                    }
                                }
                                put("document", metadataJson(units.single { it.kind == "DOCUMENT" }))
                                putJsonArray("sections") { sections.forEach { add(metadataJson(it)) } }
                            },
                        )
                    }
                }
            val recorded = TestPack.fixtures.resolve("split-units.json")
            if (!Files.exists(recorded) || Json.parseToJsonElement(Files.readString(recorded)) != written) {
                val actual = Files.createDirectories(Path.of("build/dx")).resolve("split-units.json")
                Files.writeString(actual, pretty.encodeToString(JsonObject.serializer(), written) + "\n")
                fail(
                    "split writes other units than $recorded records; what it writes now is in ${actual.toAbsolutePath()}",
                )
            }
        }

        "sheet-001: the spec table is one block with its row starts (the table-aware chunker's offsets)" {
            val rig = Rig()
            val out = rig.kind.run(rig.register(Registrations.of("sheet-001.en")), def)
            val specs =
                rig.store
                    .unitsOfSource(
                        out.sourceId,
                    ).single { it.metadata["title"]?.single == "Specifications" }
            val table = specs.list("tables").single()
            val (extent, rows) = table.split("|")
            extent shouldBe "0-${specs.contentText.codePointCount(0, specs.contentText.length)}"
            val starts = rows.split(",").map { it.toInt() }
            starts shouldHaveSize 12 // the header row + 11
            cpSlice(specs.contentText, starts[0], starts[1]).trim() shouldBe "Property Value"
            cpSlice(specs.contentText, starts[1], starts[2]).trim() shouldBe "Light source LED panel, 8 W"
        }

        for ((doc, n) in listOf("review-001.en" to 2, "review-002.cs" to 2)) {
            "$doc: the Import.review facts land on their sections and slice the golden's text" {
                val rig = Rig()
                val out = rig.kind.run(rig.register(Registrations.of(doc)), def)
                val g = golden("$doc.json")
                val sections = rig.store.sectionsOf(Registrations.of(doc).document.documentId)
                val imports = g["imports"]!!.jsonArray.map { it.jsonObject }
                val staged = out.bundle!!.annotations
                staged shouldHaveSize n
                out.verdictIds shouldBe emptyList()
                for ((a, gi) in staged.zip(imports)) {
                    val idx =
                        gi["section"]!!
                            .jsonPrimitive.content
                            .substringAfterLast(":s")
                            .toInt()
                    val section = sections.single { it.idx == idx }
                    val span = a.spans.single()
                    a.unitId shouldBe section.id
                    span.unitId shouldBe section.id
                    span.start shouldBe gi["span"]!!.jsonObject["start"]!!.jsonPrimitive.int
                    span.end shouldBe gi["span"]!!.jsonObject["end"]!!.jsonPrimitive.int
                    a.type shouldBe "Import.review"
                    a.producer shouldBe "import:json-reviews@1"
                    Json.parseToJsonElement(a.payloadJson) shouldBe gi["payload"]
                    // the claimed text is the review's body, as the connector's raw span claimed it
                    val body =
                        Registrations.of(doc).content.toStringUtf8().let { raw ->
                            val r = Registrations.of(doc).initialBundleList[staged.indexOf(a)].getSpans(0)
                            cpSlice(raw, r.start, r.end)
                        }
                    cpSlice(section.contentText, span.start, span.end) shouldBe body
                }
            }
        }

        ".cs: an emoji before a span does not shift it (offsets are code points)" {
            val rig = Rig()
            val out = rig.kind.run(rig.register(Registrations.of("review-002.cs")), def)
            val first = rig.store.sectionsOf(Registrations.of("review-002.cs").document.documentId).first()
            val span =
                out.bundle!!
                    .annotations
                    .first()
                    .spans
                    .single()
            val before = first.contentText.substring(0, first.contentText.offsetByCodePoints(0, span.end))
            // the case is exercised: the text up to the span's end holds a surrogate pair (😤)
            before.codePointCount(0, before.length) shouldNotBe before.length
            first.contentText.substring(0, span.end) shouldNotBe before
            cpSlice(first.contentText, span.start, span.end) shouldContain "😤 Breeze"
        }

        "a span across two JSON elements becomes two spans of one annotation; one over nothing is a Verdict" {
            val raw =
                """[{"title": "A", "body": "first \"quoted\" body"}, """ +
                    """{"title": "B", "body": "caf\u00e9 second"}]"""
            val firstBody = raw.indexOf("first")
            val secondEnd = raw.indexOf(" second") + " second".length
            val req =
                Registrations.of("review-001.en") {
                    content = ByteString.copyFromUtf8(raw)
                    clearInitialBundle()
                    addInitialBundle(
                        Annotation
                            .newBuilder()
                            .setType("Import.review")
                            .setProducer("import:json-reviews@1")
                            .setPayloadJson("""{"recorded":true,"source":"json-reviews"}""")
                            .addSpans(
                                Span
                                    .newBuilder()
                                    .setUnitId(-1)
                                    .setStart(firstBody)
                                    .setEnd(secondEnd),
                            ),
                    )
                    addInitialBundle(
                        Annotation
                            .newBuilder()
                            .setType("Import.review")
                            .setProducer("import:json-reviews@1")
                            .setPayloadJson("""{"recorded":true,"source":"json-reviews"}""")
                            .addSpans(
                                Span
                                    .newBuilder()
                                    .setUnitId(-1)
                                    .setStart(0)
                                    .setEnd(2),
                            ), // "[{" — no section text
                    )
                }
            val rig = Rig()
            val out = rig.kind.run(rig.register(req), def)
            val sections = rig.store.sectionsOf(req.document.documentId)
            sections.map { it.contentText } shouldBe listOf("A\n\nfirst \"quoted\" body", "B\n\ncafé second")
            val a = out.bundle!!.annotations.single()
            a.spans.map { it.unitId } shouldBe sections.map { it.id }
            cpSlice(sections[0].contentText, a.spans[0].start, a.spans[0].end) shouldBe "first \"quoted\" body"
            // the raw span also covers element B's title (it lies between the two bodies in the raw text): mapped too
            cpSlice(sections[1].contentText, a.spans[1].start, a.spans[1].end) shouldBe "B\n\ncafé second"
            val verdict = rig.store.annotations.single { it.type == "Verdict" }
            Json
                .parseToJsonElement(verdict.payloadJson)
                .jsonObject["rule"]!!
                .jsonPrimitive.content shouldBe
                "bundle_anchor"
            verdict.unitId shouldBe
                rig.store
                    .unitsOfSource(out.sourceId)
                    .single { it.kind == "DOCUMENT" }
                    .id
            out.verdictIds shouldBe listOf(verdict.id.toString())
        }

        "a redelivered split reuses the tree the warehouse holds: no second source, the same unit ids" {
            val rig = Rig()
            val item = rig.register(Registrations.of("sheet-001.en"))
            val first = rig.kind.run(item, def)
            val again = rig.kind.run(item, def)
            rig.store.sources.size shouldBe 1
            again.sectionUnitIds shouldBe first.sectionUnitIds
            again.annotationIds shouldBe first.annotationIds // the Section load is idempotent by run
        }

        "a page without any text is loaded without a section, and the log names it and the likely reason" {
            fun warnsOf(html: String): List<String> {
                val rig = Rig()
                val item =
                    rig.register(Registrations.of("sheet-001.en") { content = ByteString.copyFromUtf8(html) })
                val logger = LoggerFactory.getLogger(SplitKind::class.java) as Logger
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                logger.addAppender(appender)
                try {
                    rig.kind.run(item, def)
                } finally {
                    logger.detachAppender(appender)
                }
                return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            }
            val d = Registrations.of("sheet-001.en").document

            warnsOf("<!doctype html><title>Prices<h1>Lamps</h1><p>A lamp is 12</p>").single().let {
                it shouldContain "document ${d.documentId}@${d.version} (${d.originalName}) is stored without a section"
                it shouldContain "<title>, <script> or <style> that is never closed"
                it shouldContain "A page of frames has no text of its own"
                for (word in listOf("Prices", "Lamps", "12")) it shouldNotContain word
            }
            warnsOf("<!doctype html><title>Prices</title><p>A lamp is 12</p>") shouldBe emptyList()
        }

        "a format the manifest does not list, and a document with no single mart, are refused" {
            val rig = Rig()
            val pdf =
                rig.register(
                    Registrations.of("claim-001.cs") {
                        document =
                            document
                                .toBuilder()
                                .setMimeType("application/pdf")
                                .setOriginalName("c.pdf")
                                .build()
                    },
                )
            shouldThrow<SplitRefusedException> { rig.kind.run(pdf, def) }.slug shouldBe "split/format"
            val noMart =
                rig.register(
                    Registrations.of("claim-002.en") {
                        document = document.toBuilder().setContext(document.context.toBuilder().clearMarts()).build()
                    },
                )
            shouldThrow<SplitRefusedException> { rig.kind.run(noMart, def) }.slug shouldBe "split/marts"
        }

        "a loaded tree split cannot reuse is refused, permanent: no DOCUMENT unit, other sections" {
            val rig = Rig()
            val item = rig.register(Registrations.of("sheet-001.en"))
            val sourceId = rig.kind.run(item, def).sourceId
            val loaded = rig.store.sources.getValue(sourceId)
            val oneSectionLess = loaded.units.filter { it.kind == "DOCUMENT" || it.idx > 0 }
            rig.store.sources[sourceId] = loaded.copy(units = oneSectionLess)
            shouldThrow<SplitRefusedException> { rig.kind.run(item, def) }.slug shouldBe "split/tree-mismatch"
            rig.store.sources[sourceId] = loaded.copy(units = loaded.units.filter { it.kind != "DOCUMENT" })
            shouldThrow<SplitRefusedException> { rig.kind.run(item, def) }.slug shouldBe "split/tree"
        }
    })
