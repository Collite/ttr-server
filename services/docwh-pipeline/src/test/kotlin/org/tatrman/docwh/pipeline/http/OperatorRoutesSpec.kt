// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.clients.StoreNotebook
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.manifest.PackWarning
import org.tatrman.docwh.pipeline.module
import org.tatrman.docwh.pipeline.recordVersions
import org.tatrman.docwh.pipeline.runs.Reprocessing
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import java.util.Base64

/**
 * The operator REST mirror: a bearer is required; the service identity reads what docproc reads
 * (processors by hash, the registry, a plan's pinned graph, the staged bundles); a Keycloak caller sees the documents
 * of the marts it may read (docwh-mcp's ACL) and writes only with `docwh-operator`; ids with a `/` go escaped; int64s
 * are JSON numbers.
 */
class OperatorRoutesSpec :
    StringSpec({
        val service = "svc-token"

        /** An unsigned access token (the decode mode: `exp` enforced, no signature — local only). */
        fun jwt(
            sub: String,
            vararg roles: String,
        ): String {
            fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
            val claims =
                """{"sub":"$sub","exp":${System.currentTimeMillis() / 1000 + 3600},"realm_access":{"roles":[${roles.joinToString(
                    ",",
                ) { "\"$it\"" }}]}}"""
            return "${b64("""{"alg":"none"}""")}.${b64(claims)}.x"
        }

        fun ApplicationTestBuilder.app(h: Harness) =
            application {
                module(
                    PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
                    PackState.Loaded(h.pack),
                    operations = h.operations,
                    auth = OperatorAuth(service, BearerAuthenticator(verifySignature = false), h.store),
                )
            }

        suspend fun ApplicationTestBuilder.get(
            path: String,
            bearer: String? = service,
        ): HttpResponse = client.get(path) { bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") } }

        suspend fun ApplicationTestBuilder.post(
            path: String,
            body: String = "",
            bearer: String? = service,
        ): HttpResponse =
            client.post(path) {
                bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                setBody(body)
            }

        suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        fun escaped(id: String) = id.encodeURLPathPart()

        /** sheet-001 run to the end, the hartland-public mart readable by the role `hartland-reader`. */
        fun corpus(subject: String = ""): Pair<Harness, org.tatrman.docwh.pipeline.v1.Asset> {
            val h = Harness()
            recordVersions(h.state, h.pack)
            h.store.notebooks["hartland-public"] =
                StoreNotebook("hartland-public", "owner-1", listOf("hartland-reader"))
            val asset =
                h.register(
                    Registrations.of("sheet-001.en") {
                        if (subject.isNotEmpty()) document = document.toBuilder().setSubjectId(subject).build()
                    },
                )
            h.runToEnd()
            return h to asset
        }

        "no bearer, or one that does not decode, is a 401 on every route" {
            val (h, asset) = corpus()
            testApplication {
                app(h)
                for (path in listOf("/v1/processors", "/v1/plans/${asset.planId}", "/v1/catalogue", "/v1/jobs")) {
                    get(path, bearer = null).status shouldBe HttpStatusCode.Unauthorized
                    get(path, bearer = "not-a-jwt").status shouldBe HttpStatusCode.Unauthorized
                }
                post("/v1/reprocess", """{"family":"chunk-recursive"}""", bearer = null).status shouldBe
                    HttpStatusCode.Unauthorized
            }
        }

        "docproc's reads with the service token: processors (by host, by hash after a reload), registry, plan graph" {
            val (h1, asset) = corpus()
            val old =
                h1.pack.processors
                    .getValue("chunk-recursive")
                    .versionHash
            val h = Harness(Reprocessing.chunkV2, shared = h1) // the reload: chunk-recursive v2 is the loaded one
            recordVersions(h.state, h.pack)
            testApplication {
                app(h)
                get("/v1/processors?host=docproc")
                    .obj()["processors"]!!
                    .jsonArray
                    .map { it.jsonObject["host"]!!.jsonPrimitive.content }
                    .toSet() shouldBe setOf("docproc")
                // the version a queued step carries stays servable
                get("/v1/processors/chunk-recursive?versionHash=${old.encodeURLPathPart()}").obj().let {
                    it["versionHash"]!!.jsonPrimitive.content shouldBe old
                    it["version"]!!.jsonPrimitive.content shouldBe "1"
                }
                get("/v1/processors/chunk-recursive?versionHash=sha256:nope").status shouldBe HttpStatusCode.NotFound
                val version = h1.pack.registry.version
                get("/v1/registry/${escaped(version)}").obj().let { r ->
                    r["version"]!!.jsonPrimitive.content shouldBe version
                    r["types"]!!.jsonArray.map { it.jsonObject["key"]!!.jsonPrimitive.content } shouldContainAll
                        listOf("Chunk", "Section")
                }
                get("/v1/plans/${asset.planId}/graph").obj().let { g ->
                    g["registryVersion"]!!.jsonPrimitive.content shouldBe h1.plan(asset.planId).registryVersion
                    g["processors"]!!
                        .jsonArray
                        .first { it.jsonObject["family"]!!.jsonPrimitive.content == "chunk-recursive" }
                        .jsonObject["versionHash"]!!
                        .jsonPrimitive.content shouldBe old // the plan's own version, not the reloaded one
                }
            }
        }

        "the current feed exposes pack warnings and the pinned plan graph omits them at the same registry version" {
            val (original, asset) = corpus()
            val pack = original.pack
            val warning = PackWarning("fixture/graph", "fixture.yaml", "synthetic warning")
            val active =
                Pack(
                    pack.root,
                    pack.name,
                    pack.version,
                    pack.registry,
                    pack.processors,
                    pack.feeds,
                    listOf(warning),
                    pack.marts,
                    pack.frozenRegistration,
                )
            val h = Harness(active, shared = original)
            val pinned = original.plan(asset.planId)
            testApplication {
                app(h)
                val current = get("/v1/graph/${escaped(pinned.feed)}").obj()
                current.getValue("registryVersion").jsonPrimitive.content shouldBe pinned.registryVersion
                val message =
                    current
                        .getValue("messages")
                        .jsonArray
                        .single()
                        .jsonObject
                message.keys shouldBe setOf("code", "severity", "humanMessage", "sourceFile")
                message.getValue("code").jsonPrimitive.content shouldBe warning.code
                val historical = get("/v1/plans/${asset.planId}/graph").obj()
                historical.getValue("registryVersion").jsonPrimitive.content shouldBe pinned.registryVersion
                historical.containsKey("messages") shouldBe false
            }
        }

        "runs by an escaped id, the run's artefact, and a Keycloak caller's marts (the store's ACL)" {
            val (h, asset) = corpus()
            val split = h.step(asset.planId, "split")
            val reader = jwt("u-2", "hartland-reader")
            val stranger = jwt("u-3", "other-role")
            testApplication {
                app(h)
                get("/v1/runs/${escaped(split.runId!!)}", reader).obj()["runId"]!!.jsonPrimitive.content shouldBe
                    split.runId
                get(
                    "/v1/runs/${escaped(split.runId!!)}/artefact",
                    reader,
                ).obj()["protocolId"]!!.jsonPrimitive.content shouldBe
                    split.runId
                get("/v1/plans/${asset.planId}", reader).status shouldBe HttpStatusCode.OK
                // outside the mart: as if it did not exist
                get("/v1/runs/${escaped(split.runId!!)}", stranger).status shouldBe HttpStatusCode.NotFound
                get("/v1/plans/${asset.planId}", stranger).status shouldBe HttpStatusCode.NotFound
                get("/v1/catalogue", stranger).obj()["feeds"] shouldBe null
                get(
                    "/v1/catalogue",
                    reader,
                ).obj()["feeds"]!!.jsonArray.single().jsonObject["feed"]!!.jsonPrimitive.content shouldBe
                    "mini-rag"
                // the mart's owner sees it without the role; kantheon-admin sees every mart
                get("/v1/plans/${asset.planId}", jwt("owner-1")).status shouldBe HttpStatusCode.OK
                get("/v1/plans/${asset.planId}", jwt("u-9", "kantheon-admin")).status shouldBe HttpStatusCode.OK
                // a staged bundle is the pipeline's own traffic
                get("/v1/bundles/${escaped("b-${asset.planId}")}", reader).status shouldBe HttpStatusCode.Forbidden
            }
        }

        "writes need docwh-operator: a reprocess is 403 without it, 201 with it; the job's verbs follow" {
            val (h1, _) = corpus()
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            testApplication {
                app(h)
                post("/v1/reprocess", """{"family":"chunk-recursive"}""", jwt("u-2", "hartland-reader")).let {
                    it.status shouldBe HttpStatusCode.Forbidden
                    it.bodyAsText() shouldContain "auth/operator-required"
                }
                val operator = jwt("op-1", "docwh-operator", "kantheon-admin")
                val created = post("/v1/reprocess", """{"family":"chunk-recursive","version":"2"}""", operator)
                created.status shouldBe HttpStatusCode.Created
                val job = created.obj()
                job["status"]!!.jsonPrimitive.content shouldBe "JOB_ESTIMATED"
                (job["documents"] as JsonPrimitive).isString shouldBe false // int64 as a number
                val id = job["jobId"]!!.jsonPrimitive.content
                post("/v1/jobs/$id/promote", bearer = operator).let {
                    it.status shouldBe HttpStatusCode.Conflict
                    it.bodyAsText() shouldContain "job/not-approved"
                }
                post("/v1/jobs/$id/approve", bearer = operator).obj()["status"]!!.jsonPrimitive.content shouldBe
                    "JOB_RUNNING"
                get(
                    "/v1/jobs/$id/affected",
                    operator,
                ).obj()["familiesTransitive"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe
                    listOf("chunk-recursive", "embed-chunks")
                get("/v1/jobs", operator).obj()["jobs"]!!.jsonArray.size shouldBe 1
            }
        }

        "retire-earlier is a person's operator act: the service token and a non-operator are refused; a dry run lists" {
            // two live rounds of HL-1001 under a release that retired nothing
            val h = Harness(consumerRetires = false)
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(
                Registrations.of("review-002.cs") {
                    document = document.toBuilder().setSubjectId("HL-1001").build()
                },
            )
            h.runToEnd()
            testApplication {
                app(h)
                post("/v1/subjects/retire-earlier", """{"dryRun":true}""").let {
                    it.status shouldBe HttpStatusCode.Forbidden
                    it.bodyAsText() shouldContain "auth/person-required"
                }
                post("/v1/subjects/retire-earlier", """{"dryRun":true}""", jwt("u-2", "hartland-reader")).let {
                    it.status shouldBe HttpStatusCode.Forbidden
                    it.bodyAsText() shouldContain "auth/operator-required"
                }
                val operator = jwt("op-1", "docwh-operator", "kantheon-admin")
                val dry = post("/v1/subjects/retire-earlier", """{"dryRun":true}""", operator)
                dry.status shouldBe HttpStatusCode.OK
                val answer = dry.obj()
                answer["dryRun"]!!.jsonPrimitive.content shouldBe "true"
                val retired = answer["retired"]!!.jsonArray.map { it.jsonObject }
                retired.map { it["subjectId"]!!.jsonPrimitive.content to it["family"]!!.jsonPrimitive.content } shouldBe
                    listOf("HL-1001" to "consolidate-review")
                (retired.single()["round"] as JsonPrimitive).isString shouldBe false
                val run = post("/v1/subjects/retire-earlier", """{"dryRun":false,"subjectIds":["HL-1001"]}""", operator)
                run.obj()["retired"]!!.jsonArray.size shouldBe 1
                post(
                    "/v1/subjects/retire-earlier",
                    """{"dryRun":false}""",
                    operator,
                ).obj()["retired"]!!.jsonArray.size shouldBe
                    0
                post("/v1/subjects/retire-earlier", """{"dryRun":"yes"}""", operator).let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.bodyAsText() shouldContain "retire-earlier/request"
                }
            }
        }

        "every job HTTP read requires operator and whole-job ACL, with identical absent and denied 404s" {
            val h = Harness()
            val f =
                org.tatrman.docwh.pipeline.operator
                    .JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            f.document("c", "unavailable-acl")
            f.job("job-visible", listOf("a" to "v1"))
            f.job("job-hidden", listOf("b" to "v1"), 1)
            f.job("job-mixed", listOf("a" to "v1", "b" to "v1"), 2)
            f.job("job-unavailable", listOf("c" to "v1"), 3)
            h.store.notebooks["visible"] = StoreNotebook("visible", "owner", listOf("mart-reader"))
            h.store.notebooks["hidden"] = StoreNotebook("hidden", "other", listOf("secret-reader"))
            val reader = jwt("reader", "docwh-operator", "mart-reader")
            testApplication {
                app(h)
                for (path in listOf("/v1/jobs", "/v1/jobs/job-visible", "/v1/jobs/job-visible/affected")) {
                    get(path, null).status shouldBe HttpStatusCode.Unauthorized
                    get(path, jwt("admin", "kantheon-admin")).status shouldBe HttpStatusCode.Forbidden
                    get(path, jwt("reader", "mart-reader")).status shouldBe HttpStatusCode.Forbidden
                }
                get("/v1/jobs?limit=1", reader).obj()["jobs"]!!.jsonArray.map {
                    it.jsonObject["jobId"]!!.jsonPrimitive.content
                } shouldBe listOf("job-visible")
                for (suffix in listOf("", "/affected")) {
                    val absent = get("/v1/jobs/missing$suffix", reader)
                    absent.status shouldBe HttpStatusCode.NotFound
                    val absentBody = absent.bodyAsText()
                    for (id in listOf("job-hidden", "job-mixed", "job-unavailable")) {
                        val denied = get("/v1/jobs/$id$suffix", reader)
                        denied.status shouldBe HttpStatusCode.NotFound
                        denied.bodyAsText() shouldBe absentBody
                    }
                    val internal = get("/v1/jobs/job-visible$suffix").bodyAsText()
                    get("/v1/jobs/job-visible$suffix", reader).bodyAsText() shouldBe internal
                    get("/v1/jobs/job-visible$suffix", jwt("owner", "docwh-operator")).bodyAsText() shouldBe internal
                    get("/v1/jobs/job-hidden$suffix", jwt("admin", "docwh-operator", "kantheon-admin")).status shouldBe
                        HttpStatusCode.OK
                }
                get(
                    "/v1/jobs",
                    jwt("admin", "docwh-operator", "kantheon-admin"),
                ).obj()["jobs"]!!.jsonArray.size shouldBe
                    4
                get("/v1/jobs").obj()["jobs"]!!.jsonArray.size shouldBe 4
            }
        }

        "an unavailable ACL fails closed on every scoped HTTP job read" {
            val h = Harness()
            val f =
                org.tatrman.docwh.pipeline.operator
                    .JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.job("job-visible", listOf("a" to "v1"))
            h.store.notebooks["visible"] = StoreNotebook("visible", "owner", listOf("mart-reader"))
            h.store.failTimes(
                10,
                org.tatrman.docwh.pipeline.clients
                    .StoreException(503, "store/unavailable", "offline"),
            )
            val caller = jwt("reader", "docwh-operator", "mart-reader")
            testApplication {
                app(h)
                get("/v1/jobs/job-visible", caller).status shouldBe HttpStatusCode.NotFound
                get("/v1/jobs/job-visible/affected", caller).status shouldBe HttpStatusCode.NotFound
                get("/v1/jobs", caller).obj()["jobs"] shouldBe null
                get("/v1/jobs/job-visible", jwt("admin", "docwh-operator", "kantheon-admin")).status shouldBe
                    HttpStatusCode.OK
            }
        }

        "hidden, mixed, unresolved and absent jobs answer every write with one 404 and stay intact" {
            val h = Harness()
            val f =
                org.tatrman.docwh.pipeline.operator
                    .JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            val visible = f.job("job-visible", listOf("a" to "v1"))
            val jobs =
                listOf(
                    f.job("job-hidden", listOf("b" to "v1"), 1),
                    f.job("job-mixed", listOf("a" to "v1", "b" to "v1"), 2),
                    f.job("job-unresolved", emptyList(), 3, subjectPlan = "absent"),
                )
            h.store.notebooks["visible"] = StoreNotebook("visible", "owner", listOf("mart-reader"))
            h.store.notebooks["hidden"] = StoreNotebook("hidden", "other", listOf("secret-reader"))
            val reader = jwt("reader", "docwh-operator", "mart-reader")
            // evaluation with an invalid verdict proves visibility is decided before the lifecycle's verdict check
            val writes =
                listOf(
                    "approve" to "",
                    "abort" to "",
                    "promote" to "",
                    "evaluation" to """{"verdict":"go"}""",
                    "evaluation" to """{"verdict":"maybe"}""",
                )
            testApplication {
                app(h)
                for ((verb, body) in writes) {
                    val absent = post("/v1/jobs/missing/$verb", body, reader)
                    absent.status shouldBe HttpStatusCode.NotFound
                    val absentBody = absent.bodyAsText()
                    absentBody shouldContain "job/not-found"
                    for (job in jobs) {
                        val denied = post("/v1/jobs/${job.jobId}/$verb", body, reader)
                        denied.status shouldBe HttpStatusCode.NotFound
                        denied.bodyAsText() shouldBe absentBody
                    }
                    for (id in listOf("missing", "job-hidden")) {
                        post("/v1/jobs/$id/$verb", body, null).status shouldBe HttpStatusCode.Unauthorized
                        post("/v1/jobs/$id/$verb", body, jwt("reader", "mart-reader")).status shouldBe
                            HttpStatusCode.Forbidden
                        post("/v1/jobs/$id/$verb", body, jwt("admin", "kantheon-admin")).status shouldBe
                            HttpStatusCode.Forbidden
                    }
                }
                for (job in jobs + visible) h.state.tx { job(job.jobId) } shouldBe job
                // a fully visible job keeps the lifecycle's own rules
                post("/v1/jobs/job-visible/evaluation", """{"verdict":"maybe"}""", reader).let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.bodyAsText() shouldContain "job/verdict"
                }
                post("/v1/jobs/job-visible/abort", bearer = reader).obj()["status"]!!.jsonPrimitive.content shouldBe
                    "JOB_ABORTED"
                post("/v1/jobs/job-visible/approve", bearer = reader).bodyAsText() shouldContain "job/aborted"
                // all-mart callers keep global writes
                post("/v1/jobs/job-hidden/abort", bearer = jwt("admin", "docwh-operator", "kantheon-admin"))
                    .obj()["status"]!!
                    .jsonPrimitive.content shouldBe "JOB_ABORTED"
                post("/v1/jobs/job-mixed/abort").obj()["status"]!!.jsonPrimitive.content shouldBe "JOB_ABORTED"
                h.state.tx { job("job-unresolved") } shouldBe jobs.last()
            }
        }

        "a scoped operator approves, evaluates and promotes a job whose every document it sees" {
            val (h1, _) = corpus()
            val h = Harness(Reprocessing.chunkV2, shared = h1)
            val scoped = jwt("op-2", "docwh-operator", "hartland-reader")
            val stranger = jwt("op-3", "docwh-operator", "other-reader")
            testApplication {
                app(h)
                val id =
                    post(
                        "/v1/reprocess",
                        """{"family":"chunk-recursive","version":"2"}""",
                        jwt("op-1", "docwh-operator", "kantheon-admin"),
                    ).obj()["jobId"]!!.jsonPrimitive.content
                post("/v1/jobs/$id/approve", bearer = stranger).status shouldBe HttpStatusCode.NotFound
                h.lifecycle.job(id).status shouldBe org.tatrman.docwh.pipeline.v1.JobStatus.JOB_ESTIMATED
                post("/v1/jobs/$id/approve", bearer = scoped).obj()["status"]!!.jsonPrimitive.content shouldBe
                    "JOB_RUNNING"
                h.runToEnd()
                post("/v1/jobs/$id/evaluation", """{"verdict":"go","reportRef":"r-1"}""", scoped)
                    .obj()["status"]!!
                    .jsonPrimitive.content shouldBe "JOB_EVALUATED"
                post("/v1/jobs/$id/promote", bearer = stranger).status shouldBe HttpStatusCode.NotFound
                post("/v1/jobs/$id/promote", bearer = scoped).obj()["status"]!!.jsonPrimitive.content shouldBe
                    "JOB_PROMOTED"
            }
        }

        "lineage v2 by asset: runs, units, annotations — ids as JSON numbers" {
            val (h, asset) = corpus()
            testApplication {
                app(h)
                val l = get("/v1/lineage/${asset.id}").obj()
                l["assetId"]!!.jsonPrimitive.content shouldBe asset.id
                l["document"]!!.jsonObject["documentId"]!!.jsonPrimitive.content shouldBe "sheet:HL-1001:en"
                val units = l["unitIds"]!!.jsonArray
                units.all { (it as JsonPrimitive).isString.not() } shouldBe true
                units.size shouldBe 1 + h.store.sectionsOf("sheet:HL-1001:en").size
                // a step whose when: is false (no mention in the stand-in's sheet) is skipped: it has no run
                l["runIds"]!!.jsonArray.size shouldBe h.steps(asset.planId).count { it.runId != null }
                get("/v1/lineage/nope").status shouldBe HttpStatusCode.NotFound
            }
        }

        "/v1/assets and /v1/lineage keep to the caller's marts; an uncatalogued asset is admin-only" {
            val (h, asset) = corpus()
            h.store.notebooks["hartland-internal"] = StoreNotebook("hartland-internal", "owner-2", listOf("internal"))
            val other =
                h.register(
                    Registrations.of("sheet-002.cs") {
                        document =
                            document
                                .toBuilder()
                                .setContext(
                                    document.context
                                        .toBuilder()
                                        .clearMarts()
                                        .addMarts("hartland-internal"),
                                ).build()
                    },
                )
            // a v1 asset: staged, never catalogued
            val v1 =
                h.catalog.record(
                    org.tatrman.docwh.pipeline.catalog
                        .AssetRecord("v1-asset", "mini-rag/v1", "mini-rag", "text/html", "old.html"),
                )
            val reader = jwt("u-2", "hartland-reader")
            val admin = jwt("u-9", "kantheon-admin")
            testApplication {
                app(h)

                suspend fun ids(
                    bearer: String,
                    q: String = "",
                ) = get("/v1/assets$q", bearer).obj()["assets"]!!.jsonArray.map {
                    it.jsonObject["id"]!!.jsonPrimitive.content
                }
                ids(reader) shouldBe listOf(asset.id)
                // the filter comes before the limit: a page of one is the reader's one asset, not an empty page
                ids(reader, "?limit=1") shouldBe listOf(asset.id)
                ids(admin).toSet() shouldBe setOf(asset.id, other.id, v1.id)
                get("/v1/lineage/${other.id}", reader).status shouldBe HttpStatusCode.NotFound
                get("/v1/lineage/${v1.id}", reader).status shouldBe HttpStatusCode.NotFound
                get("/v1/lineage/${asset.id}", reader).status shouldBe HttpStatusCode.OK
                get("/v1/lineage/${v1.id}", admin).status shouldBe HttpStatusCode.OK
            }
        }

        "a withdrawal: 401, 403 for a service token or non-operator, 400 for no reason or bad prepareRebuild, 502" {
            val (h, _) = corpus(subject = "HL-1001")
            val x =
                h.state
                    .tx { documents() }
                    .single()
                    .documentId
            // the withdraw call fails once (the auth's mart reads share the fake, so the fault is on withdraw only)
            var failWithdraw = 1
            val store =
                object : org.tatrman.docwh.pipeline.clients.StoreClient by h.store {
                    override fun withdraw(documentId: String) =
                        if (failWithdraw-- > 0) {
                            throw org.tatrman.docwh.pipeline.clients
                                .StoreException(0, "store/unreachable", "down")
                        } else {
                            h.store.withdraw(documentId)
                        }
                }
            val ops =
                org.tatrman.docwh.pipeline.operator.Operations(
                    PackState.Loaded(h.pack),
                    h.catalog,
                    h.registration,
                    h.state,
                    h.lifecycle,
                    h.planner,
                    h.dispatcher,
                    store = store,
                )
            val operator = jwt("ops-person", "docwh-operator", "hartland-reader")
            val path = "/v1/documents/${escaped(x)}/withdraw"
            testApplication {
                application {
                    module(
                        PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
                        PackState.Loaded(h.pack),
                        operations = ops,
                        auth = OperatorAuth(service, BearerAuthenticator(verifySignature = false), h.store),
                    )
                }
                post(path, """{"reason":"gdpr"}""", bearer = null).status shouldBe HttpStatusCode.Unauthorized
                post(path, """{"reason":"gdpr"}""").let {
                    it.status shouldBe HttpStatusCode.Forbidden
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "auth/person-required"
                }
                post(path, """{"reason":"gdpr"}""", jwt("reader", "hartland-reader")).let {
                    it.status shouldBe HttpStatusCode.Forbidden
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "auth/operator-required"
                }
                post(path, """{"reason":" "}""", operator).status shouldBe HttpStatusCode.BadRequest
                post(path, "", operator).status shouldBe HttpStatusCode.BadRequest
                for (v in listOf("\"no\"", "\"false\"", "\"true\"", "0", "null", "[]")) {
                    post(path, """{"reason":"gdpr","prepareRebuild":$v}""", operator).let {
                        it.status shouldBe HttpStatusCode.BadRequest
                        it.obj()["error"]!!.jsonPrimitive.content shouldBe "withdraw/request"
                    }
                }
                h.catalog.withdrawal(x) shouldBe null

                post(path, """{"reason":"gdpr"}""", operator).let {
                    it.status shouldBe HttpStatusCode.BadGateway
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "store/unavailable"
                }
                post(path, """{"reason":"gdpr","prepareRebuild":false}""", operator).let {
                    it.status shouldBe HttpStatusCode.OK
                    val body = it.obj()
                    body["state"]!!.jsonPrimitive.content shouldBe "done"
                    body["reversible"]!!.jsonPrimitive.content shouldBe "false"
                    body["withdrawnBy"]!!.jsonPrimitive.content shouldBe "ops-person"
                    // false reaches the withdrawal: a document of a subject, nothing prepared
                    body["rebuild"]!!.jsonObject["skipped"]!!.jsonPrimitive.content shouldBe "prepareRebuild=false"
                    h.state.tx { jobs(10) } shouldBe emptyList()
                }
            }
        }
    })
