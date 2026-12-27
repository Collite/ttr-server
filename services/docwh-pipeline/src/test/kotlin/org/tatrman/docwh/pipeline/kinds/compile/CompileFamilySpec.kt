// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds.compile

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.FakeStore
import org.tatrman.docwh.pipeline.catalog.AssetRecord
import org.tatrman.docwh.pipeline.catalog.CatalogDocument
import org.tatrman.docwh.pipeline.catalog.InMemoryAssetCatalog
import org.tatrman.docwh.pipeline.clients.CorpusPageWriter
import org.tatrman.docwh.pipeline.clients.LlmGatewayClient
import org.tatrman.docwh.pipeline.clients.StoreAnnotation
import org.tatrman.docwh.pipeline.clients.StoreConcept
import org.tatrman.docwh.pipeline.clients.StorePage
import org.tatrman.docwh.pipeline.clients.StoreSource
import org.tatrman.docwh.pipeline.clients.StoreUnit
import org.tatrman.docwh.pipeline.clients.pipelineHttpClient
import org.tatrman.docwh.pipeline.compile.ContradictionDetector
import org.tatrman.docwh.pipeline.compile.EdgeDraft
import org.tatrman.docwh.pipeline.compile.WikiCompiler
import org.tatrman.docwh.pipeline.compileKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.resolve.ResolvedPage
import org.tatrman.docwh.pipeline.v1.Context
import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.docwh.store.v1.EdgeKind
import org.tatrman.docwh.store.v1.PageKind
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.InputSelector
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.WorkItem

/**
 * The `compile` family over annotated units: the v1 hardening (token budget and LLM failure degrade to
 * a mechanical page; a merged entity is not written twice), plus a page's `concept_ref` grounded in a mirrored qname and
 * a contradiction found across two documents of two runs. docwh-store is [FakeStore]; the page writer lands the pages
 * there as docwh-store does (`ABOUT` the mirrored concept, in the mart).
 */
