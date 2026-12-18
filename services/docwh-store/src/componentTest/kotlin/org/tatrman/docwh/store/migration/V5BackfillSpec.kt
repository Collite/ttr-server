// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.migration

import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import java.sql.Connection
import java.text.Normalizer
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.store.adapters.DocwhImageGate
import org.tatrman.docwh.store.adapters.DocwhPg
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.exposed.PgVectorAdapter
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.contentHashOf
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.PayloadSchemas
import org.tatrman.dx.protocol.EngineTypes

/**
 * The V5 backfill on a seeded V4 database: two sources × three
 * parts, their vectors and their adjacency-graph rows, then V5. Each source gets one DOCUMENT root (empty text, the
 * title in its metadata) over its parts as SECTION units that keep their ids — citations survive — each with one
 * migration `Chunk` spanning it (code points of the NFC text, so the emoji counts once and a decomposed `é` too), in
 * its source's own ACTIVE run, the vectors re-keyed to their chunk and its run, the graph's `part`
 * rows renamed `unit`. The migrated rows read back through the Exposed adapters, a second run of the script changes
 * nothing, and superseding one source's migration run leaves the other source's chunks and vectors visible.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class V5BackfillSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        // "Cafe\u0301" is the decomposed "Café" v1 never normalized: 5 code points before V5, 4 after
        val texts = listOf(listOf("😀 first part", "second part", "third part"), listOf("alpha", "beta", "Cafe\u0301"))
        val nfc = texts.map { ts -> ts.map { Normalizer.normalize(it, Normalizer.Form.NFC) } }
        val parts = mutableListOf<MutableList<Long>>()
        val sources = mutableListOf<Long>()

        fun Connection.longs(sql: String): List<Long> =
            createStatement().use { st ->
                st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }

        fun Connection.strings(sql: String): List<String> =
            createStatement().use { st ->
                st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }

        fun oneHot(i: Int) = (0 until 1536).joinToString(",", "[", "]") { if (it == i) "1" else "0" }

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            ds = DocwhPg.pool(pg)
            Flyway
                .configure()
                .dataSource(ds)
                .target("4")
                .load()
                .migrate()
            ds.connection.use { c ->
                c.createStatement().use { st ->
                    st.execute("INSERT INTO notebooks (id, display_name, owner_user_id) VALUES ('nb', 'Mart', 'u')")
                    texts.forEachIndexed { si, ts ->
                        val s = c.longs("INSERT INTO sources (title) VALUES ('Doc $si') RETURNING id").single()
                        sources += s
                        st.execute("INSERT INTO notebook_members VALUES ('nb', 'source', $s)")
                        st.execute("INSERT INTO graph_nodes VALUES ('source', $s)")
                        parts +=
                            ts
                                .mapIndexed { i, t ->
                                    val p =
                                        c
                                            .longs(
                                                "INSERT INTO parts (source_id, idx, content_text) VALUES ($s, $i, '$t') RETURNING id",
                                            ).single()
                                    st.execute("INSERT INTO doc_vectors VALUES ($p, 'm', '1', '${oneHot(si * 3 + i)}')")
                                    st.execute("INSERT INTO graph_nodes VALUES ('part', $p)")
                                    st.execute(
                                        "INSERT INTO graph_edges VALUES ('source', $s, 'part', $p, 'CONTAINS', $i)",
                                    )
                                    p
                                }.toMutableList()
                    }
                }
            }
            Flyway
                .configure()
                .dataSource(ds)
                .load()
                .migrate()
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        test("each source has one DOCUMENT root over its parts, which are SECTION units with their old ids") {
            ds.connection.use { c ->
                sources.forEachIndexed { si, s ->
                    val root = c.longs("SELECT id FROM units WHERE source_id = $s AND kind = 'document'").single()
                    c.strings("SELECT content_text FROM units WHERE id = $root").single() shouldBe ""
                    c.strings("SELECT metadata->'title'->>'value' FROM units WHERE id = $root").single() shouldBe
                        "Doc $si"
                    c.longs(
                        "SELECT id FROM units WHERE source_id = $s AND kind = 'section' ORDER BY idx",
                    ) shouldContainExactly
                        parts[si]
                    c.longs(
                        "SELECT DISTINCT parent_id FROM units WHERE source_id = $s AND kind = 'section'",
                    ) shouldContainExactly
                        listOf(root)
                    c.strings(
                        "SELECT content_hash FROM units WHERE source_id = $s AND kind = 'section' ORDER BY idx",
                    ) shouldContainExactly
                        nfc[si].map { contentHashOf(it) }
                }
                c.longs("SELECT count(*) FROM units WHERE kind NOT IN ('document', 'section')").single() shouldBe 0
                c.longs("SELECT count(*) FROM notebook_members WHERE notebook_id = 'nb'").single() shouldBe 2
            }
        }

        test("each section has one migration Chunk spanning it in code points, in its source's ACTIVE run") {
            ds.connection.use { c ->
                for ((si, ps) in parts.withIndex()) {
                    for ((i, p) in ps.withIndex()) {
                        val row =
                            c
                                .strings(
                                    "SELECT producer || '|' || run_id || '|' || payload::text || '|' || spans::text FROM annotations WHERE unit_id = $p",
                                ).single()
                        val (producer, run, payload, spans) = row.split("|")
                        producer shouldBe "migration"
                        run shouldBe "migration-v5-src-${sources[si]}"
                        Json.parseToJsonElement(payload) shouldBe
                            Json.parseToJsonElement("""{"strategy":"v1-paragraph","ordinal":0}""")
                        val cp = nfc[si][i].codePointCount(0, nfc[si][i].length)
                        Json.parseToJsonElement(spans) shouldBe
                            Json.parseToJsonElement("""[{"unitId":$p,"start":0,"end":$cp}]""")
                    }
                }
                c.strings(
                    "SELECT run_id || '|' || visibility FROM runs_visibility ORDER BY run_id",
                ) shouldContainExactly
                    sources.map { "migration-v5-src-$it|ACTIVE" }.sorted()
                // the emoji is one code point: "😀 first part" is 13 UTF-16 units, 12 code points
                c
                    .longs(
                        "SELECT (spans->0->>'end')::bigint FROM annotations WHERE unit_id = ${parts[0][0]}",
                    ).single() shouldBe
                    12
            }
        }

        test("v1 text is NFC-normalized before it is hashed and spanned") {
            ds.connection.use { c ->
                val cafe = parts[1][2]
                c.strings("SELECT content_text FROM units WHERE id = $cafe").single() shouldBe "Café"
                c.strings("SELECT content_hash FROM units WHERE id = $cafe").single() shouldBe contentHashOf("Café")
                c.longs("SELECT (spans->0->>'end')::bigint FROM annotations WHERE unit_id = $cafe").single() shouldBe 4
            }
        }

        test("the vectors are re-keyed to their chunk: (node_kind 'chunk', node_id = the annotation, its run_id)") {
            ds.connection.use { c ->
                for ((si, ps) in parts.withIndex()) {
                    for (p in ps) {
                        val chunk = c.longs("SELECT id FROM annotations WHERE unit_id = $p").single()
                        c
                            .strings(
                                "SELECT node_kind || '/' || node_id || '/' || run_id FROM doc_vectors WHERE node_id = $chunk",
                            ).single() shouldBe
                            "chunk/$chunk/migration-v5-src-${sources[si]}"
                    }
                }
                // no later insert inherits a run
                c
                    .strings(
                        "SELECT coalesce(column_default, 'none') FROM information_schema.columns " +
                            "WHERE table_name = 'doc_vectors' AND column_name = 'run_id'",
                    ).single() shouldBe "none"
                c.longs("SELECT count(*) FROM doc_vectors").single() shouldBe 6
                c
                    .strings(
                        "SELECT string_agg(a.attname, ',' ORDER BY array_position(i.indkey, a.attnum)) " +
                            "FROM pg_index i " +
                            "JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey) " +
                            "WHERE i.indrelid = 'doc_vectors'::regclass AND i.indisprimary",
                    ).single() shouldBe "node_kind,node_id,model_id,model_version,run_id" // V9 adds the run (F3)
            }
        }

        test("the graph's part rows are unit rows, and each document root hangs under its source") {
            ds.connection.use { c ->
                c.longs("SELECT count(*) FROM graph_nodes WHERE kind = 'part'").single() shouldBe 0
                c
                    .longs(
                        "SELECT count(*) FROM graph_edges WHERE from_kind = 'part' OR to_kind = 'part'",
                    ).single() shouldBe
                    0
                // 6 sections + 2 roots
                c.longs("SELECT count(*) FROM graph_nodes WHERE kind = 'unit'").single() shouldBe 8
                for (s in sources) {
                    c
                        .longs(
                            "SELECT count(*) FROM graph_edges WHERE from_kind = 'source' AND from_id = $s AND kind = 'CONTAINS'",
                        ).single() shouldBe
                        4
                }
            }
        }

        test("the V5 seed validates migration Chunks and boot installs the current engine schema") {
            val tx = ExposedTransactor(Database.connect(ds))
            val annotations = ExposedAnnotationAdapter()
            val seed = tx.read { annotations.types().single { it.key == "Chunk" } }
            val payloads =
                ds.connection.use { c ->
                    c.strings("SELECT payload::text FROM annotations WHERE type = 'Chunk' ORDER BY id")
                }
            val seededSchemas = PayloadSchemas()
            payloads.forEach { seededSchemas.violations(seed, it) shouldBe emptyList() }
            seededSchemas.violations(seed, "{}").shouldNotBeEmpty()
            val oversize = """{"strategy":"table-aware","ordinal":0,"oversize":true}"""
            seededSchemas.violations(seed, oversize).shouldNotBeEmpty()

            // V5 is a frozen backfill seed, not the evolving runtime registry.
            // The service upserts the packaged engine schemas at every boot.
            val service =
                AnnotationLoadService(
                    ExposedRelationalAdapter(),
                    annotations,
                    tx,
                    ExposedGraphAdapter(),
                    ExposedConceptAdapter(),
                )
            service.upsertEngineTypes()
            val installed = tx.read { annotations.types().single { it.key == "Chunk" } }
            Json.parseToJsonElement(installed.schemaJson) shouldBe
                Json.parseToJsonElement(EngineTypes.load().single { it.key == "Chunk" }.schemaJson)
            val runtimeSchemas = PayloadSchemas()
            payloads.forEach { runtimeSchemas.violations(installed, it) shouldBe emptyList() }
            runtimeSchemas.violations(installed, oversize) shouldBe emptyList()
            runtimeSchemas.violations(installed, "{}").shouldNotBeEmpty()

            service.upsertEngineTypes()
            tx.read { annotations.types().single { it.key == "Chunk" } } shouldBe installed
            ds.connection.use { c ->
                c.strings("SELECT payload::text FROM annotations WHERE type = 'Chunk' ORDER BY id") shouldBe payloads
            }
        }

        test(
            "the migrated corpus reads back through the adapters: parts by their old ids, active chunks, vectors by unit",
        ) {
            val tx = ExposedTransactor(Database.connect(ds))
            val relational = ExposedRelationalAdapter()
            val annotations = ExposedAnnotationAdapter()
            tx.read {
                val units = relational.unitsOfSource(sources[0])
                units.map { it.kind } shouldContainExactly
                    listOf(UnitKind.DOCUMENT, UnitKind.SECTION, UnitKind.SECTION, UnitKind.SECTION)
                units[0].metadata["title"] shouldBe MetadataSingle("Doc 0")
                @Suppress("DEPRECATION")
                // a v1 citation's id still resolves
                relational.getPart(parts[0][1])!!.contentText shouldBe "second part"
                val chunks =
                    annotations.list(
                        AnnotationFilter(allowedSourceIds = setOf(sources[0]), types = listOf(TypeSelector("Chunk"))),
                        null,
                        50,
                    )
                chunks.annotations.map { it.unitId } shouldContainExactly parts[0]
                chunks.annotations.first().spans shouldContainExactly listOf(SpanRecord(parts[0][0], 0, 12))
                annotations.runState("migration-v5-src-${sources[0]}") shouldBe RunState.ACTIVE

                val query = FloatArray(1536).also { it[4] = 1f } // part 1 of source 1
                val hit = PgVectorAdapter().knn(query, "m", "1", 1, CHUNKS, null, null).single()
                hit.unitId shouldBe parts[1][1]
                hit.sourceId shouldBe sources[1]
                hit.nodeId shouldBe annotations.byUnit(parts[1][1]).single().id
                PgVectorAdapter()
                    .knn(
                        query,
                        "m",
                        "1",
                        3,
                        CHUNKS,
                        setOf(sources[0]),
                        null,
                    ).map { it.sourceId }
                    .toSet() shouldBe
                    setOf(sources[0])
            }
        }

        test("a second run of the script changes nothing (the guards)") {
            fun counts(c: Connection) =
                listOf(
                    "units",
                    "annotations",
                    "doc_vectors",
                    "graph_nodes",
                    "graph_edges",
                    "runs_visibility",
                    "annotation_types",
                ).map { c.longs("SELECT count(*) FROM $it").single() }
            ds.connection.use { c ->
                val before = counts(c)
                DocwhPg.runScript(c, "db/migration/V5__units_annotations.sql")
                counts(c) shouldBe before
            }
        }

        test("superseding one source's migration run leaves the other source's chunks and vectors visible") {
            val tx = ExposedTransactor(Database.connect(ds))
            val annotations = ExposedAnnotationAdapter()
            val vectors = PgVectorAdapter()
            val rechunk = "rechunk-src-${sources[0]}/1"
            val newChunk =
                tx
                    .inTransaction {
                        annotations.load(
                            rechunk,
                            RunState.CANDIDATE,
                            listOf(
                                NewAnnotation(
                                    parts[0][0],
                                    listOf(SpanRecord(parts[0][0], 0, 5)),
                                    "Chunk",
                                    """{"ordinal":0,"strategy":"v2"}""",
                                    "chunker",
                                ),
                            ),
                        )
                    }.single()
            tx.inTransaction { annotations.supersede("migration-v5-src-${sources[0]}", rechunk) }
            tx.read {
                fun activeChunks(source: Long) =
                    annotations
                        .list(
                            AnnotationFilter(allowedSourceIds = setOf(source), types = listOf(TypeSelector("Chunk"))),
                            null,
                            50,
                        ).annotations
                activeChunks(sources[1]).map { it.unitId } shouldContainExactly parts[1]
                activeChunks(sources[0]).map { it.id } shouldContainExactly listOf(newChunk)
                annotations.runState("migration-v5-src-${sources[1]}") shouldBe RunState.ACTIVE

                // source 1's vectors still answer; source 0's migrated ones went with their run
                val beta = FloatArray(1536).also { it[4] = 1f } // part 1 of source 1
                vectors.knn(beta, "m", "1", 1, CHUNKS, setOf(sources[1]), null).single().unitId shouldBe parts[1][1]
                val first = FloatArray(1536).also { it[0] = 1f } // part 0 of source 0
                vectors.knn(first, "m", "1", 3, CHUNKS, setOf(sources[0]), null) shouldBe emptyList()
            }
        }
    })

private val CHUNKS = setOf(org.tatrman.docwh.store.adapters.vector.NodeVectorRecord.CHUNK)
