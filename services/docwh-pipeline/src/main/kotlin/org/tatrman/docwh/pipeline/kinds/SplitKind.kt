// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.tatrman.docparser.DocumentParser
import org.tatrman.docparser.JsonShapeException
import org.tatrman.docparser.parseJsonSections
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.clients.StoreAnnotation
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.clients.StoreMetadataValue
import org.tatrman.docwh.pipeline.clients.StoreSource
import org.tatrman.docwh.pipeline.clients.StoreUnit
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.WorkItem

/** Where the staged bytes come from — `SeaweedAssetStore` on the deploy path. */
fun interface AssetBytes {
    fun get(assetRef: String): ByteArray
}

/** The bundle as `split` stages it and `GET /v1/bundles/{ref}` serves it: `{annotations: […]}`. */
@Serializable
data class StagedBundle(
    val annotations: List<StoreAnnotation> = emptyList(),
)

/** What `split` did, for the completion transaction: the tree it loaded and the bundle to stage. */
class SplitOutput(
    val sourceId: Long,
    val documentUnitId: Long,
    val sectionUnitIds: List<Long>,
    val annotationIds: List<Long>,
    val verdictIds: List<String>,
    val bundle: StagedBundle?,
)

/** A deterministic refusal of this document by `split`: the run FAILS, permanent (no retries). */
class SplitRefusedException(
    slug: String,
    message: String,
) : KindRefusedException(slug, message)

/**
 * The `split` kind (structural only: document → sections, no chunking), hosted by
 * docwh-pipeline. For one document version:
 * 1. the staged bytes, cut into sections by the manifest's `engine` — `formats` (`html` · `markdown` · `text` · `json` ·
 *    `pdf`), `sections` (`headings` · `pages` · `none`, [SectionCutter]) and the `json` block (`text_fields`, default
 *    `[title, body]`; `title_field`, default `title`);
 * 2. the unit tree to the warehouse (`POST /load/source`): a DOCUMENT root (empty text; `title`, `lang`) and one
 *    SECTION per section (NFC text; `title`, `lang`, `page`, `sectionPath`, `headings`, `pageBreaks`, `tables`), into the
 *    document's mart (`Context.marts`), with `documentId`, `version`, `recordedAt`, `feed`, `subjectId` in
 *    `Source.metadata` (what the version `diff` finds the previous version by). **Idempotent**: when the warehouse already
 *    holds a source for this `(documentId, version)` (a redelivery after the load), its tree is reused;
 * 3. one `Section{title}` annotation per section, under the work item's run (`produces: [Section]`);
 * 4. the connector's initial bundle re-anchored onto the sections ([BundleAnchor]) — **not loaded**: staged
 *    for the plan's `import` step; each span that maps nowhere is a `Verdict{rule: bundle_anchor, ok: false}`,
 *    loaded with the `Section`s.
 *
 * The completion lists the section unit ids (`childUnitIds`, the planner's `unit: section` expansion).
 */