class CompileFamilySpec :
    StringSpec({
        val def = TestPack.pack.processors.getValue("compile")

        /** One corpus: the warehouse fake, the catalogue, the pages written (and their edges), a scripted LLM. */
        class Corpus {
            val store = FakeStore()
            val catalog = InMemoryAssetCatalog()
            val written = mutableListOf<ResolvedPage>()
            val edges = mutableListOf<EdgeDraft>()
            val compiles = ArrayDeque<String>()
            var contradiction = "[]"
            var contradictionFails = false
            var calls = 0
            val llm =
                object : LlmGatewayClient {
                    override suspend fun complete(
                        systemPrompt: String,
                        userPrompt: String,
                    ): String {
                        calls++
                        return if (systemPrompt ==
                            ContradictionDetector.SYSTEM
                        ) {
                            check(!contradictionFails) { "Request timeout has expired [request_timeout=120000 ms]" }
                            contradiction
                        } else {
                            compiles.removeFirst()
                        }
                    }
                }

            /**
             * docwh-store's `page_loads`: load key → the pages it wrote, in load order. A key
             * that wrote pages writes nothing again and is answered them, whatever it drafts now (no pages included) —
             * as `PageLoadService` does.
             */
            val pageLoads = linkedMapOf<String, List<Long>>()
            val writer =
                object : CorpusPageWriter {
                    override suspend fun writePages(
                        notebookId: String,
                        sourceId: Long,
                        resolved: List<ResolvedPage>,
                        edges: List<EdgeDraft>,
                        loadKey: String,
                    ): List<Long> {
                        if (loadKey.isNotEmpty()) pageLoads[loadKey]?.let { return it }
                        if (resolved.isEmpty()) return emptyList()
                        this@Corpus.edges += edges
                        return resolved
                            .map { rp ->
                                written += rp
                                val id = 9000L + store.pages.size
                                store.pages[id] =
                                    StorePage(
                                        id,
                                        rp.draft.kind.name,
                                        rp.draft.title,
                                        rp.draft.contentMd,
                                        rp.draft.derivedFromParts,
                                    )
                                rp.draft.conceptRef?.metadataQname?.takeIf { q -> q in store.concepts }?.let { q ->
                                    store.about.getOrPut(q) { mutableListOf() } += notebookId to id
                                }
                                id
                            }.also { if (loadKey.isNotEmpty()) pageLoads[loadKey] = it }
                    }
                }

            fun kind(
                budget: Int = 0,
                catalog: org.tatrman.docwh.pipeline.catalog.AssetCatalog = this.catalog,
            ) = CompileKind(
                store,
                catalog,
                writer,
                WikiCompiler(llm, systemPrompt = "compile", tokenBudget = budget),
                ContradictionDetector(llm),
            )

            /** A catalogued document with one section and its mentions (surface → concept); answers its work item. */
            fun document(
                id: String,
                section: String,
                mentions: List<Pair<String, String?>>,
                visibility: RunVisibility = RunVisibility.ACTIVE,
            ): WorkItem {
                val loaded =
                    store.loadSource(
                        "hartland-public",
                        StoreSource(title = id),
                        listOf(
                            StoreUnit(-1, kind = "DOCUMENT"),
                            StoreUnit(-2, kind = "SECTION", contentText = section, parentId = -1),
                        ),
                    )
                val doc = loaded.unitIds.getValue("-1")
                val sec = loaded.unitIds.getValue("-2")
                mentions.forEach { (surface, concept) ->
                    store.annotations +=
                        StoreAnnotation(
                            id = store.nextId++,
                            unitId = sec,
                            type = "Mention",
                            producer = "link-mentions",
                            runId = "seed",
                            payloadJson =
                                """{"surface":"$surface","kind":"item"""" +
                                    (concept?.let { ""","concept":"$it"""" } ?: "") +
                                    "}",
                        )
                }
                catalog.register(
                    AssetRecord("a-$id", "mini-extract/a-$id", "mini-extract", "text/plain", "$id.txt"),
                    CatalogDocument(
                        SourceDocument
                            .newBuilder()
                            .setDocumentId(id)
                            .setVersion("1")
                            .setContext(Context.newBuilder().addMarts("hartland-public"))
                            .build(),
                        "a-$id",
                        "sha",
                    ),
                )
                return WorkItem(
                    stepId = "p-$id.compile.doc",
                    attempt = 1,
                    runId = "p-$id.compile.doc/1",
                    family = "compile",
                    versionHash = def.versionHash,
                    kind = "compile",
                    documentId = id,
                    version = "1",
                    planId = "p-$id",
                    generation = "g0",
                    unitIds = listOf(doc),
                    consume = InputSelector(listOf("Section", "Mention[item]"), "active"),
                    visibility = visibility,
                    priority = "hi",
                    deadlineAt = "2026-11-01T10:00:00Z",
                )
            }
        }

        fun entity(
            title: String,
            body: String,
            label: String = title,
        ) = """{"kind":"ENTITY","title":"$title","contentMd":"$body","entityType":"product","entityLabel":"$label"}"""

        fun summary(body: String) = """{"kind":"SUMMARY","title":"Summary","contentMd":"$body"}"""

        "an over-budget compile degrades to a mechanical SUMMARY without calling the LLM" {
            val c = Corpus()
            val item = c.document("doc-1", "a long enough section of text", listOf("Kůň" to null))
            val out = c.kind(budget = 1).compile(item, def)
            out.degraded shouldBe true
            out.llmCalls shouldBe 0
            c.calls shouldBe 0
            c.written.map { it.draft.kind } shouldBe listOf(PageKind.SUMMARY) // queryable, just thin
            c.catalog.pages("a-doc-1") shouldHaveSize 1
        }

        "an LLM failure (or an answer that is not pages) degrades to a mechanical SUMMARY; the step still succeeds" {
            val c = Corpus()
            val item = c.document("doc-1", "Kůň je hnědý.", emptyList())
            c.compiles += "not json at all"
            val r = c.kind().run(item, def)
            r.completion.status shouldBe CompletionStatus.SUCCEEDED
            c.written.single().draft.let {
                it.kind shouldBe PageKind.SUMMARY
                it.contentMd shouldBe "Kůň je hnědý."
            }
            // The artefact is where a SUCCEEDED compile shows it degraded
            r.llmCalls() shouldBe listOf("compile" to "degraded")
            r.completion.usage.llmCalls shouldBe 1
        }

        "a token-budget degrade records one compile entry, degraded, and no call made" {
            val c = Corpus()
            val item = c.document("doc-1", "a long enough section of text", emptyList())
            val r = c.kind(budget = 1).run(item, def)
            r.llmCalls() shouldBe listOf("compile" to "degraded")
            r.completion.usage.llmCalls shouldBe 0
            c.calls shouldBe 0
        }

        "a contradiction call that fails is recorded contradiction/failed beside compile/ok" {
            val c = Corpus()
            c.store.concepts["er.Product.Horse"] =
                StoreConcept("er.Product.Horse", "kind", mapOf("cs" to "Kůň"), "CONCEPT_PROMOTED")
            c.compiles += "[${entity("Kůň", "Kůň je hnědý.")}]"
            c.kind().run(c.document("doc-a", "Kůň je hnědý.", listOf("Kůň" to "er.Product.Horse")), def).let {
                it.llmCalls() shouldBe listOf("compile" to "ok") // nothing ABOUT the concept yet: no contradiction call
            }
            c.compiles += "[${summary("Dokument o bílém koni.")},${entity("Kůň", "Kůň je bílý.")}]"
            c.contradictionFails = true
            val r = c.kind().run(c.document("doc-b", "Kůň je bílý.", listOf("Kůň" to "er.Product.Horse")), def)
            r.completion.status shouldBe CompletionStatus.SUCCEEDED
            r.llmCalls() shouldBe listOf("compile" to "ok", "contradiction" to "failed")
            r.completion.usage.llmCalls shouldBe 2
            c.edges.filter { it.kind == EdgeKind.CONTRADICTS }.shouldBeEmpty()
            // and an answered one is ok
            c.compiles += "[${entity("Kůň", "Kůň je bílý.")}]"
            c.contradictionFails = false
            c.kind().run(c.document("doc-c", "Kůň je bílý.", listOf("Kůň" to "er.Product.Horse")), def).let {
                it.llmCalls() shouldBe listOf("compile" to "ok", "contradiction" to "ok")
            }
        }

        "main's compile kind takes docwh.pipeline.llmgateway.request-timeout from its config" {
            val wm = WireMockServer(options().bindAddress("127.0.0.1").dynamicPort()).apply { start() }
            val http = pipelineHttpClient()
            try {
                val page = """[{\"kind\":\"SUMMARY\",\"title\":\"S\",\"contentMd\":\"Kůň.\"}]"""
                wm.stubFor(
                    post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                        aResponse()
                            .withFixedDelay(1_500)
                            .withHeader("Content-Type", "application/json")
                            .withBody("""{"choices":[{"message":{"content":"$page"}}]}"""),
                    ),
                )

                fun compileWith(timeout: String): HostedResult {
                    val c = Corpus()
                    val item = c.document("doc-1", "Kůň.", emptyList(), visibility = RunVisibility.CANDIDATE)
                    val config =
                        ConfigFactory
                            .parseString(
                                "docwh.pipeline.llmgateway { host = \"localhost\", port = ${wm.port()}, " +
                                    "request-timeout = $timeout }",
                            ).withFallback(ConfigFactory.load())
                    return compileKind(config, http, "http://localhost:1", "", c.store, c.catalog).run(item, def)
                }
                compileWith("1s").llmCalls() shouldBe listOf("compile" to "degraded") // cut at the configured 1 s
                compileWith("5s").llmCalls() shouldBe listOf("compile" to "ok") // the same reply, inside 5 s
            } finally {
                http.close()
                wm.stop()
            }
        }

        "concept_ref: the mention's mirrored qname; a candidate keeps candidate:<id>; else wiki-local" {
            val c = Corpus()
            c.store.concepts["er.Product.Horse"] =
                StoreConcept("er.Product.Horse", "kind", mapOf("cs" to "Kůň"), "CONCEPT_PROMOTED")
            c.store.concepts["candidate:77"] =
                StoreConcept("candidate:77", "kind", mapOf("cs" to "Sedlo"), "CONCEPT_CANDIDATE")
            val item =
                c.document(
                    "doc-1",
                    "Kůň a sedlo a bič.",
                    listOf("kůň" to "er.Product.Horse", "Sedlo" to "candidate:77", "bič" to "er.Product.Whip"),
                )
            c.compiles += "[${entity("Kůň", "Hnědý.")},${entity("Sedlo", "Kožené.")},${entity("Bič", "Dlouhý.")}]"
            c.kind().run(item, def)
            c.written.associate { it.draft.title to it.draft.conceptRef!!.metadataQname } shouldBe
                // er.Product.Whip is not mirrored
                mapOf("Kůň" to "er.Product.Horse", "Sedlo" to "candidate:77", "Bič" to "")
            c.written
                .first { it.draft.title == "Bič" }
                .draft.conceptRef!!
                .entityId shouldBe "wiki:bič"
            // the pages derive from the section units they were compiled from, and are ABOUT their concepts
            c.written.flatMap { it.draft.derivedFromParts }.toSet() shouldBe setOf(c.store.sectionsOfSource().single())
            c.store.about.keys shouldBe setOf("er.Product.Horse", "candidate:77")
        }

        "re-compiling an overlapping document does not duplicate the merged entity (compounding)" {
            val c = Corpus()
            c.store.concepts["er.Product.Horse"] =
                StoreConcept("er.Product.Horse", "kind", mapOf("cs" to "Kůň"), "CONCEPT_PROMOTED")
            val a = c.document("doc-a", "Kůň je hnědý.", listOf("Kůň" to "er.Product.Horse"))
            val b = c.document("doc-b", "Kůň je hnědý a rychlý.", listOf("Kůň" to "er.Product.Horse"))
            c.compiles += "[${entity("Kůň", "Hnědý.")}]"
            c.compiles += "[${entity("Kůň", "Hnědý a rychlý.")}]"
            c.kind().run(a, def)
            val out = c.kind().compile(b, def)
            c.written.map { it.draft.title } shouldBe listOf("Kůň") // exactly one Kůň page ever written
            out.drafts.single().mergedIntoPageId shouldBe
                c.store.about
                    .getValue("er.Product.Horse")
                    .single()
                    .second
        }

        "a contradiction across two documents of two runs: CONTRADICTS from the new run's page to the other's" {
            val c = Corpus()
            c.store.concepts["er.Product.Horse"] =
                StoreConcept("er.Product.Horse", "kind", mapOf("cs" to "Kůň"), "CONCEPT_PROMOTED")
            val a = c.document("doc-a", "Kůň je hnědý.", listOf("Kůň" to "er.Product.Horse"))
            c.compiles += "[${entity("Kůň", "Kůň je hnědý.")}]"
            c.kind().run(a, def)
            val horse =
                c.store.about
                    .getValue("er.Product.Horse")
                    .single()
                    .second
            c.edges.shouldBeEmpty()

            val b = c.document("doc-b", "Kůň je bílý.", listOf("Kůň" to "er.Product.Horse"))
            c.compiles += "[${summary("Dokument o bílém koni.")},${entity("Kůň", "Kůň je bílý.")}]"
            // the detector sees doc-b's Kůň draft (local 1) and doc-a's page (the first other, local 10000)
            c.contradiction = """[{"from":1,"to":10000}]"""
            c.kind().run(b, def)
            // doc-b's Kůň merged into doc-a's page: the claim leaves from doc-b's new summary page (local 0)
            c.written.map { it.draft.title } shouldBe listOf("Kůň", "Summary")
            c.edges.filter { it.kind == EdgeKind.CONTRADICTS } shouldContainExactly
                listOf(EdgeDraft(0, 0, EdgeKind.CONTRADICTS, toPageId = horse))
            c.store.about.getValue("er.Product.Horse") shouldHaveSize 1
        }

        "a CANDIDATE compile computes its pages and writes none (pages are not run-versioned)" {
            val c = Corpus()
            val item = c.document("doc-1", "Kůň.", emptyList(), visibility = RunVisibility.CANDIDATE)
            c.compiles += "[${summary("Kůň.")}]"
            val out = c.kind().compile(item, def)
            out.written shouldBe false
            out.drafts shouldHaveSize 1
            c.written.shouldBeEmpty()
            c.catalog.pages("a-doc-1").shouldBeEmpty()
        }

        "a live compile records its run at g0 and reads active only — a superseded g0 run's mention stays out" {
            val c = Corpus()
            val item = c.document("doc-1", "Kůň a sedlo.", listOf("Kůň" to null))
            val live =
                c.store.annotations
                    .single()
                    .id
            c.store.annotations +=
                StoreAnnotation(
                    id = c.store.nextId++,
                    unitId = c.store.sectionsOfSource().single(),
                    type = "Mention",
                    producer = "link-mentions",
                    runId = "p-doc-1.link-mentions.s1/1",
                    payloadJson = """{"surface":"sedlo","kind":"item"}""",
                )
            c.store.runState["p-doc-1.link-mentions.s1/1"] = "SUPERSEDED" to "g0"
            c.compiles += "[${summary("Kůň a sedlo.")}]"
            val out = c.kind().compile(item, def)
            c.store.runState[item.runId] shouldBe ("ACTIVE" to "g0")
            out.inputAnnotationIds shouldBe listOf(live)
        }

        "a redelivered run answers the pages it wrote and writes none twice" {
            val c = Corpus()
            val item = c.document("doc-1", "Kůň.", emptyList())
            c.compiles += "[${summary("Kůň.")}]"
            c.kind().run(item, def)
            c.kind().compile(item, def).pageIds shouldBe c.catalog.pagesOfRun(item.runId)
            c.written shouldHaveSize 1
            c.calls shouldBe 1
        }

        "the store committed and recordPages threw — the redelivery answers the same pages, one copy" {
            val c = Corpus()
            val item = c.document("doc-1", "Kůň.", emptyList())
            c.compiles += "[${summary("Kůň.")}]"
            c.compiles += "[${summary("Kůň.")}]" // the redelivery compiles again: the catalogue guard never saw a page
            var failed = false
            val flaky =
                object : org.tatrman.docwh.pipeline.catalog.AssetCatalog by c.catalog {
                    override fun recordPages(
                        assetId: String,
                        pageIds: List<Long>,
                        runId: String,
                    ) {
                        if (!failed) {
                            failed = true
                            error("injected: the catalogue is down")
                        }
                        c.catalog.recordPages(assetId, pageIds, runId)
                    }
                }
            io.kotest.assertions.throwables.shouldThrow<IllegalStateException> {
                c
                    .kind(
                        catalog = flaky,
                    ).run(item, def)
            }
            val first =
                c.store.pages.keys
                    .toList()
            first shouldHaveSize 1
            c.kind(catalog = flaky).compile(item, def).pageIds shouldBe first
            c.store.pages.keys
                .toList() shouldBe first
            c.written shouldHaveSize 1
            c.catalog.pagesOfRun(item.runId) shouldBe first
        }

        "a redelivery is answered the store's pages before any LLM call — one copy" {
            val c = Corpus()
            val item = c.document("doc-1", "Kůň a Vůz.", emptyList())
            c.compiles += "[${summary("Kůň.")}]"
            // The redelivery is answered the step's pages before the LLM is asked — no second answer
            var failed = false
            val flaky =
                object : org.tatrman.docwh.pipeline.catalog.AssetCatalog by c.catalog {
                    override fun recordPages(
                        assetId: String,
                        pageIds: List<Long>,
                        runId: String,
                    ) {
                        if (!failed) {
                            failed = true
                            error("injected: the catalogue is down")
                        }
                        c.catalog.recordPages(assetId, pageIds, runId)
                    }
                }
            io.kotest.assertions.throwables.shouldThrow<IllegalStateException> {
                c.kind(catalog = flaky).run(item, def)
            }
            val first =
                c.store.pages.keys
                    .toList()
            first shouldHaveSize 1
            // the store's answer is the run's pages, and no draft describes a page that was never written
            c.kind(catalog = flaky).compile(item, def).let {
                it.drafts shouldBe emptyList()
                it.llmCalls shouldBe 0
                it.pageIds shouldBe first
            }
            c.store.pages.keys
                .toList() shouldBe first
            c.catalog.pagesOfRun(item.runId) shouldBe first
            c.catalog.pages("a-doc-1") shouldBe first
        }

        "a compile attempt that wrote its pages and then failed — attempt 2 is answered them, one copy" {
            val c = Corpus()
            val first = c.document("doc-1", "Kůň a Vůz.", emptyList())
            c.compiles += "[${summary("Kůň.")}]" // Attempt 2 makes no LLM call, so no second answer
            // the catalogue fails after the store committed attempt 1's pages, on every delivery of attempt 1
            val flaky =
                object : org.tatrman.docwh.pipeline.catalog.AssetCatalog by c.catalog {
                    override fun recordPages(
                        assetId: String,
                        pageIds: List<Long>,
                        runId: String,
                    ) {
                        check(!runId.endsWith("/1")) { "injected: the catalogue refuses attempt 1" }
                        c.catalog.recordPages(assetId, pageIds, runId)
                    }
                }
            io.kotest.assertions.throwables.shouldThrow<IllegalStateException> {
                c.kind(catalog = flaky).run(first, def)
            }
            val pages =
                c.store.pages.keys
                    .toList()
            pages shouldHaveSize 1
            // HostedWorker: past its redeliveries attempt 1 is FAILED; the consumer retries the step as attempt 2
            val second = first.copy(attempt = 2, runId = "p-doc-1.compile.doc/2")
            c.kind(catalog = flaky).compile(second, def).let {
                it.pageIds shouldBe pages
                it.llmCalls shouldBe 0
                it.drafts shouldBe emptyList()
            }
            c.store.pages.values
                .count { it.kind == "SUMMARY" } shouldBe 1
            c.written shouldHaveSize 1
            c.catalog.pagesOfRun(second.runId) shouldBe pages
            c.catalog.pages("a-doc-1") shouldBe pages
        }

        "drafts merged into attempt 1's pages — attempt 2 is answered them before any LLM call" {
            val c = Corpus()
            c.store.concepts["er.Product.Horse"] =
                StoreConcept("er.Product.Horse", "kind", mapOf("cs" to "Kůň"), "CONCEPT_PROMOTED")
            val first = c.document("doc-1", "Kůň je hnědý.", listOf("Kůň" to "er.Product.Horse"))
            c.compiles += "[${summary("Kůň.")},${entity("Kůň", "Hnědý.")}]"
            // Attempt 2 is answered attempt 1's pages before the LLM is asked — no second answer
            val flaky =
                object : org.tatrman.docwh.pipeline.catalog.AssetCatalog by c.catalog {
                    override fun recordPages(
                        assetId: String,
                        pageIds: List<Long>,
                        runId: String,
                    ) {
                        check(!runId.endsWith("/1")) { "injected: the catalogue refuses attempt 1" }
                        c.catalog.recordPages(assetId, pageIds, runId)
                    }
                }
            io.kotest.assertions.throwables.shouldThrow<IllegalStateException> {
                c.kind(catalog = flaky).run(first, def)
            }
            val pages =
                c.store.pages.keys
                    .toList()
            pages shouldHaveSize 2
            val second = first.copy(attempt = 2, runId = "p-doc-1.compile.doc/2")
            c.kind(catalog = flaky).compile(second, def).let {
                it.drafts shouldBe emptyList()
                it.llmCalls shouldBe 0
                it.pageIds shouldBe pages
                it.written shouldBe true
            }
            // embed reads the catalogue's page lineage: attempt 1's pages reach it through attempt 2
            c.catalog.pages("a-doc-1") shouldBe pages
            c.written shouldHaveSize 2
        }
    })

private fun FakeStore.sectionsOfSource(): List<Long> =
    sources.values.flatMap { s ->
        s.units
            .filter {
                it.kind ==
                    "SECTION"
            }.map { it.id }
    }

/** The artefact's `llm-calls` as (purpose, status). */
private fun HostedResult.llmCalls(): List<Pair<String, String>> = artefact.llmCalls!!.map { it.purpose to it.status }
