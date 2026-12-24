// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.bench

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.concepts.LexiconArchiveConceptSource
import org.tatrman.docwh.store.concepts.MiniArchive
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.retrieval.HybridFusion
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.WeightsOverride
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.dx.protocol.RunVisibility
import java.io.File

/**
 * The `hartland-mini` fixture mart (moved out of [RecallBenchmarkSpec] unchanged, so the recall
 * arms, the signal specs and the reach proof read one fixture): the pack's golden sections (each
 * `<document>.expected.json` of `golden/mini-gold-v1`, exact NFC text) in a memory-profile store, in the marts of
 * `marts.yaml` with their retrieval profiles, embedded with deterministic hashed bag-of-words vectors, and
 * `queries.yaml`'s twelve questions. [load] builds one arm's store (`v1`, `rag`, `graph` — see [RecallBenchmarkSpec]).
 */
object HartlandMini {
    val pack = File(requireNotNull(System.getProperty("dx.pack.dir")))
    val gold = File(pack, "golden/mini-gold-v1")
    val yaml = ObjectMapper(YAMLFactory())
    val json = ObjectMapper()

    /** Hashed bag of words: shared words make vectors close — deterministic, no model. */
    val embeddings =
        object : EmbeddingsPort {
            override suspend fun embed(texts: List<String>): EmbedResult =
                EmbedResult(
                    texts.map { t ->
                        FloatArray(DIMS).also { v ->
                            v[0] = 0.01f
                            HybridFusion.tokens(t).forEach { w -> v[Math.floorMod(w.hashCode(), DIMS)] += 1f }
                        }
                    },
                    "bag",
                    "1",
                    DIMS,
                )
        }

    val queries =
        yaml.readTree(File(gold, "queries.yaml"))["queries"].map { q ->
            RecallQuery(
                id = q["id"].asText(),
                text = q["text"].asText(),
                mart = q["mart"].asText(),
                expectUnits = q["expect"]["units"].map { it.asText() },
                concepts = q["expect"]["concepts"].map { it.asText() },
                tags = q["tags"]?.map { it.asText() }.orEmpty(),
            )
        }
    val marts = yaml.readTree(File(pack, "marts.yaml"))["marts"]
    val goldens =
        gold
            .listFiles { f ->
                f.name.endsWith(".expected.json")
            }!!
            .sortedBy { it.name }
            .map { json.readTree(it) }

    fun profileOf(p: JsonNode) =
        ProfileOverrides(
            chunking = p["chunking"]?.asText(),
            k = p["k"]?.asInt(),
            graphHops = p["graph_hops"]?.asInt(),
            weights =
                p["weights"]?.let {
                    WeightsOverride(it["graph"]?.asDouble(), it["vector"]?.asDouble(), it["keyword"]?.asDouble())
                },
            parentReturn = p["parent_return"]?.asBoolean(),
            mmr = p["mmr"]?.let { if (it.isNumber) JsonPrimitive(it.asDouble()) else JsonPrimitive(it.asText()) },
            rerank = p["rerank"]?.asText(),
            includePages = p["include_pages"]?.asBoolean(),
        )

    /** The deterministic recursive split: paragraphs, then sentences, packed up to [MAX_CHUNK] code points. */
    fun split(text: String): List<Pair<Int, Int>> {
        val pieces = mutableListOf<Pair<Int, Int>>() // code-point [start, end) of each sentence
        var start = 0
        val cps = text.codePoints().toArray()
        for (i in cps.indices) {
            val end = i + 1
            val boundary = (cps[i] == '.'.code || cps[i] == '?'.code || cps[i] == '!'.code || cps[i] == '\n'.code)
            if (boundary || end == cps.size) {
                if (end > start) pieces += start to end
                start = end
            }
        }
        val chunks = mutableListOf<Pair<Int, Int>>()
        for ((s, e) in pieces) {
            val last = chunks.lastOrNull()
            if (last != null &&
                e - last.first <= MAX_CHUNK
            ) {
                chunks[chunks.size - 1] = last.first to e
            } else {
                chunks += s to e
            }
        }
        return chunks.filter { (s, e) -> String(cps, s, e - s).isNotBlank() }
    }

