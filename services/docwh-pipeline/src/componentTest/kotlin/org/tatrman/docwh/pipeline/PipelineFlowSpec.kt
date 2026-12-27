// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.typesafe.config.ConfigFactory
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.pipeline.catalog.LineageRecorder
import org.tatrman.docwh.pipeline.catalog.PostgresAssetCatalog
import org.tatrman.docwh.pipeline.state.Recovery
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.clients.HttpStoreClient
import org.tatrman.docwh.pipeline.clients.MartSync
import org.tatrman.docwh.pipeline.clients.pipelineHttpClient
import org.tatrman.docwh.pipeline.clients.RegistrySync
import org.tatrman.docwh.pipeline.dispatch.CompletionConsumer
import org.tatrman.docwh.pipeline.dispatch.WarehouseReadiness
import org.tatrman.docwh.pipeline.dispatch.WorkItemDispatcher
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.kinds.HostedWorker
import org.tatrman.docwh.pipeline.kinds.SplitKind
import org.tatrman.docwh.pipeline.kinds.hosted
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.operator.Caller
import org.tatrman.docwh.pipeline.operator.JobReadFixture
import org.tatrman.docwh.pipeline.operator.OperationException
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.runs.RunLifecycle
import org.tatrman.docwh.pipeline.v1.JobRequest
import org.tatrman.docwh.pipeline.v1.ListJobsRequest
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.queue.PipelineMetrics
import org.tatrman.docwh.pipeline.stage.SeaweedAssetStore
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.ExposedProcessingState
import org.tatrman.docwh.pipeline.state.JobRow
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.WorkItem
import org.tatrman.pgmq.Pgmq
import org.tatrman.pgmq.Queues
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.core.ResponseBytes
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.tatrman.testkit.containers.withMemoryLimit

/**
 * The processing loop on real Postgres: `postgres:18-alpine` holds a fresh `pipeline` DB (Flyway
 * `db/pipeline` + pgmq 1.13.0) and a fresh catalogue (`db/catalog`) per case; docwh-store is WireMock (the real
 * [HttpStoreClient] on the wire: `GET /sources`, `POST /load/source`, `POST /load/annotations`, `GET /annotations`);
 * the stage is [SeaweedAssetStore] over an in-memory S3 double. A **fake worker** in the spec (Kotlin, [Pgmq] +
 * [DxReadJson], the `WorkItemRoundTripSpec` shape) consumes `work_chunk_recursive`, `work_chunk_sentence`,
 * `work_lemmatize` and posts completions with invented annotation ids, its send and its delete in one transaction;
 * `embed-chunks` runs on a stub hosted kind in this spec.
 */
