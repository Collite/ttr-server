// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readAvailable
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.clients.StoreNotebook
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.module
import org.tatrman.docwh.pipeline.stage.AssetContent
import org.tatrman.docwh.pipeline.stage.StageObject
import org.tatrman.docwh.pipeline.stage.UnavailableStage
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The asset-content read door: `GET /v1/assets/{assetId}/content` and the same answer at
 * `GET /v1/assets/content?assetRef=` (or `?assetId=`, exactly one). The asset's bytes, streamed from the stage unchanged,
 * to a caller who sees one of its document's marts; anyone else gets the 404 an unknown asset gets.
 */
class AssetContentRoutesSpec :
    StringSpec({
        val service = "svc-token"
        val czechName = "Přehled účtů — září 2026 (č. 5).html"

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

        val reader = jwt("reader-1", "hartland-reader")
        val outsider = jwt("outsider-1", "some-other-role")
        val admin = jwt("admin-1", "kantheon-admin")

        /** Two registered documents of the mart hartland-public (readable by `hartland-reader`); the second, Czech-named. */
        fun corpus(): Triple<Harness, Asset, Asset> {
            val h = Harness()
            h.store.notebooks["hartland-public"] =
                StoreNotebook("hartland-public", "owner-1", listOf("hartland-reader"))
            val en = h.register(Registrations.of("sheet-001.en"))
            val cs = h.register(Registrations.of("sheet-002.cs") { documentBuilder.originalName = czechName })
            return Triple(h, en, cs)
        }

        fun ApplicationTestBuilder.app(
            h: Harness,
            meters: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
            content: AssetContent = h.stage,
        ) = application {
            module(
                meters,
                PackState.Loaded(h.pack),
                operations = h.operations,
                auth = OperatorAuth(service, BearerAuthenticator(verifySignature = false), h.store),
                assetContent = content,
            )
        }

        suspend fun ApplicationTestBuilder.get(
            path: String,
            bearer: String? = reader,
            ifNoneMatch: String? = null,
        ): HttpResponse =
            client.get(path) {
                bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                ifNoneMatch?.let { header(HttpHeaders.IfNoneMatch, it) }
            }

        fun byId(a: Asset) = "/v1/assets/${a.id}/content"

        fun byRef(a: Asset) = "/v1/assets/content?assetRef=${a.assetRef.encodeURLParameter()}"

        // ── reads (a) ──────────────────────────────────────────────────────────────────────────────────────────────────

        "(a) a caller who sees one of the asset's marts gets the exact bytes, its type, length, tag and name" {
            val (h, _, cs) = corpus()
            testApplication {
                app(h)
                val res = get(byId(cs))
                res.status shouldBe HttpStatusCode.OK
                val bytes = res.bodyAsBytes()
                bytes shouldBe h.stage.objects.getValue(cs.assetRef)
                res.headers[HttpHeaders.ContentType] shouldBe "text/html"
                res.headers[HttpHeaders.ContentLength] shouldBe bytes.size.toString()
                res.headers[HttpHeaders.ETag]!! shouldStartWith "\""
                res.headers["X-Content-Type-Options"] shouldBe "nosniff"
                val disposition = res.headers[HttpHeaders.ContentDisposition]!!
                disposition shouldStartWith "inline; filename*=UTF-8''"
                // RFC 8187: only attr-chars travel bare, so the header is ASCII and the name round-trips
                disposition.all { it.code < 128 } shouldBe true
                URLDecoder.decode(disposition.substringAfter("UTF-8''").replace("+", "%2B"), Charsets.UTF_8) shouldBe
                    czechName
            }
        }

        // ── reads (b) ──────────────────────────────────────────────────────────────────────────────────────────────────

        "(b) out of every mart, an unknown id and an unknown assetRef are the same 404; no bearer is a 401" {
            val (h, en, _) = corpus()
            testApplication {
                app(h)
                val outside = get(byId(en), bearer = outsider)
                val unknownId = get("/v1/assets/no-such-asset/content")
                val unknownRef = get("/v1/assets/content?assetRef=mini-rag%2Fno-such-key")
                listOf(outside, unknownId, unknownRef).forEach { it.status shouldBe HttpStatusCode.NotFound }
                val body = outside.bodyAsText()
                body shouldContain "asset/not-found"
                unknownId.bodyAsText() shouldBe body
                unknownRef.bodyAsText() shouldBe body
                get(byRef(en), bearer = outsider).bodyAsText() shouldBe body

                get(byId(en), bearer = null).status shouldBe HttpStatusCode.Unauthorized
                get(byRef(en), bearer = null).status shouldBe HttpStatusCode.Unauthorized
                get(byId(en), bearer = "not-a-jwt").status shouldBe HttpStatusCode.Unauthorized
            }
        }

        // ── reads (c) ──────────────────────────────────────────────────────────────────────────────────────────────────

        "(c) both address forms answer the same; neither or both parameters on the query form is a 400" {
            val (h, en, cs) = corpus()
            testApplication {
                app(h)
                for (a in listOf(en, cs)) {
                    val one = get(byId(a))
                    val two = get(byRef(a))
                    val three = get("/v1/assets/content?assetId=${a.id}")
                    for (other in listOf(two, three)) {
                        other.status shouldBe HttpStatusCode.OK
                        other.bodyAsBytes() shouldBe one.bodyAsBytes()
                        for (name in listOf(
                            HttpHeaders.ContentType,
                            HttpHeaders.ContentLength,
                            HttpHeaders.ETag,
                            HttpHeaders.ContentDisposition,
                        )) {
                            withClue(name) { other.headers[name] shouldBe one.headers[name] }
                        }
                    }
                }
                get("/v1/assets/content").status shouldBe HttpStatusCode.BadRequest
                get("/v1/assets/content?assetId=${en.id}&assetRef=${en.assetRef.encodeURLParameter()}").status shouldBe
                    HttpStatusCode.BadRequest
                get("/v1/assets/content?assetRef=").status shouldBe HttpStatusCode.BadRequest
                // Both parameter names present is a 400 even when one of them is empty
                val ref = en.assetRef.encodeURLParameter()
                for (both in listOf("assetId=${en.id}&assetRef=", "assetId=&assetRef=$ref", "assetId=&assetRef=")) {
                    withClue(both) {
                        get("/v1/assets/content?$both").status shouldBe HttpStatusCode.BadRequest
                        get("/v1/assets/content?$both", bearer = null).status shouldBe HttpStatusCode.Unauthorized
                    }
                }
            }
        }

        // ── reads (d) ──────────────────────────────────────────────────────────────────────────────────────────────────

        "(d) If-None-Match with the served tag is a 304 without a body" {
            val (h, en, _) = corpus()
            testApplication {
                app(h)
                val tag = get(byId(en)).headers[HttpHeaders.ETag]!!
                for (match in listOf(tag, "\"other\", $tag", "W/$tag", "*")) {
                    val res = get(byId(en), ifNoneMatch = match)
                    withClue(match) {
                        res.status shouldBe HttpStatusCode.NotModified
                        res.bodyAsBytes().size shouldBe 0
                        res.headers[HttpHeaders.ETag] shouldBe tag
                    }
                }
                get(byRef(en), ifNoneMatch = tag).status shouldBe HttpStatusCode.NotModified
                get(byId(en), ifNoneMatch = "\"stale\"").status shouldBe HttpStatusCode.OK
            }
        }

        // ── reads (e) ──────────────────────────────────────────────────────────────────────────────────────────────────

        "(e) the admin role and the service token read any asset" {
            val (h, en, cs) = corpus()
            testApplication {
                app(h)
                for (bearer in listOf(admin, service)) {
                    for (a in listOf(en, cs)) {
                        get(byId(a), bearer = bearer).status shouldBe HttpStatusCode.OK
                        get(byRef(a), bearer = bearer).status shouldBe HttpStatusCode.OK
                    }
                }
            }
        }

        "(e) a catalogued asset whose stage object is missing, or a stage with no client, is a 502 — never a 404" {
            val (h, en, _) = corpus()
            h.stage.objects.remove(en.assetRef)
            testApplication {
                app(h)
                for (path in listOf(byId(en), byRef(en))) {
                    val res = get(path)
                    res.status shouldBe HttpStatusCode.BadGateway
                    res.bodyAsText() shouldContain UnavailableStage.SLUG
                }
                // an out-of-mart caller still gets the 404: the stage is never consulted for an asset it may not see
                get(byId(en), bearer = outsider).status shouldBe HttpStatusCode.NotFound
            }
            val (h2, en2, _) = corpus()
            testApplication {
                app(h2, content = UnavailableStage("one Seaweed key without the other"))
                get(byId(en2)).status shouldBe HttpStatusCode.BadGateway
            }
        }

        // ── streaming ──────────────────────────────────────────────────────────────────────────────────────────────────────

        "a 16 MiB object streams through, in reads no larger than the buffer" {
            val (h, en, _) = corpus()
            val size = 16L * 1024 * 1024
            val source = CountingStream(size)
            val expected = MessageDigest.getInstance("SHA-256").also { d -> CountingStream(size).feed(d) }.digest()
            val big = AssetContent { ref -> if (ref == en.assetRef) StageObject(source, size, "\"big\"") else null }
            var servedAtFirstByte = -1L
            testApplication {
                app(h, content = big)
                client.prepareGet(byId(en)) { header(HttpHeaders.Authorization, "Bearer $reader") }.execute { res ->
                    res.status shouldBe HttpStatusCode.OK
                    res.headers[HttpHeaders.ContentLength] shouldBe size.toString()
                    val channel = res.bodyAsChannel()
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(8192)
                    var received = 0L
                    while (true) {
                        val n = channel.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        if (received == 0L && n > 0) servedAtFirstByte = source.served
                        digest.update(buf, 0, n)
                        received += n
                    }
                    received shouldBe size
                    digest.digest() shouldBe expected
                }
            }
            // streamed: the client had its first bytes long before the stage was read through — a handler that read the
            // object whole first would have drained all 16 MiB by then
            withClue("served when the first byte arrived: $servedAtFirstByte") {
                (servedAtFirstByte in 1 until size / 4) shouldBe true
            }
            source.served shouldBe size
            source.largestRead shouldBeLessThanOrEqual ASSET_CONTENT_BUFFER
            source.closed shouldBe true
        }

        // ── Stage-open cancellation ───────────────────────────────────────────────────────────────────────────────────────────

        "a request cancelled while the stage opens aborts and closes the object the open returns, uncounted" {
            val (h, en, _) = corpus()
            val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val aborted = AtomicBoolean()
            val stream = CountingStream(1024)
            val held =
                AssetContent { _ ->
                    entered.countDown()
                    release.await(30, TimeUnit.SECONDS)
                    StageObject(stream, 1024, "\"held\"") { aborted.set(true) }
                }
            val requestJob = AtomicReference<Job>()
            testApplication {
                // installed before the module's routing, so it runs first in the Call phase and sees the request's Job
                application {
                    intercept(ApplicationCallPipeline.Call) {
                        requestJob.set(currentCoroutineContext()[Job])
                    }
                }
                app(h, meters, content = held)
                coroutineScope {
                    val pending = launch { runCatching { get(byId(en)) } }
                    withContext(Dispatchers.IO) { entered.await(30, TimeUnit.SECONDS) } shouldBe true
                    requestJob.get().cancel()
                    release.countDown()
                    withTimeout(30_000) { requestJob.get().join() }
                    pending.cancel()
                }
            }
            withClue("[aborted, closed]") { listOf(aborted.get(), stream.closed) shouldBe listOf(true, true) }
            meters.scrape() shouldNotContain "stage_unavailable"
        }

        // ── metrics ──────────────────────────────────────────────────────────────────────────────────────────────────────

        "docwh_pipeline_asset_content_total counts each outcome" {
            val (h, en, cs) = corpus()
            h.stage.objects.remove(cs.assetRef)
            val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
            testApplication {
                app(h, meters)
                val tag = get(byId(en)).headers[HttpHeaders.ETag]!!
                get(byRef(en))
                get(byId(en), ifNoneMatch = tag)
                get(byId(en), bearer = outsider)
                get(byId(cs))
            }
            val scrape = meters.scrape()

            fun count(outcome: String) =
                scrape
                    .lines()
                    .firstOrNull { it.startsWith("docwh_pipeline_asset_content_total{outcome=\"$outcome\"}") }
                    ?.substringAfterLast(' ')
            count("ok") shouldBe "2.0"
            count("not_modified") shouldBe "1.0"
            count("not_found") shouldBe "1.0"
            count("stage_unavailable") shouldBe "1.0"
        }
    })

/**
 * [size] deterministic bytes made as they are read — never an array of the whole — recording the largest single read
 * asked of it, how much it served and whether it was closed.
 */
private class CountingStream(
    private val size: Long,
) : InputStream() {
    var served = 0L
    var largestRead = 0
    var closed = false

    override fun read(): Int {
        if (served >= size) return -1
        return byteAt(served++)
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        largestRead = maxOf(largestRead, len)
        if (served >= size) return -1
        val n = minOf(len.toLong(), size - served).toInt()
        for (i in 0 until n) b[off + i] = byteAt(served + i).toByte()
        served += n
        return n
    }

    override fun close() {
        closed = true
    }

    fun feed(d: MessageDigest) {
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf, 0, buf.size)
            if (n < 0) return
            d.update(buf, 0, n)
        }
    }

    private fun byteAt(i: Long): Int = ((i * 31 + 7) % 251).toInt()
}