    /** One arm's store: the marts, the golden sections, the arm's chunks (and mentions), embedded. */
    fun load(arm: String): Pair<TestCorpus, Map<Long, String>> {
        val c = TestCorpus()
        val martOf = mutableMapOf<String, String>()
        marts.fields().forEach { (id, m) ->
            c.notebooks.create(
                NewNotebook(id, id, "u", retrievalProfile = profileOf(m["retrieval_profile"]).toJson().toString()),
            )
            m["documents"].forEach { martOf[it.asText()] = id }
        }
        if (arm in setOf("graph", "items")) {
            runBlocking { c.mirrorOf(LexiconArchiveConceptSource(MiniArchive.pack(pack.toPath()))).refresh() }
        }
        val goldIdOf = mutableMapOf<Long, String>()
        for (g in goldens) {
            val doc = g["document"].asText()
            val lang = if (".cs." in doc) "cs" else "en"
            val sections = g["sections"].sortedBy { it["idx"].asInt() }
            val tree =
                listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
                    sections.mapIndexed { i, s ->
                        NewUnit(
                            -(i + 2L),
                            -1,
                            i,
                            UnitKind.SECTION,
                            s["text"].asText(),
                            mapOf(
                                "lang" to MetadataSingle(lang),
                            ),
                        )
                    }
            val units =
                c.ingestion.loadTree(martOf.getValue(doc), NewSource(title = doc), tree).units.filter {
                    it.kind ==
                        UnitKind.SECTION
                }
            val unitOf = sections.zip(units).associate { (s, u) -> s["id"].asText() to u }
            unitOf.forEach { (gid, u) -> goldIdOf[u.id] = gid }

            fun chunk(
                unitId: Long,
                span: Pair<Int, Int>,
                i: Int,
                producer: String,
            ) = AnnotationInput(
                NewAnnotation(
                    unitId,
                    listOf(SpanRecord(unitId, span.first, span.second)),
                    "Chunk",
                    """{"ordinal":$i,"strategy":"recursive"}""",
                    producer,
                ),
            )
            val chunks =
                if (arm == "v1") {
                    units.map { u ->
                        chunk(u.id, 0 to u.contentText.codePointCount(0, u.contentText.length), 0, "legacy-load")
                    }
                } else {
                    val golden = g["chunks"]?.get("items")
                    if (golden != null) {
                        golden.map { ch ->
                            chunk(
                                unitOf.getValue(ch["section"].asText()).id,
                                ch["span"]["start"].asInt() to ch["span"]["end"].asInt(),
                                ch["ordinal"].asInt(),
                                FAMILY,
                            )
                        }
                    } else {
                        units.flatMap { u ->
                            split(u.contentText).mapIndexed { i, span -> chunk(u.id, span, i, FAMILY) }
                        }
                    }
                }
            c.annotationLoad.load("chunks/$doc", RunVisibility.ACTIVE, chunks)
            // "graph" is the arm whose ranks were captured from the historical walk: reviews and claims only. "items" adds
            // the sheets' mentions and their inherited item, which has no span.
            val named =
                when {
                    arm == "items" -> g["mentions"]?.toList().orEmpty() + g["sheetItems"]?.toList().orEmpty()
                    arm == "graph" && !g.has("sheetItems") -> g["mentions"]?.toList().orEmpty()
                    else -> emptyList()
                }
            if (named.isNotEmpty()) {
                val mentions =
                    named
                        .map { m ->
                            val u = unitOf.getValue(m["section"].asText()).id
                            val payload =
                                json.createObjectNode().apply {
                                    m["concept"]?.let { put("concept", it.asText()) }
                                    m["kind"]?.let { put("kind", it.asText()) }
                                    put("surface", m["surface"].asText())
                                }
                            AnnotationInput(
                                NewAnnotation(
                                    u,
                                    m["span"]
                                        ?.let { listOf(SpanRecord(u, it["start"].asInt(), it["end"].asInt())) }
                                        .orEmpty(),
                                    "Mention",
                                    payload.toString(),
                                    "golden",
                                ),
                            )
                        }
                c.annotationLoad.load("mentions/$doc", RunVisibility.ACTIVE, mentions)
            }
        }
        // v1's legacy chunks keep the vectors a pre-0.11.11 store wrote; the pipeline embeds the family's
        runBlocking { if (arm == "v1") c.seedPreM3Vectors(embeddings) else c.embedChunks(embeddings, "embed/$arm") }
        return c to goldIdOf
    }
}

internal const val FAMILY = "chunk-recursive"
internal const val DIMS = 256
internal const val MAX_CHUNK = 300
