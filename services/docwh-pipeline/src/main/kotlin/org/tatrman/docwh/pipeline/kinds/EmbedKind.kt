// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.artefacts.ArtefactCall
import org.tatrman.docwh.pipeline.artefacts.ArtefactInputs
import org.tatrman.docwh.pipeline.artefacts.ArtefactOutputs
import org.tatrman.docwh.pipeline.artefacts.ArtefactParts
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.clients.Embeddings
import org.tatrman.docwh.pipeline.clients.StoreAnnotation
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.clients.StoreNodeVector
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.Usage
import org.tatrman.dx.protocol.WorkItem
import java.text.Normalizer

/** An `embed` manifest's engine block: what it embeds, whose chunks, the text template, the route. */
data class EmbedEngine(
    val what: Set<String>,
    val producer: String?,
    val textTemplate: String,
    val route: String,
    val batch: Int,
) {
    companion object {
        fun of(engine: JsonObject): EmbedEngine {
            fun str(
                o: JsonObject?,
                k: String,
            ) = (o?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content
            val what =
                (engine["what"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet() ?: setOf(CHUNKS)
            return EmbedEngine(
                what = what,
                producer = str(engine["chunks"] as? JsonObject, "producer"),
                textTemplate = str(engine, "text_template") ?: "{text}",
                route = str(engine["model"] as? JsonObject, "route")?.takeIf { it.isNotBlank() } ?: DEFAULT_ROUTE,
                batch = (engine["batch"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_BATCH,
            )
        }

        const val CHUNKS = "chunks"
        const val PAGES = "pages"
        const val DEFAULT_ROUTE = "embedding"
        const val DEFAULT_BATCH = 64
    }
}

/**
 * The `embed` kind: **the one sink to the vector plane**, docwh-pipeline-hosted. It
 * produces no annotations. For its work item:
 * 1. the run is recorded first (an empty `POST /load/annotations` at the item's visibility and generation, the live
 *    `g0` included) — docwh-store takes vectors only for a run it knows;
 * 2. `chunks`: each unit's `Chunk` annotations of the producer the manifest names (`engine.chunks.producer`), read
 *    `GET /annotations?unitId&types=Chunk&producers=` — active, plus the item's generation for a candidate run, the
 *    re-run families' live output left out (`consume.generationProducers`); a chunk's text is its spans sliced by code
 *    points from the NFC text of `GET /units/{id}`, joined by a newline (as docwh-store's retrieval slices it), and
 *    rendered through `engine.text_template` (`{context.prefix}\n{text}`; an absent prefix leaves no blank line);
 * 3. `pages`: the pages the document's compile wrote (the catalogue's page lineage), each embedded by one step — a
 *    `unit: section` step embeds the pages whose first derived unit is its section, a document step all of them — as
 *    `title\n\ncontent`, docwh-store's backfill text;
 * 4. batches of `engine.batch` through the gateway's route (`engine.model.route`, default `embedding`, never a model
 *    name); every vector of [dimensions] (`docwh.pipeline.embed.dimensions`) or the step FAILS `embed/dimension` with
 *    nothing posted; then `POST /load/vectors` (`nodeKind` chunk = the annotation id, page = the page id; `modelId` =
 *    the model the gateway reply names; `runId` = the item's), one vector per node.
 * The completion carries no annotation ids and the usage: input tokens, the gateway calls, the model echoed.
 */
class EmbedKind(
    private val store: StoreClient,
    private val catalog: AssetCatalog,
    private val embeddings: Embeddings,
    private val dimensions: Int,
    private val modelVersion: String,
) : HostedKind {
    private val log = LoggerFactory.getLogger(EmbedKind::class.java)

    private class Input(
        val nodeKind: String,
        val nodeId: Long,
        val text: String,
    )

    override fun run(
        item: WorkItem,
        def: ProcessorDef,
    ): HostedResult {
        val started = System.nanoTime()
        val engine = EmbedEngine.of(def.manifest.engine)
        // M5: the run records its plan's generation, g0 included; a read adds a candidate generation only
        store.loadAnnotations(item.runId, item.visibility, emptyList(), item.generation.ifEmpty { null })
        val generation = item.generation.takeIf { it.isNotEmpty() && it != Planner.LIVE_GENERATION }
        val inputs = mutableListOf<Input>()
        val hashes = HashMap<Long, String>() // unit id → content hash, for the artefact
        val blank = mutableListOf<Long>() // the chunks not embedded: their text is whitespace only
        if (EmbedEngine.CHUNKS in engine.what) {
            item.unitIds.forEach { inputs += chunks(item, it, engine, generation, hashes, blank) }
        }
        if (EmbedEngine.PAGES in engine.what) inputs += pages(item, def, engine)
        val unique = inputs.distinctBy { it.nodeKind to it.nodeId }
        var tokens = 0L
        var calls = 0
        var model = ""
        val gatewayCalls = mutableListOf<ArtefactCall>()
        val vectors =
            unique.chunked(engine.batch).flatMap { batch ->
                val t0 = System.nanoTime()
                val e = embeddings.embed(engine.route, batch.map { it.text })
                calls++
                tokens += e.tokensIn
                model = e.model
                gatewayCalls +=
                    ArtefactCall(
                        purpose = "embed",
                        requestedModel = engine.route,
                        servedModel = e.model,
                        tokensPrompt = e.tokensIn.toInt(),
                        durationMs = (System.nanoTime() - t0) / 1_000_000,
                        status = "ok",
                    )
                e.vectors.firstOrNull { it.size != dimensions }?.let {
                    throw KindRefusedException(
                        "embed/dimension",
                        "the gateway's ${e.model} answers ${it.size} dimensions; the corpus has $dimensions",
                    )
                }
                batch.zip(e.vectors).map { (i, v) ->
                    StoreNodeVector(i.nodeKind, i.nodeId, v.toList(), e.model, modelVersion, item.runId)
                }
            }
        if (vectors.isNotEmpty()) store.loadVectors(vectors)
        log.info(
            "{}: {} vectors ({} chunks, {} pages) through {}",
            item.runId,
            vectors.size,
            vectors.count {
                it.nodeKind ==
                    CHUNK_NODE
            },
            vectors.count { it.nodeKind == PAGE_NODE },
            model,
        )
        if (blank.isNotEmpty()) {
            log.info(
                "{}: {} chunks not embedded, their text whitespace only ({})",
                item.runId,
                blank.size,
                blank.joinToString(limit = 3),
            )
        }
        return HostedResult(
            Completion(
                runId = item.runId,
                stepId = item.stepId,
                status = CompletionStatus.SUCCEEDED,
                usage =
                    Usage(
                        latencyMs = (System.nanoTime() - started) / 1_000_000,
                        tokensIn = tokens,
                        modelEcho = model,
                        llmCalls = calls,
                    ),
            ),
            artefact =
                ArtefactParts(
                    inputs =
                        ArtefactInputs(
                            unitIds = item.unitIds,
                            annotationIds = unique.filter { it.nodeKind == CHUNK_NODE }.map { it.nodeId },
                            contentHashes = hashes.mapKeys { it.key.toString() },
                        ),
                    outputs =
                        ArtefactOutputs(
                            pageIds = vectors.filter { it.nodeKind == PAGE_NODE }.map { it.nodeId },
                            vectors = vectors.size,
                        ),
                    llmCalls = gatewayCalls,
                ),
        )
    }

    private fun chunks(
        item: WorkItem,
        unitId: Long,
        engine: EmbedEngine,
        generation: String?,
        hashes: MutableMap<Long, String>,
        blank: MutableList<Long>,
    ): List<Input> {
        val chunks =
            store.listAnnotations(
                unitId = unitId,
                types = listOf(CHUNK),
                generation = generation,
                generationProducers = if (generation == null) emptyList() else item.consume.generationProducers,
                producers = listOfNotNull(engine.producer),
            )
        val units = HashMap<Long, String>()

        fun text(id: Long) =
            units.getOrPut(id) {
                val u = store.unit(id).unit
                hashes[id] = u.contentHash
                Normalizer.normalize(u.contentText, Normalizer.Form.NFC)
            }
        return chunks.mapNotNull { c ->
            val text =
                c.spans.joinToString("\n") { s ->
                    // clamped to the unit's text as docwh-store's ChunkResolver.slice clamps it: the
                    // text embedded is the text retrieval answers, and a span past the end is no step failure
                    val t = text(s.unitId)
                    val n = t.codePointCount(0, t.length)
                    val start = s.start.coerceIn(0, n)
                    t.substring(t.offsetByCodePoints(0, start), t.offsetByCodePoints(0, s.end.coerceIn(start, n)))
                }
            // a chunk whose text is whitespace only, its spans sliced to nothing included, has nothing to retrieve:
            // not embedded, whatever the template adds
            if (text.isBlank()) {
                blank += c.id
                null
            } else {
                Input(CHUNK_NODE, c.id, render(engine.textTemplate, prefixOf(c), text))
            }
        }
    }

    private fun pages(
        item: WorkItem,
        def: ProcessorDef,
        engine: EmbedEngine,
    ): List<Input> {
        val assetId = catalog.document(item.documentId, item.version)?.assetId ?: return emptyList()
        val section = def.manifest.graph.unit == SECTION
        return catalog.pages(assetId).mapNotNull { id ->
            val page = store.page(id)
            val owner = page.derivedFromParts.minOrNull()
            if (section && (owner == null || owner !in item.unitIds)) return@mapNotNull null
            Input(PAGE_NODE, page.id, render(engine.textTemplate, null, "${page.title}\n\n${page.contentMd}"))
        }
    }

    private fun prefixOf(c: StoreAnnotation): String? =
        runCatching {
            (Json.parseToJsonElement(c.payloadJson.ifEmpty { "{}" }).jsonObject["context"] as? JsonObject)
                ?.get("prefix")
                ?.let { (it as? JsonPrimitive)?.content }
        }.getOrNull()

    companion object {
        const val CHUNK = "Chunk"
        const val CHUNK_NODE = "chunk"
        const val PAGE_NODE = "page"
        private const val SECTION = "section"
        private val PREFIX_LINE = Regex("""\{context\.prefix}\n?""")
        private val TOKEN = Regex("""\{(context\.prefix|text)}""")

        /** [template] with `{context.prefix}` and `{text}`; an absent [prefix] takes its line with it. */
        fun render(
            template: String,
            prefix: String?,
            text: String,
        ): String {
            val t = if (prefix.isNullOrEmpty()) PREFIX_LINE.replace(template, "") else template
            return TOKEN.replace(t) { m -> if (m.groupValues[1] == "text") text else prefix.orEmpty() }
        }
    }
}