@Tags("component")
class PipelineFlowSpec :
    StringSpec({
        val pg = PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine")).withMemoryLimit()
        val store = WireMockServer(options().bindAddress("127.0.0.1").dynamicPort())
        val http = pipelineHttpClient() // main's client: compile's gateway client refuses one without HttpTimeout
        val n = AtomicInteger()
        // sheet-001 cuts into 8 sections (the PX golden): a DOCUMENT root at local -1, sections at -2 … -9
        val unitIds = (1..9).associate { "-$it" to 600L + it }
        val sectionIds = (2..9).map { 600L + it }

        beforeSpec {
            pg.start()
            store.start()
            store.stubFor(
                get(
                    urlPathEqualTo("/sources"),
                ).willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("""{"sources":[]}""")),
            )
            store.stubFor(
                post(urlPathEqualTo("/load/source"))
                    .willReturn(
                        aResponse()
                            .withStatus(201)
                            .withHeader("Content-Type", "application/json")
                            .withBody(
                                """{"sourceId":500,"unitIds":{${unitIds.entries.joinToString(
                                    ",",
                                ) { "\"${it.key}\":${it.value}" }}}}""",
                            ),
                    ),
            )
            store.stubFor(
                post(urlPathEqualTo("/load/annotations"))
                    .willReturn(
                        aResponse()
                            .withStatus(
                                201,
                            ).withHeader(
                                "Content-Type",
                                "application/json",
                            ).withBody("""{"ids":[701,702,703,704,705,706,707,708]}"""),
                    ),
            )
            store.stubFor(
                get(
                    urlPathEqualTo("/annotations"),
                ).willReturn(
                    aResponse().withHeader("Content-Type", "application/json").withBody("""{"annotations":[]}"""),
                ),
            )
        }
        afterSpec {
            http.close()
            store.stop()
            pg.stop()
        }
        // each case's two pools, closed after it (they would add up past the container's max_connections)
        val pools = mutableListOf<HikariDataSource>()
        afterTest {
            pools.forEach { it.close() }
            pools.clear()
        }

        fun database(
            name: String,
            schema: String? = null,
            isolation: String? = null,
        ): HikariDataSource {
            pg.createConnection("").use { c -> c.createStatement().use { it.execute("CREATE DATABASE $name") } }
            return HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = pg.jdbcUrl.replace("/${pg.databaseName}", "/$name")
                    username = pg.username
                    password = pg.password
                    maximumPoolSize = 6
                    schema?.let { this.schema = it }
                    isolation?.let { transactionIsolation = it }
                },
            ).also { pools += it }
        }

        /** One case's loop: fresh databases, the real components, driven by hand (no background loops). */
        class Loop(
            val pack: Pack,
            debounce: Duration = Duration.ofSeconds(30),
            registryReady: () -> Boolean = { true },
        ) {
            val id = n.incrementAndGet()
            val pipelineDs = database("pipeline_$id", PIPELINE_SCHEMA).also { migratePipeline(it) }
            val catalogDs =
                database("catalogue_$id").also {
                    Flyway
                        .configure()
                        .dataSource(it)
                        .locations("classpath:db/catalog")
                        .load()
                        .migrate()
                }
            val state = ExposedProcessingState(Database.connect(pipelineDs), pipelineDs)
            val catalog = PostgresAssetCatalog(Database.connect(catalogDs))
            val s3 = memoryS3()
            val stage = SeaweedAssetStore(s3, "docwh-stage")
            val client = HttpStoreClient(http, store.baseUrl(), "svc-token")
            val planner = Planner(pack, client, debounce)
            val dispatcher =
                WorkItemDispatcher(
                    pack,
                    planner,
                    WarehouseReadiness(registryReady),
                    PipelineMetrics(SimpleMeterRegistry()),
                )
            val consumer =
                CompletionConsumer(
                    state,
                    pack,
                    planner,
                    dispatcher,
                    vtSeconds = 2,
                    lineage = LineageRecorder(state, catalog),
                )
            val hosted =
                HostedWorker(
                    state,
                    pack,
                    mapOf(
                        "split" to SplitKind(catalog, stage, client).hosted(),
                        "embed" to HostedKind { i, _ -> HostedResult(done(i)) },
                    ),
                )
            val registration = RegisterAssetService(PackState.Loaded(pack), catalog, stage, state, planner, dispatcher)
            val pgmq = Pgmq(pipelineDs)

            init {
                state.ensureQueues(
                    (pack.feeds.values.flatMap { it.queues() } + hosted.queues() + Queues.DONE).distinct(),
                )
            }

            /** The fake worker: answers each visible work item of the docproc families; its send + delete in ONE transaction. */
            fun work(answer: (WorkItem) -> List<Completion> = { listOf(done(it)) }): Int {
                var handled = 0
                for (f in listOf("chunk-recursive", "chunk-sentence", "lemmatize", "classify-sheet")) {
                    for (q in listOf(Queues.work(f, hi = true), Queues.work(f))) {
                        for (m in pgmq.read(q, 30, 50)) {
                            val item = DxReadJson.decodeFromString(WorkItem.serializer(), m.body)
                            pipelineDs.connection.use { c ->
                                c.autoCommit = false
                                answer(
                                    item,
                                ).forEach {
                                    pgmq.send(
                                        Queues.DONE,
                                        DxJson.encodeToString(Completion.serializer(), it),
                                        conn = c,
                                    )
                                }
                                pgmq.delete(q, m.msgId, c)
                                c.commit()
                            }
                            handled++
                        }
                    }
                }
                return handled
            }

            fun settle() {
                while (hosted.pollOnce() + work() + consumer.pollOnce() > 0) Unit
            }

            fun <T> sql(
                q: String,
                read: (java.sql.ResultSet) -> T,
            ): T =
                pipelineDs.connection.use { c ->
                    c.createStatement().use { st ->
                        st.executeQuery(q).use { rs ->
                            rs.next()
                            read(rs)
                        }
                    }
                }

            fun count(q: String): Long = sql(q) { it.getLong(1) }

            fun stepState(stepId: String): String =
                sql("SELECT state FROM steps WHERE step_id = '$stepId'") { it.getString(1) }
        }

        /** The warehouse holds every run asked about ACTIVE, and split's source (500) and its tree: recovery's reads. */
        fun warehouseHoldsEverything() {
            store.stubFor(
                post(urlPathEqualTo("/runs/states")).willReturn(
                    aResponse()
                        .withHeader(
                            "Content-Type",
                            "application/json",
                        ).withTransformers("response-template")
                        .withBody(
                            """{"runs":[{{#each (jsonPath request.body '$.runIds') as |id|}}{{#if @index}},{{/if}}""" +
                                """{"runId":"{{id}}","state":"ACTIVE"}{{/each}}]}""",
                        ),
                ),
            )
            store.stubFor(
                get(urlPathEqualTo("/sources"))
                    .willReturn(
                        aResponse()
                            .withHeader(
                                "Content-Type",
                                "application/json",
                            ).withBody("""{"sources":[{"id":500}]}"""),
                    ),
            )
            store.stubFor(
                get(urlPathEqualTo("/sources/500/units")).willReturn(
                    aResponse().withHeader("Content-Type", "application/json").withBody(
                        """{"sourceId":500,"units":[{"id":601,"kind":"DOCUMENT"},""" +
                            sectionIds
                                .mapIndexed {
                                    i,
                                    id,
                                    ->
                                    """{"id":$id,"kind":"SECTION","parentId":601,"idx":$i}"""
                                }.joinToString(",") +
                            "]}",
                    ),
                ),
            )
        }

        "(a) RegisterAsset(sheet-001, mini-rag) → plan → split → section steps → embed → PLAN_COMPLETE" {
            val loop = Loop(TestPack.pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            loop.settle()
            loop.sql("SELECT status FROM plans WHERE plan_id = '${asset.planId}'") { it.getString(1) } shouldBe
                "PLAN_COMPLETE"
            // split + 8 sections × (chunk-recursive, chunk-sentence, lemmatize, embed-chunks, classify-sheet), all DONE;
            // the worker's stand-in finds no mention: sheet-mentions × 8 and sheet-item are skipped
            loop.count("SELECT count(*) FROM steps WHERE plan_id = '${asset.planId}'") shouldBe 41 + 9
            loop.count("SELECT count(*) FROM steps WHERE state = 'STEP_DONE'") shouldBe 41
            loop.count("SELECT count(*) FROM steps WHERE state = 'STEP_SKIPPED'") shouldBe 9
            loop.count("SELECT count(*) FROM runs WHERE status = 'SUCCEEDED'") shouldBe 41
            loop.count("SELECT count(*) FROM applied_completions") shouldBe 41
            loop.sql("SELECT document_unit_id FROM plans WHERE plan_id = '${asset.planId}'") { it.getLong(1) } shouldBe
                601
            // the warehouse got the tree with the service bearer, into the document's mart
            store.verify(
                postRequestedFor(urlPathEqualTo("/load/source"))
                    .withHeader("Authorization", equalTo("Bearer svc-token"))
                    .withRequestBody(matchingJsonPath("$.notebookId", equalTo("hartland-public")))
                    .withRequestBody(matchingJsonPath("$.units.length()", equalTo("9"))),
            )
            // every queue drained, nothing archived
            loop.count("SELECT count(*) FROM pgmq.q_done") shouldBe 0
            loop.count("SELECT count(*) FROM pgmq.a_done") shouldBe 0
            loop.catalog
                .document("sheet:HL-1001:en", "1")!!
                .contentSha256.length shouldBe 64
        }

        "(a′) a unit: document embed waits behind the barrier of the section chunks, then runs once" {
            val pack =
                PackLoader.load(
                    TestPack.with("processors/embed-chunks.yaml") {
                        it.replace("unit: section", "unit: document")
                    },
                )
            val loop = Loop(pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            val embed = Planner.stepId(asset.planId, "embed-chunks", StepRow.DOCUMENT)
            while (loop.hosted.pollOnce() + loop.consumer.pollOnce() > 0) Unit
            loop.sql("SELECT remaining FROM steps WHERE step_id = '$embed'") { it.getInt(1) } shouldBe 8
            loop.settle()
            loop.stepState(embed) shouldBe "STEP_DONE"
            loop.count("SELECT count(*) FROM steps WHERE plan_id = '${asset.planId}'") shouldBe 1 + 5 * 8 + 2
            loop.sql("SELECT status FROM plans WHERE plan_id = '${asset.planId}'") { it.getString(1) } shouldBe
                "PLAN_COMPLETE"
        }

        "(b) a crash after the state write, before the commit: nothing visible, redelivered, applied exactly once" {
            var crash = false
            val loop = Loop(TestPack.pack) { if (crash) error("injected crash before commit") else true }
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            while (loop.hosted.pollOnce() + loop.consumer.pollOnce() > 0) Unit
            val chunk = Planner.stepId(asset.planId, "chunk-recursive", StepRow.section(sectionIds.first()))
            loop.work { item -> if (item.stepId == chunk) listOf(done(item)) else emptyList() }
            crash = true // the successor's dispatch throws inside the completion's transaction
            loop.consumer.pollOnce() shouldBe 1
            loop.stepState(chunk) shouldBe "STEP_QUEUED"
            loop.sql("SELECT status FROM runs WHERE run_id = '$chunk/1'") { it.getString(1) } shouldBe ""
            loop.count("SELECT count(*) FROM applied_completions WHERE run_id = '$chunk/1'") shouldBe 0
            loop.count("SELECT count(*) FROM pgmq.q_done") shouldBe 1 // hidden for its vt, not gone
            crash = false
            Thread.sleep(2_500)
            loop.consumer.pollOnce() shouldBe 1
            loop.stepState(chunk) shouldBe "STEP_DONE"
            loop.count("SELECT count(*) FROM pgmq.a_done") shouldBe 0 // nothing archived
            val embed = Planner.stepId(asset.planId, "embed-chunks", StepRow.section(sectionIds.first()))
            loop.count("SELECT count(*) FROM pgmq.q_work_embed_chunks_hi WHERE message->>'stepId' = '$embed'") shouldBe
                1
            loop.count("SELECT count(*) FROM pgmq.q_done") shouldBe 0
        }

        "(c) the worker double-posts a completion: applied once, no double decrement" {
            val pack =
                PackLoader.load(
                    TestPack.with("processors/embed-chunks.yaml") {
                        it.replace("unit: section", "unit: document")
                    },
                )
            val loop = Loop(pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            while (loop.hosted.pollOnce() + loop.consumer.pollOnce() > 0) Unit
            val embed = Planner.stepId(asset.planId, "embed-chunks", StepRow.DOCUMENT)
            val chunk = Planner.stepId(asset.planId, "chunk-recursive", StepRow.section(sectionIds.first()))
            loop.work { item -> if (item.stepId == chunk) listOf(done(item), done(item)) else emptyList() }
            while (loop.consumer.pollOnce() > 0) Unit
            loop.sql("SELECT remaining FROM steps WHERE step_id = '$embed'") { it.getInt(1) } shouldBe 7
            loop.count("SELECT count(*) FROM pgmq.q_done") shouldBe 0
            loop.count("SELECT count(*) FROM pgmq.a_done") shouldBe 0
        }

        "(d) a Completion with no status is failed: the plan untouched, the message left for redelivery" {
            val loop = Loop(TestPack.pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            while (loop.hosted.pollOnce() + loop.consumer.pollOnce() > 0) Unit
            val chunk = Planner.stepId(asset.planId, "chunk-recursive", StepRow.section(sectionIds.first()))
            loop.pgmq.send(Queues.DONE, """{"runId":"$chunk/1","stepId":"$chunk","annotationIds":[9]}""")
            loop.consumer.pollOnce() shouldBe 1
            loop.stepState(chunk) shouldBe "STEP_QUEUED"
            loop.sql("SELECT status FROM runs WHERE run_id = '$chunk/1'") { it.getString(1) } shouldBe ""
            loop.sql("SELECT read_ct FROM pgmq.q_done") { it.getInt(1) } shouldBe 1
        }

        "(f) a send inside a rolled-back state transaction never happened (pgmq on the transaction's connection)" {
            val loop = Loop(TestPack.pack)
            val q = Queues.work("split", hi = true)
            runCatching {
                loop.state.tx {
                    send(q, """{"probe":1}""")
                    error("rollback")
                }
            }.isFailure shouldBe true
            // the rows, not total_messages: that is the msg-id sequence, which a rollback does not rewind
            loop.count("SELECT count(*) FROM pgmq.q_work_split_hi") shouldBe 0
            loop.state.tx { send(q, """{"probe":2}""") }
            loop.count("SELECT count(*) FROM pgmq.q_work_split_hi") shouldBe 1
        }

        "(e) registering the same document twice makes one plan, one split" {
            val loop = Loop(TestPack.pack)
            val first = loop.registration.register(Registrations.of("sheet-001.en"))
            val second = loop.registration.register(Registrations.of("sheet-001.en"))
            second.planId shouldBe first.planId
            loop.count("SELECT count(*) FROM plans") shouldBe 1
            loop.count("SELECT count(*) FROM documents") shouldBe 1
            loop.pgmq.metrics(Queues.work("split", hi = true)).totalMessages shouldBe 1
            loop.catalog.list() shouldHaveSize 1
            // the asset-content door's by-key read, on the real catalogue
            loop.catalog.byRef(first.assetRef)?.id shouldBe first.id
            loop.catalog.byRef("mini-rag/no-such-key") shouldBe null
        }

        "(g) two concurrent registrations of one version make one plan, one split" {
            val loop = Loop(TestPack.pack)
            val req = Registrations.of("sheet-001.en")
            val target = Planner.documentPlanId(req.document.documentId, req.document.version, Planner.LIVE_GENERATION)
            // both registrations read "no plan yet" before either writes one
            val barrier = CyclicBarrier(2)
            val waited = ConcurrentHashMap.newKeySet<Thread>()
            val racing =
                InterceptedState(loop.state) { tx ->
                    object : StateTx by tx {
                        override fun plan(planId: String): PlanRow? =
                            tx.plan(planId).also {
                                if (it == null && planId == target && waited.add(Thread.currentThread())) {
                                    barrier.await(10, TimeUnit.SECONDS)
                                }
                            }
                    }
                }
            val registration =
                RegisterAssetService(
                    PackState.Loaded(loop.pack),
                    loop.catalog,
                    loop.stage,
                    racing,
                    loop.planner,
                    loop.dispatcher,
                )
            val pool = Executors.newFixedThreadPool(2)
            val answers = (1..2).map { pool.submit<org.tatrman.docwh.pipeline.v1.Asset> { registration.register(req) } }
            val planIds = answers.map { it.get(30, TimeUnit.SECONDS).planId }
            pool.shutdown()
            waited.size shouldBe 2
            planIds.distinct() shouldBe listOf(target)
            loop.count("SELECT count(*) FROM plans") shouldBe 1
            loop.count("SELECT count(*) FROM steps WHERE plan_id = '$target'") shouldBe 8
            loop.count("SELECT count(*) FROM pgmq.q_work_split_hi") shouldBe 1
        }

        "(h) a document registered while its subject's round is dispatched opens the next round" {
            val loop = Loop(TestPack.pack, debounce = Duration.ZERO)
            val one = loop.registration.register(Registrations.of("review-001.en"))
            // own steps done by hand (the race is the subject's, not the document's)
            loop.sql("UPDATE steps SET state = 'STEP_DONE' WHERE plan_id = '${one.planId}' RETURNING 1") { }
            loop.sql(
                "UPDATE plans SET source_id = 500, document_unit_id = 601 WHERE plan_id = '${one.planId}' RETURNING 1",
            ) { }
            // the tick holds round 1's lock from its decision to its commit; it stops after sending the work item
            val sent = CountDownLatch(1)
            val release = CountDownLatch(1)
            val consolidateHi = Queues.work("consolidate-review", hi = true)
            val held =
                InterceptedState(loop.state) { tx ->
                    object : StateTx by tx {
                        override fun send(
                            queue: String,
                            json: String,
                        ): Long =
                            tx.send(queue, json).also {
                                if (queue == consolidateHi) {
                                    sent.countDown()
                                    release.await(30, TimeUnit.SECONDS)
                                }
                            }
                    }
                }
            val pool = Executors.newFixedThreadPool(2)
            val tick = pool.submit { loop.dispatcher.tick(held) }
            sent.await(30, TimeUnit.SECONDS) shouldBe true
            val three =
                pool.submit<org.tatrman.docwh.pipeline.v1.Asset> {
                    loop.registration.register(
                        Registrations.of("review-002.cs") {
                            document =
                                document
                                    .toBuilder()
                                    .setSubjectId("HL-1001")
                                    .setDocumentId("review-003")
                                    .build()
                        },
                    )
                }
            // the registration is waiting on round 1's lock: let the tick commit
            val deadline = System.nanoTime() + 30_000_000_000L
            while (loop.count("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") == 0L) {
                check(System.nanoTime() < deadline) { "the registration never waited on the round's lock" }
                Thread.sleep(20)
            }
            release.countDown()
            tick.get(30, TimeUnit.SECONDS)
            three.get(30, TimeUnit.SECONDS)
            pool.shutdown()
            val round1 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
            val round2 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 2)
            loop.stepState(Planner.stepId(round1, "consolidate-review", StepRow.subject("HL-1001"))) shouldBe
                "STEP_QUEUED"
            loop.count("SELECT count(*) FROM plans WHERE kind = 'subject'") shouldBe 2
            loop.stepState(Planner.stepId(round2, "consolidate-review", StepRow.subject("HL-1001"))) shouldBe
                "STEP_WAITING"
        }

        "(i) a bump of chunk-recursive re-runs the documents as CANDIDATEs (lo lane), and PromoteJob flips them" {
            store.stubFor(
                post(urlPathEqualTo("/runs/states"))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("""{"runs":[]}""")),
            )
            store.stubFor(
                post(urlPathEqualTo("/load/supersede"))
                    .willReturn(
                        aResponse().withHeader("Content-Type", "application/json").withBody("""{"newRunId":"x"}"""),
                    ),
            )
            val loop = Loop(TestPack.pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            loop.settle()
            // the pack reload: chunk-recursive v2 over the same state
            val v2 =
                PackLoader.load(
                    TestPack.with("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") },
                )
            val planner = Planner(v2, loop.client)
            val dispatcher = WorkItemDispatcher(v2, planner, WarehouseReadiness.READY)
            val consumer = CompletionConsumer(loop.state, v2, planner, dispatcher, vtSeconds = 2)
            val hosted = HostedWorker(loop.state, v2, mapOf("embed" to HostedKind { i, _ -> HostedResult(done(i)) }))
            val lifecycle =
                org.tatrman.docwh.pipeline.runs.RunLifecycle(
                    v2,
                    planner,
                    dispatcher,
                    loop.state,
                    loop.client,
                )
            val detected = lifecycle.detectChanges()
            detected.map { it.family to it.status.name } shouldBe listOf("chunk-recursive" to "JOB_ESTIMATED")
            val job = lifecycle.approve(detected.single().jobId)
            job.status.name shouldBe "JOB_RUNNING"
            val g1 = Planner.documentPlanId("sheet:HL-1001:en", "1", job.generation)
            // split, chunk-sentence, lemmatize and the item steps are reused; chunk-recursive and embed-chunks re-run
            loop.count("SELECT count(*) FROM steps WHERE plan_id = '$g1' AND reused") shouldBe 1 + 4 * 8 + 1
            loop.count("SELECT count(*) FROM pgmq.q_work_chunk_recursive") shouldBe 8
            loop.count("SELECT count(*) FROM pgmq.q_work_chunk_recursive_hi") shouldBe 0
            loop.sql("SELECT rerun FROM plans WHERE plan_id = '$g1'") { it.getString(1) } shouldBe
                "{chunk-recursive,embed-chunks}"
            while (hosted.pollOnce() + loop.work() + consumer.pollOnce() > 0) Unit
            loop.sql("SELECT status FROM plans WHERE plan_id = '$g1'") { it.getString(1) } shouldBe "PLAN_COMPLETE"
            loop.count("SELECT count(*) FROM runs WHERE plan_id = '$g1' AND visibility = 'CANDIDATE'") shouldBe 16

            val promoted = lifecycle.promoteJob(job.jobId)
            promoted.status.name shouldBe "JOB_PROMOTED"
            promoted.done shouldBe 1
            store.verify(16, postRequestedFor(urlPathEqualTo("/load/supersede")))
            loop.count("SELECT count(*) FROM runs WHERE plan_id = '$g1' AND visibility = 'ACTIVE'") shouldBe 16
            loop.count(
                "SELECT count(*) FROM runs WHERE plan_id = '${asset.planId}' AND superseded_by IS NOT NULL",
            ) shouldBe
                16
            loop.count(
                "SELECT count(*) FROM steps WHERE plan_id = '${asset.planId}' AND state = 'STEP_SUPERSEDED'",
            ) shouldBe
                16
            loop.sql(
                "SELECT plan_id FROM documents WHERE document_id = 'sheet:HL-1001:en'",
            ) { it.getString(1) } shouldBe
                g1
            loop.sql("SELECT status FROM reprocessing_jobs WHERE job_id = '${job.jobId}'") { it.getString(1) } shouldBe
                "JOB_PROMOTED"
        }

        "(i2) an abort removes the messages nobody reads, leaves a read one, and does not deadlock with a completion" {
            val loop = Loop(TestPack.pack)
            loop.registration.register(Registrations.of("sheet-001.en"))
            loop.settle()
            val v2 =
                PackLoader.load(
                    TestPack.with("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") },
                )
            val planner = Planner(v2, loop.client)
            val dispatcher = WorkItemDispatcher(v2, planner, WarehouseReadiness.READY)
            val lifecycle = RunLifecycle(v2, planner, dispatcher, loop.state, loop.client)
            val job = lifecycle.approve(lifecycle.detectChanges().single().jobId)
            val g1 = Planner.documentPlanId("sheet:HL-1001:en", "1", job.generation)
            val queue = Queues.work("chunk-recursive")
            loop.count("SELECT count(*) FROM pgmq.q_work_chunk_recursive") shouldBe 8
            loop.pgmq.read(queue, 60, 1) shouldHaveSize 1 // a worker holds one
            loop.pgmq.read(queue, 0, 2) shouldHaveSize 2 // two were read before, and are visible again

            // a completion's order: the plan's lock, then a read of the job — while the abort waits for that plan
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val completion =
                Executors.newSingleThreadExecutor().submit<String> {
                    loop.state.tx {
                        lockPlan(g1)
                        locked.countDown()
                        release.await(20, TimeUnit.SECONDS)
                        jobOfGeneration(job.generation)!!.status.name
                    }
                }
            locked.await(20, TimeUnit.SECONDS) shouldBe true
            val abort = Executors.newSingleThreadExecutor().submit<JobRow> { lifecycle.abort(job.jobId) }
            while (loop.state.tx { job(job.jobId)!!.status } != JobStatus.JOB_ABORTED) Thread.sleep(20)
            Thread.sleep(300)
            abort.isDone shouldBe false // it waits for the plan
            loop.count("SELECT count(*) FROM pgmq.q_work_chunk_recursive") shouldBe 8
            release.countDown()
            completion.get(20, TimeUnit.SECONDS) shouldBe "JOB_ABORTED"
            abort.get(20, TimeUnit.SECONDS).detail shouldContain
                "15 steps cancelled (2 read before, whose runs may still go on), 1 held by a worker"
            loop.count("SELECT count(*) FROM pgmq.q_work_chunk_recursive") shouldBe 1
            loop.count("SELECT count(*) FROM steps WHERE plan_id = '$g1' AND state = 'STEP_QUEUED'") shouldBe 1
            loop.count("SELECT count(*) FROM runs WHERE plan_id = '$g1' AND status = ''") shouldBe 1

            // a read in progress wins over the delete: the row it locked, its vt moved on, stays
            loop.sql("SELECT pgmq.set_vt('work_chunk_recursive', msg_id, 0) FROM pgmq.q_work_chunk_recursive") { }
            val runId = loop.sql("SELECT message->>'runId' FROM pgmq.q_work_chunk_recursive") { it.getString(1) }
            loop.pipelineDs.connection.use { c ->
                c.autoCommit = false
                loop.pgmq.read(queue, 60, 1, c) shouldHaveSize 1
                val delete =
                    Executors.newSingleThreadExecutor().submit<Map<String, Int>> {
                        loop.state.tx { deleteUnheld(queue, listOf(runId)) }
                    }
                Thread.sleep(300)
                delete.isDone shouldBe false
                c.commit()
                delete.get(20, TimeUnit.SECONDS) shouldBe emptyMap()
            }
            loop.count("SELECT count(*) FROM pgmq.q_work_chunk_recursive") shouldBe 1
        }

        "(j) the pipeline schema dropped mid-flow — recovery replays the warehouse's runs, the plan ends" {
            val loop = Loop(TestPack.pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            while (loop.hosted.pollOnce() + loop.consumer.pollOnce() > 0) Unit
            // chunk-recursive answered for every section; nothing else yet
            loop.work { item -> if (item.family == "chunk-recursive") listOf(done(item)) else emptyList() }
            while (loop.consumer.pollOnce() > 0) Unit
            val answered = loop.count("SELECT count(*) FROM runs WHERE status = 'SUCCEEDED'")
            answered shouldBe 1L + sectionIds.size
            warehouseHoldsEverything()
            // the loss: the pipeline DB's own schema and its queues
            loop.pipelineDs.connection.use { c ->
                c.createStatement().use {
                    it.execute("DROP SCHEMA pipeline CASCADE")
                    it.execute("DROP SCHEMA pgmq CASCADE")
                }
            }
            migratePipeline(loop.pipelineDs)
            loop.state.ensureQueues(
                (
                    TestPack.pack.feeds.values
                        .flatMap { it.queues() } + loop.hosted.queues() +
                        Queues.DONE
                ).distinct(),
            )
            loop.count("SELECT count(*) FROM steps") shouldBe 0
            val report =
                Recovery(
                    TestPack.pack,
                    loop.planner,
                    loop.dispatcher,
                    loop.state,
                    loop.client,
                    loop.catalog,
                ).run()
            report.planned shouldBe 1
            report.replayed shouldBe 1 + sectionIds.size
            loop.count("SELECT count(*) FROM pgmq.q_work_chunk_recursive_hi") shouldBe 0 // replayed, not re-run
            loop.count("SELECT count(*) FROM pgmq.q_work_lemmatize_hi") shouldBe sectionIds.size.toLong()
            loop.settle()
            loop.sql("SELECT status FROM plans WHERE plan_id = '${asset.planId}'") { it.getString(1) } shouldBe
                "PLAN_COMPLETE"
            loop.count("SELECT count(*) FROM runs WHERE worker = 'recovered'") shouldBe 1L + sectionIds.size
        }

        "(k) only the pipeline schema dropped — migrate succeeds over the live queues, recovery runs" {
            val loop = Loop(TestPack.pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            while (loop.hosted.pollOnce() + loop.consumer.pollOnce() > 0) Unit
            val waiting = loop.count("SELECT count(*) FROM pgmq.q_work_lemmatize_hi")
            waiting shouldBe sectionIds.size.toLong()
            warehouseHoldsEverything()
            loop.pipelineDs.connection.use { c ->
                c.createStatement().use { it.execute("DROP SCHEMA pipeline CASCADE") }
            }
            // one history used to hold pgmq's install too: an empty pipeline history ran V2 again → CREATE TYPE failed
            migratePipeline(loop.pipelineDs)
            loop.count("SELECT count(*) FROM steps") shouldBe 0
            loop.count("SELECT count(*) FROM pgmq.q_work_lemmatize_hi") shouldBe waiting
            loop.count("SELECT count(*) FROM pgmq.flyway_pgmq_history WHERE success") shouldBe
                loop.count("SELECT count(*) FROM pgmq.flyway_pgmq_history")
            val report =
                Recovery(
                    TestPack.pack,
                    loop.planner,
                    loop.dispatcher,
                    loop.state,
                    loop.client,
                    loop.catalog,
                ).run()
            report.planned shouldBe 1
            report.replayed shouldBe 1 // the split; the section steps never answered are dispatched again
            loop.settle()
            loop.sql("SELECT status FROM plans WHERE plan_id = '${asset.planId}'") { it.getString(1) } shouldBe
                "PLAN_COMPLETE"
            // and a second boot finds both histories current
            migratePipeline(loop.pipelineDs)
        }

        "(l) a registration that waited on a closed round never resets the round opened meanwhile" {
            val loop = Loop(TestPack.pack, debounce = Duration.ZERO)
            val one = loop.registration.register(Registrations.of("review-001.en"))
            loop.sql("UPDATE steps SET state = 'STEP_DONE' WHERE plan_id = '${one.planId}' RETURNING 1") { }
            loop.sql(
                "UPDATE plans SET source_id = 500, document_unit_id = 601 WHERE plan_id = '${one.planId}' RETURNING 1",
            ) { }
            loop.dispatcher.tick(loop.state) // round 1 dispatched: closed
            val round1 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
            val round2 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 2)
            val round2Consolidate = Planner.stepId(round2, "consolidate-review", StepRow.subject("HL-1001"))
            loop.stepState(Planner.stepId(round1, "consolidate-review", StepRow.subject("HL-1001"))) shouldBe
                "STEP_QUEUED"
            // both registrations read the rounds ([round 1]) before either locks it; the second to get round 1's lock
            // (after the first committed round 2) is held there while round 2 moves on, as a dispatch would move it
            val barrier = CyclicBarrier(2)
            val waited = ConcurrentHashMap.newKeySet<Thread>()
            val acquired =
                java.util.concurrent.atomic
                    .AtomicInteger()
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val racing =
                InterceptedState(loop.state) { tx ->
                    object : StateTx by tx {
                        override fun plansOfSubject(
                            subjectId: String,
                            generation: String,
                            kind: String,
                        ): List<PlanRow> =
                            tx.plansOfSubject(subjectId, generation, kind).also {
                                if (kind == PlanRow.KIND_SUBJECT && waited.add(Thread.currentThread())) {
                                    barrier.await(10, TimeUnit.SECONDS)
                                }
                            }

                        override fun lockPlan(planId: String): PlanRow? =
                            tx.lockPlan(planId).also {
                                if (planId == round1 && acquired.incrementAndGet() == 2) {
                                    held.countDown()
                                    release.await(30, TimeUnit.SECONDS)
                                }
                            }
                    }
                }
            val registration =
                RegisterAssetService(
                    PackState.Loaded(loop.pack),
                    loop.catalog,
                    loop.stage,
                    racing,
                    loop.planner,
                    loop.dispatcher,
                )
            val pool = Executors.newFixedThreadPool(2)
            val answers =
                listOf("review-002", "review-003").map { id ->
                    pool.submit<org.tatrman.docwh.pipeline.v1.Asset> {
                        registration.register(
                            Registrations.of("review-002.cs") {
                                document =
                                    document
                                        .toBuilder()
                                        .setSubjectId("HL-1001")
                                        .setDocumentId(id)
                                        .build()
                            },
                        )
                    }
                }
            held.await(30, TimeUnit.SECONDS) shouldBe true
            loop.stepState(round2Consolidate) shouldBe "STEP_WAITING"
            loop.sql("UPDATE steps SET state = 'STEP_QUEUED' WHERE step_id = '$round2Consolidate' RETURNING 1") { }
            release.countDown()
            answers.forEach { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            waited.size shouldBe 2
            // round 2 is the first registration's, untouched (a stale "round 2" upserted over it used to reset it);
            // the second found it closed and opened round 3
            loop.stepState(round2Consolidate) shouldBe "STEP_QUEUED"
            loop.count("SELECT count(*) FROM plans WHERE kind = 'subject'") shouldBe 3
        }

        "(m) two approvals over one document at one moment — one approves, the other job/overlap" {
            val loop = Loop(TestPack.pack)
            loop.registration.register(Registrations.of("sheet-001.en"))
            loop.settle()
            // boot 1: chunk-recursive v2 → J1; boot 2, before J1 is approved, also chunk-sentence v2 → J2: both ESTIMATED
            val one =
                PackLoader.load(
                    TestPack.with("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") },
                )
            val both =
                PackLoader.load(
                    TestPack
                        .copy()
                        .edit("processors/chunk-recursive.yaml") { it.replace("version: 1", "version: 2") }
                        .edit("processors/chunk-sentence.yaml") { it.replace("version: 1", "version: 2") },
                )
            // each approval, having read the other job, waits (3 s at most) for the other to read it too before it
            // writes: without one lock over approvals, both read the other ESTIMATED and both approve
            val arrived = CountDownLatch(2)
            val racing =
                InterceptedState(loop.state) { tx ->
                    object : StateTx by tx {
                        override fun putJob(j: org.tatrman.docwh.pipeline.state.JobRow) {
                            if (j.status == org.tatrman.docwh.pipeline.v1.JobStatus.JOB_APPROVED) {
                                arrived.countDown()
                                arrived.await(3, TimeUnit.SECONDS)
                            }
                            tx.putJob(j)
                        }
                    }
                }

            fun lifecycle(pack: Pack): org.tatrman.docwh.pipeline.runs.RunLifecycle {
                val planner = Planner(pack, loop.client)
                return org.tatrman.docwh.pipeline.runs.RunLifecycle(
                    pack,
                    planner,
                    WorkItemDispatcher(pack, planner, WarehouseReadiness.READY),
                    racing,
                    loop.client,
                )
            }
            val (first, second) = lifecycle(one) to lifecycle(both)
            val j1 = first.detectChanges().single()
            val j2 = second.detectChanges().single()
            val pool = Executors.newFixedThreadPool(2)
            val answers =
                listOf(first to j1, second to j2).map { (lc, j) ->
                    pool.submit<Result<String>> { runCatching { lc.approve(j.jobId).generation } }
                }
            val results = answers.map { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            results.mapNotNull { it.getOrNull() } shouldBe listOf("g1")
            results
                .mapNotNull { it.exceptionOrNull() as? org.tatrman.docwh.pipeline.runs.LifecycleException }
                .map { it.slug } shouldBe listOf("job/overlap")
            loop.count(
                "SELECT count(*) FROM reprocessing_jobs WHERE status = 'JOB_ESTIMATED' AND generation = ''",
            ) shouldBe
                1
        }

        "(n) main's wiring — types SYNCED, marts PENDING: split held until the marts sync" {
            val id = n.incrementAndGet()
            val pipelineDs = database("pipeline_$id") // startProcessing migrates it
            val catalogDs =
                database("catalogue_$id").also {
                    Flyway
                        .configure()
                        .dataSource(it)
                        .locations("classpath:db/catalog")
                        .load()
                        .migrate()
                }
            store.stubFor(post(urlPathEqualTo("/load/types")).willReturn(aResponse().withStatus(200).withBody("{}")))
            store.stubFor(get(urlPathMatching("/notebooks/[^/]+")).willReturn(aResponse().withBody("{}")))
            store.stubFor(
                put(urlPathMatching("/notebooks/[^/]+/retrievalProfile")).willReturn(aResponse().withBody("{}")),
            )
            val types = RegistrySync(http, store.baseUrl(), "svc-token")
            types.syncOnce(TestPack.pack.registry) shouldBe true
            val marts = MartSync(http, store.baseUrl(), "svc-token", TestPack.pack.name) // PENDING until synced below
            val s3 = memoryS3()
            val config =
                ConfigFactory.parseMap(
                    mapOf(
                        "docwh.pipeline.pipeline.db.url" to pg.jdbcUrl.replace("/${pg.databaseName}", "/pipeline_$id"),
                        "docwh.pipeline.pipeline.db.user" to pg.username,
                        "docwh.pipeline.pipeline.db.password" to pg.password,
                        "docwh.pipeline.store.service-token" to "svc-token",
                    ),
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val wiring =
                    wire(
                        config,
                        PackState.Loaded(TestPack.pack),
                        types,
                        marts,
                        http,
                        store.baseUrl(),
                        PostgresAssetCatalog(Database.connect(catalogDs)),
                        Stage(SeaweedAssetStore(s3, "docwh-stage"), s3, null),
                        SimpleMeterRegistry(),
                        scope,
                    )
                wiring.processingFailure shouldBe null
                val processing = wiring.processing!!
                val asset = wiring.registration!!.register(Registrations.of("sheet-001.en"))
                asset.messagesList.map { it.code } shouldBe listOf("asset/marts-pending")
                val split = Planner.stepId(asset.planId, "split", StepRow.DOCUMENT)

                // the work items ever sent to split's queues (pgmq's total_messages is the msg-id sequence)
                fun sent(): Long =
                    listOf(Queues.work("split", hi = true), Queues.work("split")).sumOf { q ->
                        pipelineDs.connection.use { c ->
                            c.createStatement().use { st ->
                                st.executeQuery("SELECT total_messages FROM pgmq.metrics('$q')").use { rs ->
                                    rs.next()
                                    rs.getLong(1)
                                }
                            }
                        }
                    }
                sent() shouldBe 0
                processing.dispatcher.tick(processing.state)
                sent() shouldBe 0
                processing.state.tx { step(split) }!!.state shouldBe StepState.STEP_READY

                marts.syncOnce(TestPack.pack.marts) shouldBe true
                processing.dispatcher.tick(processing.state)
                sent() shouldBe 1
            } finally {
                scope.cancel()
            }
        }

        "real persistence: whole-job visibility, subject members, filter before limit and unchanged rows" {
            val loop = Loop(TestPack.pack)
            val f = JobReadFixture(loop.state, loop.catalog)
            val ops =
                Operations(
                    PackState.Loaded(loop.pack),
                    loop.catalog,
                    null,
                    loop.state,
                    RunLifecycle(loop.pack, loop.planner, loop.dispatcher, loop.state, loop.client),
                )
            f.document("a", "visible")
            f.document("b", "hidden")
            f.plan("member-a", "a")
            f.plan("member-b", "b")
            f.plan("subject-plan", "", kind = PlanRow.KIND_SUBJECT)
            f.job("job-old", listOf("a" to "v1"))
            f.job("job-new", listOf("a" to "v1"), 1)
            f.job("job-hidden", listOf("b" to "v1"), 2)
            f.job("job-mixed", listOf("a" to "v1", "b" to "v1"), 3)
            f.job("job-subject", listOf("a" to "v1"), 4, "subject-plan")
            f.job("job-empty", emptyList(), 5)
            val beforeJobs = loop.state.tx { jobs(100) }
            val beforeAffected = beforeJobs.associate { it.changeId to loop.state.tx { affected(it.changeId) } }
            val caller = Caller("reader", true, { it == "visible" })
            val one = ListJobsRequest.newBuilder().setLimit(1).build()
            ops.listJobs(caller, one).jobsList.map { it.jobId } shouldBe listOf("job-new")
            ops.listJobs(caller, ListJobsRequest.getDefaultInstance()).jobsList.map { it.jobId } shouldBe
                listOf("job-new", "job-old")
            for (id in listOf("job-hidden", "job-mixed", "job-subject", "job-empty", "missing")) {
                val req = JobRequest.newBuilder().setJobId(id).build()
                shouldThrow<OperationException> { ops.getJob(caller, req) }.slug shouldBe "job/not-found"
                shouldThrow<OperationException> { ops.getAffectedSet(caller, req) }.slug shouldBe "job/not-found"
            }
            val req = JobRequest.newBuilder().setJobId("job-new").build()
            ops.getJob(caller, req) shouldBe ops.getJob(Caller.INTERNAL, req)
            ops.getAffectedSet(caller, req) shouldBe ops.getAffectedSet(Caller.INTERNAL, req)
            ops.listJobs(Caller.INTERNAL, ListJobsRequest.getDefaultInstance()).jobsCount shouldBe 6
            loop.state.tx { jobs(100) } shouldBe beforeJobs
            beforeAffected.forEach { (id, rows) -> loop.state.tx { affected(id) } shouldBe rows }
            f.job("job-tie", listOf("a" to "v1"), 1)
            ops.listJobs(caller, ListJobsRequest.newBuilder().setLimit(1).build()).jobsList.map { it.jobId } shouldBe
                listOf("job-tie")
            ops.listJobs(caller, ListJobsRequest.newBuilder().setLimit(2).build()).jobsList.map { it.jobId } shouldBe
                listOf("job-tie", "job-new")
        }

        "a blocked ACL lookup holds no pipeline connection and does not stall processing" {
            val loop = Loop(TestPack.pack)
            val f = JobReadFixture(loop.state, loop.catalog)
            f.document("a", "visible")
            f.job("job-a", listOf("a" to "v1"))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            val caller =
                Caller("reader", true, {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS) shouldBe true
                    true
                })
            val ops =
                Operations(
                    PackState.Loaded(loop.pack),
                    loop.catalog,
                    null,
                    loop.state,
                    RunLifecycle(loop.pack, loop.planner, loop.dispatcher, loop.state, loop.client),
                )
            try {
                val read =
                    executor.submit<org.tatrman.docwh.pipeline.v1.ReprocessingJob> {
                        ops.getJob(caller, JobRequest.newBuilder().setJobId("job-a").build())
                    }
                entered.await(10, TimeUnit.SECONDS) shouldBe true
                loop.pipelineDs.hikariPoolMXBean.activeConnections shouldBe 0
                executor.submit<JobRow?> { loop.state.tx { job("job-a") } }.get(2, TimeUnit.SECONDS)?.jobId shouldBe
                    "job-a"
                release.countDown()
                read.get(10, TimeUnit.SECONDS).jobId shouldBe "job-a"
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }

        "catalogue changes after the pipeline snapshot cannot replace an authorized exact version" {
            val loop = Loop(TestPack.pack)
            val f = JobReadFixture(loop.state, loop.catalog)
            f.document("a", "visible")
            f.job("job-a", listOf("a" to "v1"))
            val original = loop.catalog.document("a", "v1")!!
            val state =
                object : ProcessingState by loop.state {
                    override fun <T> readSnapshot(block: StateTx.() -> T): T {
                        val result = loop.state.readSnapshot(block)
                        // A different database/pool commits after the state snapshot closes. Neither new versions nor
                        // an attempted replacement of an existing version may change the captured authorization key.
                        f.document("a", "hidden", "v2")
                        val document =
                            original.document
                                .toBuilder()
                                .setContext(
                                    original.document.context
                                        .toBuilder()
                                        .clearMarts()
                                        .addMarts("hidden"),
                                ).build()
                        val asset = loop.catalog.get(original.assetId)!!
                        loop.catalog.register(asset, original.copy(document = document)) shouldBe false
                        return result
                    }
                }
            val ops =
                Operations(
                    PackState.Loaded(loop.pack),
                    loop.catalog,
                    null,
                    state,
                    RunLifecycle(loop.pack, loop.planner, loop.dispatcher, loop.state, loop.client),
                )
            val caller = Caller("reader", true, { it == "visible" })
            ops.getJob(caller, JobRequest.newBuilder().setJobId("job-a").build()).documents shouldBe 73
            loop.catalog
                .document("a", "v1")!!
                .document.context.martsList shouldBe listOf("visible")
            loop.catalog
                .document("a", "v2")!!
                .document.context.martsList shouldBe listOf("hidden")
        }

        "real persistence: concurrent job and affected changes cannot split authorization from serialization" {
            val loop = Loop(TestPack.pack)
            val f = JobReadFixture(loop.state, loop.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            val executor = Executors.newSingleThreadExecutor()
            try {
                for ((index, mode) in listOf("detail", "affected", "list").withIndex()) {
                    val original = f.job("job-$mode", listOf("a" to "v1"), index.toLong())
                    var committed = false
                    val state =
                        object : ProcessingState by loop.state {
                            override fun <T> readSnapshot(block: StateTx.() -> T): T =
                                loop.state.readSnapshot {
                                    val snapshot = this
                                    block(
                                        object : StateTx by snapshot {
                                            override fun affected(changeId: String): List<AffectedRow> {
                                                if (changeId == original.changeId && !committed) {
                                                    // The job query has established the snapshot. Another connection now changes
                                                    // both the job body and membership before authorization reads that membership.
                                                    executor
                                                        .submit {
                                                            loop.state.tx {
                                                                putJob(
                                                                    original.copy(
                                                                        documents = 999,
                                                                        detail = "concurrent hidden detail",
                                                                    ),
                                                                )
                                                                putAffected(
                                                                    AffectedRow(
                                                                        changeId,
                                                                        "family",
                                                                        "hash",
                                                                        "b",
                                                                        "v1",
                                                                    ),
                                                                )
                                                            }
                                                        }.get(10, TimeUnit.SECONDS)
                                                    committed = true
                                                }
                                                return snapshot.affected(changeId)
                                            }
                                        },
                                    )
                                }
                        }
                    val ops =
                        Operations(
                            PackState.Loaded(loop.pack),
                            loop.catalog,
                            null,
                            state,
                            RunLifecycle(loop.pack, loop.planner, loop.dispatcher, loop.state, loop.client),
                        )
                    val caller = Caller("reader", true, { it == "visible" })
                    val req = JobRequest.newBuilder().setJobId(original.jobId).build()
                    when (mode) {
                        "affected" -> ops.getAffectedSet(caller, req).documentIdsList shouldBe listOf("a")
                        "detail" -> ops.getJob(caller, req).documents shouldBe 73
                        else ->
                            ops
                                .listJobs(caller, ListJobsRequest.newBuilder().setLimit(1).build())
                                .jobsList
                                .map { it.jobId } shouldBe listOf(original.jobId)
                    }
                    committed shouldBe true
                    shouldThrow<OperationException> { ops.getJob(caller, req) }.slug shouldBe "job/not-found"
                }
                // Job snapshots must not change the isolation used by lifecycle writers.
                loop.state.tx { lockApprovals() }
            } finally {
                executor.shutdownNow()
            }
        }

        "(o) a pool at REPEATABLE READ — the state's transactions still run READ COMMITTED" {
            val id = n.incrementAndGet()
            val ds =
                database("pipeline_$id", PIPELINE_SCHEMA, isolation = "TRANSACTION_REPEATABLE_READ").also {
                    migratePipeline(it)
                }
            // the pool hands out REPEATABLE READ connections: what a DataSource-adopted level would give the state
            ds.connection.use { it.transactionIsolation shouldBe java.sql.Connection.TRANSACTION_REPEATABLE_READ }
            val state = ExposedProcessingState(Database.connect(ds), ds)
            // the approvals lock checks its level: pinned, it passes; adopted from the pool, it would refuse
            state.tx { lockApprovals() }
        }

        "(q) V6's run_sections takes docproc's stage, read and delete as it sends them" {
            val id = n.incrementAndGet()
            val ds = database("pipeline_$id", PIPELINE_SCHEMA).also { migratePipeline(it) }
            // ttr-server workers/worker-docproc/src/docproc/runtime/runner.py: `_stage`, `_staged`, `_complete`
            val stage =
                "INSERT INTO pipeline.run_sections(run_id, sections, completion) VALUES (?, ?::jsonb, ?::jsonb) " +
                    "ON CONFLICT (run_id) DO UPDATE SET sections = EXCLUDED.sections, completion = EXCLUDED.completion"
            ds.connection.use { c ->
                listOf("""{"decisions":{"annotationIds":[1]}}""", """{"decisions":{"annotationIds":[2]}}""").forEach {
                    c.prepareStatement(stage).use { s ->
                        s.setString(1, "p-1.link-mentions.s1/1")
                        s.setString(2, it)
                        s.setString(3, """{"runId":"p-1.link-mentions.s1/1","status":"ABSTAINED"}""")
                        s.executeUpdate() shouldBe 1
                    }
                }
                c
                    .prepareStatement("SELECT sections, completion FROM pipeline.run_sections WHERE run_id = ?")
                    .use { s ->
                        s.setString(1, "p-1.link-mentions.s1/1")
                        s.executeQuery().use { r ->
                            r.next() shouldBe true
                            r.getString(1) shouldBe """{"decisions": {"annotationIds": [2]}}"""
                            r.getString(2) shouldBe """{"runId": "p-1.link-mentions.s1/1", "status": "ABSTAINED"}"""
                        }
                    }
                c.prepareStatement("DELETE FROM pipeline.run_sections WHERE run_id = ?").use { s ->
                    s.setString(1, "p-1.link-mentions.s1/1")
                    s.executeUpdate() shouldBe 1
                }
            }
        }

        "(p) an aborted job's run is job/aborted; PromoteJob pairs ACTIVE runs, 3 a page" {
            store.stubFor(
                post(urlPathEqualTo("/runs/states"))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("""{"runs":[]}""")),
            )
            store.stubFor(
                post(urlPathEqualTo("/load/supersede"))
                    .willReturn(
                        aResponse().withHeader("Content-Type", "application/json").withBody("""{"newRunId":"x"}"""),
                    ),
            )
            val loop = Loop(TestPack.pack)
            val asset = loop.registration.register(Registrations.of("sheet-001.en"))
            loop.settle()

            /** The pack reloaded with chunk-recursive at [version]; its lifecycle reads 3 runs at a time. */
            class Bumped(
                version: Int,
            ) {
                val pack =
                    PackLoader.load(
                        TestPack.with("processors/chunk-recursive.yaml") {
                            it.replace("version: 1", "version: $version")
                        },
                    )
                val planner = Planner(pack, loop.client)
                val dispatcher = WorkItemDispatcher(pack, planner, WarehouseReadiness.READY)
                val consumer = CompletionConsumer(loop.state, pack, planner, dispatcher, vtSeconds = 2)
                val hosted =
                    HostedWorker(loop.state, pack, mapOf("embed" to HostedKind { i, _ -> HostedResult(done(i)) }))
                val lifecycle =
                    org.tatrman.docwh.pipeline.runs.RunLifecycle(
                        pack,
                        planner,
                        dispatcher,
                        loop.state,
                        loop.client,
                        runsPage = 3,
                    )

                /** The boot's one change approved and run to the end: its generation's plan of the sheet. */
                fun approveAndRun(): Pair<String, String> {
                    val job = lifecycle.approve(lifecycle.detectChanges().single().jobId)
                    while (hosted.pollOnce() + loop.work() + consumer.pollOnce() > 0) Unit
                    return job.jobId to Planner.documentPlanId("sheet:HL-1001:en", "1", job.generation)
                }
            }
            val v2 = Bumped(2)
            val (job1, g1) = v2.approveAndRun()
            loop.count("SELECT count(*) FROM runs WHERE plan_id = '$g1' AND visibility = 'CANDIDATE'") shouldBe 16
            v2.lifecycle.abort(job1)
            val g1run =
                loop.sql(
                    "SELECT run_id FROM steps WHERE plan_id = '$g1' AND family = 'chunk-recursive' ORDER BY step_id LIMIT 1",
                ) { it.getString(1) }
            val refused =
                shouldThrow<org.tatrman.docwh.pipeline.runs.LifecycleException> { v2.lifecycle.promoteRun(g1run) }
            refused.slug shouldBe "job/aborted"
            // job 2 over the same family, read 3 runs a page: g0's 8 ACTIVE runs of each re-run family are 3 pages
            val v3 = Bumped(3)
            val (job2, g2) = v3.approveAndRun()
            val promoted = v3.lifecycle.promoteJob(job2)
            promoted.status.name shouldBe "JOB_PROMOTED"
            // every g0 run of chunk-recursive and embed-chunks superseded by g2's; g1's still CANDIDATE, superseded by none
            loop.count(
                "SELECT count(*) FROM runs o JOIN runs n ON n.run_id = o.superseded_by " +
                    "WHERE o.plan_id = '${asset.planId}' AND n.plan_id = '$g2'",
            ) shouldBe 16
            loop.count(
                "SELECT count(*) FROM runs WHERE plan_id = '$g1' AND visibility = 'CANDIDATE' AND superseded_by IS NULL",
            ) shouldBe 16
        }

        /** The supersede requests the warehouse has had, of [old] by [new] (WireMock keeps every test's requests). */
        fun supersedes(
            old: String,
            new: String,
        ): Int =
            store
                .findAll(
                    postRequestedFor(urlPathEqualTo("/load/supersede"))
                        .withRequestBody(matchingJsonPath("$.oldRunId", equalTo(old)))
                        .withRequestBody(matchingJsonPath("$.newRunId", equalTo(new))),
                ).size

        /**
         * Two live rounds of HL-1001 (review-001.en, then a second member) run through [consumer]: the subject families
         * answered SUCCEEDED as docproc does after it loaded the run. The warehouse holds every run asked about ACTIVE.
         */
        fun twoLiveRounds(
            loop: Loop,
            consumer: CompletionConsumer,
        ): () -> Unit {
            // the warehouse holds every run asked about ACTIVE; a supersede is answered
            store.stubFor(
                post(urlPathEqualTo("/runs/states")).willReturn(
                    aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody(
                            """{"runs":[{{#each (jsonPath request.body '$.runIds') as |id|}}{{#if @index}},{{/if}}""" +
                                """{"runId":"{{id}}","state":"ACTIVE"}{{/each}}]}""",
                        ),
                ),
            )
            store.stubFor(
                post(urlPathEqualTo("/load/supersede"))
                    .willReturn(
                        aResponse().withHeader("Content-Type", "application/json").withBody("""{"newRunId":"x"}"""),
                    ),
            )

            fun member(
                planId: String,
                source: Long,
                unit: Long,
            ) {
                loop.sql("UPDATE steps SET state = 'STEP_DONE' WHERE plan_id = '$planId' RETURNING 1") { }
                loop.sql(
                    "UPDATE plans SET source_id = $source, document_unit_id = $unit WHERE plan_id = '$planId' RETURNING 1",
                ) { }
            }

            // the subject families' worker: each item answered SUCCEEDED, as docproc does after it loaded the run
            fun subjectWork(): Int {
                var handled = 0
                for (f in listOf("consolidate-review", "records-review")) {
                    for (q in listOf(Queues.work(f, hi = true), Queues.work(f))) {
                        for (m in loop.pgmq.read(q, 30, 50)) {
                            val item = DxReadJson.decodeFromString(WorkItem.serializer(), m.body)
                            loop.pipelineDs.connection.use { c ->
                                c.autoCommit = false
                                loop.pgmq.send(
                                    Queues.DONE,
                                    DxJson.encodeToString(Completion.serializer(), done(item)),
                                    conn = c,
                                )
                                loop.pgmq.delete(q, m.msgId, c)
                                c.commit()
                            }
                            handled++
                        }
                    }
                }
                return handled
            }

            fun runRound() {
                repeat(20) {
                    loop.dispatcher.tick(loop.state)
                    if (subjectWork() + consumer.pollOnce() == 0) return
                }
            }
            val x = loop.registration.register(Registrations.of("review-001.en"))
            member(x.planId, 500, 601)
            runRound()
            val other =
                loop.registration.register(
                    Registrations.of("review-002.cs") {
                        document =
                            document
                                .toBuilder()
                                .setSubjectId("HL-1001")
                                .setDocumentId("review-003")
                                .build()
                    },
                )
            member(other.planId, 502, 603)
            runRound()
            return ::runRound
        }

        "(r) a second live round retires the first: its consolidate run superseded, records-review untouched" {
            val loop = Loop(TestPack.pack, debounce = Duration.ZERO)
            // the service's wiring (Processing.kt): the consumer holds the Store
            val consumer =
                CompletionConsumer(
                    loop.state,
                    loop.pack,
                    loop.planner,
                    loop.dispatcher,
                    vtSeconds = 2,
                    lineage = LineageRecorder(loop.state, loop.catalog),
                    store = loop.client,
                )
            val round1Id = "subject:HL-1001/g0.consolidate-review.subj/1"
            val round2Id = "subject:HL-1001/g0/r2.consolidate-review.subj/1"
            val before = supersedes(round1Id, round2Id)
            twoLiveRounds(loop, consumer)
            val scope = StepRow.subject("HL-1001")
            val round1 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
            val round2 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 2)

            fun runOf(stepId: String): String =
                loop.sql("SELECT run_id FROM steps WHERE step_id = '$stepId'") { it.getString(1) }
            val r1 = runOf(Planner.stepId(round1, "consolidate-review", scope))
            val r2 = runOf(Planner.stepId(round2, "consolidate-review", scope))
            loop.stepState(Planner.stepId(round1, "consolidate-review", scope)) shouldBe "STEP_SUPERSEDED"
            loop.stepState(Planner.stepId(round2, "consolidate-review", scope)) shouldBe "STEP_DONE"
            loop.stepState(Planner.stepId(round2, "records-review", scope)) shouldBe "STEP_DONE"
            loop.sql("SELECT superseded_by FROM runs WHERE run_id = '$r1'") { it.getString(1) } shouldBe r2
            (r1 to r2) shouldBe (round1Id to round2Id)
            supersedes(r1, r2) - before shouldBe 1
            // record-etl loads nothing: no supersede names a records-review run
            store
                .findAll(postRequestedFor(urlPathEqualTo("/load/supersede")))
                .filter { it.bodyAsString.contains("records-review") } shouldBe emptyList()
        }

        "(s) the repair over Postgres: a dry run changes nothing, a run retires round 1, a repeat nothing more" {
            val loop = Loop(TestPack.pack, debounce = Duration.ZERO)
            // the Loop's consumer holds no Store, as a release from before earlier rounds were retired
            twoLiveRounds(loop, loop.consumer)
            val scope = StepRow.subject("HL-1001")
            val round1 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
            val round2 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 2)

            fun runOf(stepId: String): String =
                loop.sql("SELECT run_id FROM steps WHERE step_id = '$stepId'") { it.getString(1) }
            val r1 = runOf(Planner.stepId(round1, "consolidate-review", scope))
            val r2 = runOf(Planner.stepId(round2, "consolidate-review", scope))
            loop.stepState(Planner.stepId(round1, "consolidate-review", scope)) shouldBe "STEP_DONE"
            val before = supersedes(r1, r2)
            val lifecycle = RunLifecycle(loop.pack, loop.planner, loop.dispatcher, loop.state, loop.client)

            val dry = lifecycle.retireEarlierRounds(null, dryRun = true)
            dry.map { Triple(it.subjectId, it.runId, it.by) } shouldBe listOf(Triple("HL-1001", r1, r2))
            supersedes(r1, r2) shouldBe before
            loop.stepState(Planner.stepId(round1, "consolidate-review", scope)) shouldBe "STEP_DONE"
            loop.count("SELECT count(*) FROM runs WHERE superseded_by IS NOT NULL") shouldBe 0

            lifecycle.retireEarlierRounds(null, dryRun = false).map { it.runId to it.by } shouldBe listOf(r1 to r2)
            supersedes(r1, r2) - before shouldBe 1
            loop.stepState(Planner.stepId(round1, "consolidate-review", scope)) shouldBe "STEP_SUPERSEDED"
            loop.sql("SELECT superseded_by FROM runs WHERE run_id = '$r1'") { it.getString(1) } shouldBe r2

            lifecycle.retireEarlierRounds(null, dryRun = false) shouldBe emptyList()
            lifecycle.retireEarlierRounds(listOf("HL-1001"), dryRun = false) shouldBe emptyList()
            supersedes(r1, r2) - before shouldBe 1
        }

        // ── an operator's withdrawal (the catalogue and the pipeline on Postgres, the Store a stub) ──────────────────

        /** sheet-001 run to the end in a fresh loop, and the Operations a withdrawal goes through. */
        fun withdrawable(): Pair<Loop, Operations> {
            val loop = Loop(TestPack.pack)
            loop.registration.register(Registrations.of("sheet-001.en"))
            loop.settle()
            val ops =
                Operations(
                    PackState.Loaded(TestPack.pack),
                    loop.catalog,
                    loop.registration,
                    loop.state,
                    null,
                    loop.planner,
                    loop.dispatcher,
                    store = loop.client,
                )
            return loop to ops
        }
        val person = Caller("ops-person", operator = true, mart = null)
        val docX = "sheet:HL-1001:en"
        val withdrawCalls = { store.findAll(postRequestedFor(urlPathEqualTo("/load/withdraw"))).size }

        fun catalogue(
            loop: Loop,
            q: String,
        ): String =
            loop.catalogDs.connection.use { c ->
                c.createStatement().use { st ->
                    st.executeQuery(q).use { rs -> if (rs.next()) rs.getString(1) else "<none>" }
                }
            }

        "(w1) a withdrawal in order: both DBs say withdrawn, the Store once, the row done with its counts" {
            val scenario = "withdraw-w1"
            store.stubFor(
                post(urlPathEqualTo("/load/withdraw"))
                    .inScenario(scenario)
                    .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                    .willReturn(
                        aResponse()
                            .withHeader("Content-Type", "application/json")
                            .withBody(
                                """{"documentId":"$docX","sourceIds":[500],"units":9,"annotations":24,"graphArm":"adjacency"}""",
                            ),
                    ),
            )
            val (loop, ops) = withdrawable()
            val connector = catalogue(loop, "SELECT status FROM documents WHERE document_id = '$docX'")
            val before = withdrawCalls()
            ops.withdrawDocument(person, docX, "gdpr")
            withdrawCalls() shouldBe before + 1
            catalogue(loop, "SELECT status_before->>'1' FROM document_withdrawals WHERE document_id = '$docX'") shouldBe
                connector
            store.verify(
                postRequestedFor(urlPathEqualTo("/load/withdraw"))
                    .withHeader("Authorization", equalTo("Bearer svc-token"))
                    .withRequestBody(matchingJsonPath("$.documentId", equalTo(docX))),
            )
            catalogue(loop, "SELECT state FROM document_withdrawals WHERE document_id = '$docX'") shouldBe "done"
            catalogue(
                loop,
                "SELECT store_counts->>'units' FROM document_withdrawals WHERE document_id = '$docX'",
            ) shouldBe
                "9"
            catalogue(loop, "SELECT withdrawn_by FROM document_withdrawals WHERE document_id = '$docX'") shouldBe
                "ops-person"
            catalogue(
                loop,
                "SELECT string_agg(DISTINCT status, ',') FROM documents WHERE document_id = '$docX'",
            ) shouldBe
                "withdrawn"
            loop.sql("SELECT string_agg(DISTINCT status, ',') FROM documents WHERE document_id = '$docX'") {
                it.getString(1)
            } shouldBe
                "withdrawn"
            // kept: the catalogue row and the run history
            catalogue(loop, "SELECT count(*) FROM documents WHERE document_id = '$docX'") shouldBe "1"
            loop.count("SELECT count(*) FROM runs WHERE document_id = '$docX'") shouldBe 41
        }

        "(w2) the Store answers 503: the row stays pending; the same call ends done; a call on done skips the Store" {
            val scenario = "withdraw-w2"
            store.stubFor(
                post(urlPathEqualTo("/load/withdraw"))
                    .inScenario(scenario)
                    .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                    .willReturn(
                        aResponse().withStatus(503).withBody("""{"error":"store/unavailable","detail":"down"}"""),
                    ).willSetStateTo("up"),
            )
            store.stubFor(
                post(urlPathEqualTo("/load/withdraw"))
                    .inScenario(scenario)
                    .whenScenarioStateIs("up")
                    .willReturn(
                        aResponse()
                            .withHeader(
                                "Content-Type",
                                "application/json",
                            ).withBody("""{"documentId":"$docX","sourceIds":[500]}"""),
                    ),
            )
            val (loop, ops) = withdrawable()
            val connector = catalogue(loop, "SELECT status FROM documents WHERE document_id = '$docX'")
            val before = withdrawCalls()
            shouldThrow<org.tatrman.docwh.pipeline.operator.OperationException> {
                ops.withdrawDocument(person, docX, "gdpr")
            }.http shouldBe 502
            catalogue(loop, "SELECT state FROM document_withdrawals WHERE document_id = '$docX'") shouldBe "pending"
            loop.sql("SELECT string_agg(DISTINCT status, ',') FROM documents WHERE document_id = '$docX'") {
                it.getString(1)
            } shouldBe
                "withdrawn"
            ops.withdrawDocument(person, docX, "gdpr")
            catalogue(loop, "SELECT state FROM document_withdrawals WHERE document_id = '$docX'") shouldBe "done"
            ops.withdrawDocument(person, docX, "gdpr") shouldContain "\"alreadyWithdrawn\":true"
            withdrawCalls() shouldBe before + 2
            // the repeats did not overwrite what the connector had set with `withdrawn`
            catalogue(loop, "SELECT status_before->>'1' FROM document_withdrawals WHERE document_id = '$docX'") shouldBe
                connector
        }

        "(w3) a run start waits for the withdrawal's row lock, then reads withdrawn; a run ending is not blocked" {
            val (loop, _) = withdrawable()
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val order = java.util.Collections.synchronizedList(mutableListOf<String>())
            val withdrawal =
                Thread {
                    loop.state.tx {
                        lockDocument(docX)
                        inFlightRuns(docX) shouldBe emptyList()
                        locked.countDown()
                        release.await()
                        documentsOf(docX).forEach { putDocument(it.copy(status = "withdrawn")) }
                        order += "withdrawal commits"
                    }
                }.apply { start() }
            locked.await()
            var seen: Boolean? = null
            val runStart =
                Thread {
                    seen = loop.state.tx { documentWithdrawn(docX) }
                    order += "run start reads"
                }.apply { start() }
            // a run ending meanwhile writes only its run row: it does not wait for the document's lock
            val runId = loop.sql("SELECT run_id FROM runs WHERE document_id = '$docX' LIMIT 1") { it.getString(1) }
            loop.state.tx { run(runId)!!.let { putRun(it.copy(annotations = it.annotations)) } }
            order += "run end writes"
            Thread.sleep(300)
            order shouldBe listOf("run end writes") // the run start is still waiting on the lock
            release.countDown()
            withdrawal.join(10_000)
            runStart.join(10_000)
            order shouldBe listOf("run end writes", "withdrawal commits", "run start reads")
            seen shouldBe true
        }

        "(w4) a subject run in flight refuses a member's withdrawal; a racing subject dispatch leaves it out" {
            val (loop, ops) = withdrawable()
            // sheet-001 belongs to no subject: give its pipeline rows one (the subject's members are read there)
            val doc =
                loop.state
                    .tx { documentsOf(docX) }
                    .single()
                    .copy(subjectId = "w4-subject")
            val xPlan = loop.state.tx { plan(doc.planId)!! }.copy(subjectId = "w4-subject")
            loop.state.tx {
                putDocument(doc)
                putPlan(xPlan)
            }
            val subjectPlan =
                xPlan.copy(
                    planId = "subject:${doc.subjectId}/${xPlan.generation}/w4",
                    kind = org.tatrman.docwh.pipeline.state.PlanRow.KIND_SUBJECT,
                    documentId = "",
                    version = "",
                )
            loop.state.tx { putPlan(subjectPlan) }
            // a member's view of the subject before anything is withdrawn
            loop.state.tx { Planner.membersOf(this, subjectPlan, locked = true) }.map { it.documentId } shouldBe
                listOf(docX)

            // (1) a subject run in flight: the withdrawal is refused, naming it, and writes nothing
            val run =
                loop.state
                    .tx {
                        runs(
                            org.tatrman.docwh.pipeline.state
                                .RunQuery(documentId = docX, limit = 1),
                        )
                    }.single()
                    .copy(
                        runId = "w4-subject/1",
                        stepId = "w4-subject",
                        planId = subjectPlan.planId,
                        documentId = "",
                        status = null,
                        finishedAt = null,
                    )
            loop.state.tx { putRun(run) }
            shouldThrow<org.tatrman.docwh.pipeline.operator.OperationException> {
                ops.withdrawDocument(person, docX, "gdpr")
            }.let {
                it.slug shouldBe "document/runs-in-flight"
                it.message shouldContain "w4-subject/1"
            }
            catalogue(loop, "SELECT count(*) FROM document_withdrawals") shouldBe "0"
            loop.state.tx { putRun(run.copy(status = org.tatrman.dx.protocol.CompletionStatus.SUCCEEDED)) }

            // (2) a subject dispatch's member read waits for the withdrawal's row lock, then leaves the member out
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val order = java.util.Collections.synchronizedList(mutableListOf<String>())
            val withdrawal =
                Thread {
                    loop.state.tx {
                        lockDocument(docX)
                        locked.countDown()
                        release.await()
                        documentsOf(docX).forEach { putDocument(it.copy(status = "withdrawn")) }
                        order += "withdrawal commits"
                    }
                }.apply { start() }
            locked.await()
            var members: List<String>? = null
            val dispatch =
                Thread {
                    members =
                        loop.state.tx { Planner.membersOf(this, subjectPlan, locked = true) }.map { it.documentId }
                    order += "members read"
                }.apply { start() }
            Thread.sleep(300)
            order shouldBe emptyList()
            release.countDown()
            withdrawal.join(10_000)
            dispatch.join(10_000)
            order shouldBe listOf("withdrawal commits", "members read")
            members shouldBe emptyList()
        }

        "(w5) a withdrawal prepares its subject's rebuild: ESTIMATED, kept once; run and promoted, without the member" {
            val loop = Loop(TestPack.pack, debounce = Duration.ZERO)
            val consumer =
                CompletionConsumer(
                    loop.state,
                    loop.pack,
                    loop.planner,
                    loop.dispatcher,
                    vtSeconds = 2,
                    lineage = LineageRecorder(loop.state, loop.catalog),
                    store = loop.client,
                )
            val runRound = twoLiveRounds(loop, consumer)
            val member = "reviews:HL-1001:2026-09"
            store.stubFor(
                post(urlPathEqualTo("/load/withdraw"))
                    .withRequestBody(
                        com.github.tomakehurst.wiremock.client.WireMock
                            .containing(member),
                    ).willReturn(
                        aResponse()
                            .withHeader("Content-Type", "application/json")
                            .withBody("""{"documentId":"$member","sourceIds":[500]}"""),
                    ),
            )
            // the job's generation plans the other member over its unit tree (source 502, unit 603: twoLiveRounds)
            store.stubFor(
                get(urlPathEqualTo("/sources/502/units")).willReturn(
                    aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""{"sourceId":502,"units":[{"id":603,"kind":"DOCUMENT"}]}"""),
                ),
            )
            val lifecycle = RunLifecycle(loop.pack, loop.planner, loop.dispatcher, loop.state, loop.client)
            val ops =
                Operations(
                    PackState.Loaded(loop.pack),
                    loop.catalog,
                    loop.registration,
                    loop.state,
                    lifecycle,
                    loop.planner,
                    loop.dispatcher,
                    store = loop.client,
                )
            val scope = StepRow.subject("HL-1001")
            val earlier =
                (1..2).map {
                    val step =
                        Planner.stepId(
                            Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, it),
                            "consolidate-review",
                            scope,
                        )
                    loop.sql("SELECT run_id FROM steps WHERE step_id = '$step'") { r -> r.getString(1) }
                }

            // twoLiveRounds ends the member's document steps in SQL, not their runs: end them as docproc would have
            loop.count(
                "WITH u AS (UPDATE runs SET status = 'SUCCEEDED' WHERE document_id = '$member' AND status = '' " +
                    "RETURNING 1) SELECT count(*) FROM u",
            ) shouldBeGreaterThan 0
            val answer = ops.withdrawDocument(person, member, "gdpr")
            val jobId = Regex("\"jobId\":\"([^\"]+)\"").find(answer)!!.groupValues[1]
            catalogue(loop, "SELECT rebuild_job_id FROM document_withdrawals WHERE document_id = '$member'") shouldBe
                jobId
            loop.sql("SELECT status FROM reprocessing_jobs WHERE job_id = '$jobId'") { it.getString(1) } shouldBe
                "JOB_ESTIMATED"
            loop.sql(
                "SELECT scope->>'subjectIds' FROM reprocessing_jobs WHERE job_id = '$jobId'",
            ) { it.getString(1) } shouldBe
                """["HL-1001"]"""
            // a repeat answers the same job, prepares no other, and leaves the column as it is
            ops.withdrawDocument(person, member, "gdpr") shouldContain "\"jobId\":\"$jobId\""
            loop.count("SELECT count(*) FROM reprocessing_jobs") shouldBe 1

            val job = lifecycle.approve(jobId)
            loop.state
                .tx { affected(job.changeId) }
                .filter { !it.isSubject }
                .map { it.documentId to it.state } shouldBe listOf("review-003" to AffectedRow.PLANNED)
            runRound()

            fun supersedesOf(old: String) =
                store
                    .findAll(
                        postRequestedFor(urlPathEqualTo("/load/supersede"))
                            .withRequestBody(matchingJsonPath("$.oldRunId", equalTo(old))),
                    ).size
            val newestBefore = supersedesOf(earlier[1]) // WireMock keeps the earlier cases' requests of these ids
            lifecycle.promoteJob(jobId).status shouldBe JobStatus.JOB_PROMOTED
            val rebuilt =
                loop.state
                    .tx { plansOfSubject("HL-1001", job.generation, PlanRow.KIND_SUBJECT) }
                    .maxBy { it.createdAt }
            loop.state.tx { Planner.membersOf(this, rebuilt) }.map { it.documentId } shouldBe listOf("review-003")
            // both earlier live rounds' Records are retired: round 1 by round 2 when it answered, round 2 by the job
            earlier.forEach { old ->
                loop.sql(
                    "SELECT superseded_by IS NOT NULL FROM runs WHERE run_id = '$old'",
                ) { it.getBoolean(1) } shouldBe
                    true
            }
            supersedesOf(earlier[1]) - newestBefore shouldBe 1
        }
    })

/** An in-memory S3 double: PUT keeps the bytes, GET answers them or `NoSuchKey`. */
private fun memoryS3(): S3Client {
    val objects = ConcurrentHashMap<String, ByteArray>()
    return mockk<S3Client>().also { s3 ->
        every { s3.putObject(any<PutObjectRequest>(), any<RequestBody>()) } answers {
            objects[firstArg<PutObjectRequest>().key()] =
                secondArg<RequestBody>().contentStreamProvider().newStream().readAllBytes()
            PutObjectResponse.builder().build()
        }
        every { s3.getObjectAsBytes(any<GetObjectRequest>()) } answers {
            val key = firstArg<GetObjectRequest>().key()
            objects[key]?.let { ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), it) }
                ?: throw NoSuchKeyException.builder().message(key).build()
        }
    }
}

private fun done(item: WorkItem) =
    Completion(
        runId = item.runId,
        stepId = item.stepId,
        status = CompletionStatus.SUCCEEDED,
        annotationIds =
            listOf(
                item.attempt * 10_000L + item.unitIds.sum(),
            ),
    )