class SplitKind(
    private val catalog: AssetCatalog,
    private val bytes: AssetBytes,
    private val store: StoreClient,
) {
    private val log = LoggerFactory.getLogger(SplitKind::class.java)

    fun run(
        item: WorkItem,
        def: ProcessorDef,
    ): SplitOutput {
        val doc =
            catalog.document(item.documentId, item.version)
                ?: throw SplitRefusedException(
                    "split/no-document",
                    "${item.documentId}@${item.version} is not catalogued",
                )
        val asset =
            catalog.get(doc.assetId)
                ?: throw SplitRefusedException("split/no-asset", "asset ${doc.assetId} is not catalogued")
        val content = bytes.get(asset.assetRef)
        val d = doc.document
        val engine = def.manifest.engine
        val format = formatOf(d.mimeType, d.originalName)
        val formats = (engine["formats"] as? JsonArray)?.map { (it as JsonPrimitive).content } ?: listOf("text")
        if (format !in formats) {
            throw SplitRefusedException(
                "split/format",
                "${d.originalName} is $format; this split reads ${formats.joinToString()}",
            )
        }
        val raw = SectionCutter.nfc(content.decodeToString())
        val (title, sections) = sectionsOf(format, content, raw, d, engine)

        val tree = loadOrReuse(d, asset.assetRef, title, sections)
        val sectionIds = tree.second
        val documentUnitId = tree.first.second
        if (sections.isEmpty()) warnOfNoText(d, format)

        val anchored =
            doc.initialBundle
                .takeIf { it.isNotEmpty() }
                ?.let { bundle ->
                    val offsets =
                        if (sections.all { it.rawOffsets != null }) {
                            sections.map { it.rawOffsets!! }
                        } else {
                            TextAligner.align(
                                raw.codePoints().toArray(),
                                sections.map { it.text.codePoints().toArray() },
                            )
                        }
                    BundleAnchor.anchor(bundle, offsets, sectionIds, documentUnitId, def.family)
                }

        val labels =
            sections.mapIndexed { i, s ->
                StoreAnnotation(
                    unitId = sectionIds[i],
                    type = "Section",
                    payloadJson = buildJsonObject { put("title", s.title.orEmpty()) }.toString(),
                    producer = def.family,
                    producerVersion = item.versionHash,
                )
            }
        val verdicts = anchored?.verdicts.orEmpty().map { it.copy(producerVersion = item.versionHash) }
        val loaded =
            (labels + verdicts).takeIf { it.isNotEmpty() }?.let {
                store.loadAnnotations(item.runId, item.visibility, it, item.generation.takeIf { g -> g.isNotEmpty() })
            }
        val ids = loaded?.ids.orEmpty()
        return SplitOutput(
            sourceId = tree.first.first,
            documentUnitId = documentUnitId,
            sectionUnitIds = sectionIds,
            annotationIds = ids,
            verdictIds = ids.drop(labels.size).map { it.toString() },
            bundle = anchored?.let { StagedBundle(it.annotations) },
        )
    }

    /** The completion this output answers; split's own run, so no artefact yet. */
    fun completion(
        item: WorkItem,
        out: SplitOutput,
    ) = Completion(
        runId = item.runId,
        stepId = item.stepId,
        status = CompletionStatus.SUCCEEDED,
        annotationIds = out.annotationIds,
        childUnitIds = out.sectionUnitIds,
        verdictIds = out.verdictIds,
    )

    private fun warnOfNoText(
        d: SourceDocument,
        format: String,
    ) {
        val look =
            when (format) {
                "html" ->
                    "Look for a <title>, <script> or <style> that is never closed: it swallows the page. " +
                        "A page of frames has no text of its own."
                "pdf" -> "A scanned PDF holds pictures of text: it needs text recognition first."
                else -> "Look whether the file is empty."
            }
        log.warn(
            "document {}@{} ({}) is stored without a section: no text was found in it, so no search finds it. {} " +
                "Register the corrected file as a new version.",
            d.documentId,
            d.version,
            d.originalName,
            look,
        )
    }

    private fun sectionsOf(
        format: String,
        content: ByteArray,
        raw: String,
        d: SourceDocument,
        engine: JsonObject,
    ): Pair<String?, List<SplitSection>> {
        if (format == "json") {
            val json = engine["json"] as? JsonObject
            val fields =
                (json?.get("text_fields") as? JsonArray)?.map { (it as JsonPrimitive).content }
                    ?: listOf("title", "body")
            val titleField = (json?.get("title_field") as? JsonPrimitive)?.content ?: "title"
            val sections =
                try {
                    parseJsonSections(raw, fields, titleField)
                } catch (e: JsonShapeException) {
                    throw SplitRefusedException("split/json", e.message.orEmpty())
                }
            return d.originalName to SectionCutter.ofJson(sections)
        }
        val mode = (engine["sections"] as? JsonPrimitive)?.content ?: SectionCutter.HEADINGS
        if (mode !in SectionCutter.MODES) throw SplitRefusedException("split/sections", "sections: '$mode'")
        val root = DocumentParser().parse(content, d.mimeType, d.originalName)
        return (root.title ?: d.originalName) to SectionCutter.cut(root, mode)
    }

    /** ((sourceId, documentUnitId), section unit ids in order) — the warehouse's tree for this version, loaded once. */
    private fun loadOrReuse(
        d: SourceDocument,
        assetRef: String,
        title: String?,
        sections: List<SplitSection>,
    ): Pair<Pair<Long, Long>, List<Long>> {
        store.sourcesOf(d.documentId, d.version).firstOrNull()?.let { existing ->
            val units = store.unitsOf(existing.id).units
            val root =
                units.firstOrNull { it.kind == "DOCUMENT" }
                    // split's own check on a tree it read — loadSource writes a source with its units in
                    // one call, so a retry finds the same tree: permanent, as its sibling split/tree-mismatch
                    ?: throw SplitRefusedException("split/tree", "source ${existing.id} has no DOCUMENT unit")
            val secs = units.filter { it.kind == "SECTION" && it.parentId == root.id }.sortedBy { it.idx }
            if (secs.size != sections.size) {
                throw SplitRefusedException(
                    "split/tree-mismatch",
                    "source ${existing.id} of ${d.documentId}@${d.version} has ${secs.size} sections, the cut ${sections.size}",
                )
            }
            return (existing.id to root.id) to secs.map { it.id }
        }
        val mart =
            d.context.martsList.singleOrNull()
                ?: throw SplitRefusedException(
                    "split/marts",
                    "a document is loaded into exactly one mart, ${d.documentId} names ${d.context.martsList}",
                )
        val lang = d.lang.takeIf { it.isNotEmpty() }
        val units =
            buildList {
                add(
                    StoreUnit(
                        id = -1,
                        idx = 0,
                        kind = "DOCUMENT",
                        contentText = "",
                        metadata = meta("title" to title, "lang" to lang),
                    ),
                )
                sections.forEachIndexed { i, s ->
                    add(
                        StoreUnit(
                            id = -(i + 2L),
                            parentId = -1,
                            idx = i,
                            kind = "SECTION",
                            contentText = s.text,
                            metadata =
                                meta("title" to s.title, "lang" to lang, "page" to s.page?.toString()) +
                                    lists(
                                        "sectionPath" to s.sectionPath,
                                        "headings" to s.headings,
                                        "pageBreaks" to s.pageBreaks.map { it.toString() },
                                        "tables" to s.tables,
                                    ),
                        ),
                    )
                }
            }
        val source =
            StoreSource(
                assetRef = assetRef,
                mimeType = d.mimeType,
                title = title.orEmpty(),
                metadata =
                    meta(
                        "documentId" to d.documentId,
                        "version" to d.version,
                        "recordedAt" to d.recordedAt,
                        "feed" to d.feed,
                        "subjectId" to d.subjectId,
                        "lang" to d.lang,
                    ),
            )
        val result = store.loadSource(mart, source, units)

        fun id(local: Long) =
            result.unitIds[local.toString()] ?: throw StoreException(502, "split/tree", "no id for local unit $local")
        return (result.sourceId to id(-1)) to sections.indices.map { id(-(it + 2L)) }
    }

    private fun meta(vararg kv: Pair<String, String?>): Map<String, StoreMetadataValue> =
        kv.filter { !it.second.isNullOrEmpty() }.associate { it.first to StoreMetadataValue.of(it.second!!) }

    private fun lists(vararg kv: Pair<String, List<String>>): Map<String, StoreMetadataValue> =
        kv.filter { it.second.isNotEmpty() }.associate { it.first to StoreMetadataValue.of(it.second) }

    companion object {
        /** The manifest's format names, from the document's mime type (its file name for Markdown and JSON). */
        fun formatOf(
            mimeType: String,
            originalName: String,
        ): String {
            val mime = mimeType.substringBefore(';').trim().lowercase()
            return when {
                mime == "text/html" || mime == "application/xhtml+xml" -> "html"
                mime == "text/markdown" || mime == "text/x-markdown" || originalName.endsWith(".md") -> "markdown"
                mime == "application/json" || mime.endsWith("+json") || originalName.endsWith(".json") -> "json"
                mime == "application/pdf" -> "pdf"
                else -> "text"
            }
        }

        fun bundleRef(planId: String) = "b-$planId"

        fun bundleJson(b: StagedBundle): String = DxJson.encodeToString(StagedBundle.serializer(), b)
    }
}
