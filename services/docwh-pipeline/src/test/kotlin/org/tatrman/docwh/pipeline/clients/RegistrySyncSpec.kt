// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.manifest.TestPack
import java.util.concurrent.atomic.AtomicInteger

/**
 * At pack load the pack's types go to the warehouse (`POST /load/types`) with the service bearer;
 * the engine set is not sent (docwh-store holds it and refuses its keys there).
 */
class RegistrySyncSpec :
    StringSpec({
        val registry = TestPack.pack.registry

        fun client(vararg statuses: HttpStatusCode): Pair<HttpClient, MutableList<HttpRequestData>> {
            val seen = mutableListOf<HttpRequestData>()
            val n = AtomicInteger()
            val engine =
                MockEngine { request ->
                    seen += request
                    respond("{}", statuses[minOf(n.getAndIncrement(), statuses.size - 1)])
                }
            return HttpClient(engine) to seen
        }

        "one POST /load/types: the pack's four model types as the registry version, with the bearer" {
            val (http, seen) = client(HttpStatusCode.OK)
            val sync = RegistrySync(http, "http://docwh-store:7261", "s3cret")
            runBlocking { sync.syncOnce(registry) } shouldBe true
            sync.state shouldBe RegistrySync.State.SYNCED
            val req = seen.single()
            req.method shouldBe HttpMethod.Post
            req.url.toString() shouldBe "http://docwh-store:7261/load/types"
            req.headers["Authorization"] shouldBe "Bearer s3cret"
            val body = Json.parseToJsonElement((req.body as TextContent).text).jsonObject
            body.getValue("version").jsonPrimitive.content shouldBe registry.version
            val types = body.getValue("types").jsonArray.map { it.jsonObject }
            types.map { it.getValue("key").jsonPrimitive.content } shouldContainExactly
                listOf("Record.claim", "Record.review", "Statement[claim]", "Statement[review]")
            types.map { it.getValue("tier").jsonPrimitive.content }.distinct() shouldBe listOf("MODEL")
            types
                .first {
                    it.getValue("key").jsonPrimitive.content == "Record.review"
                }.getValue("feedsRecords")
                .jsonPrimitive.content shouldBe
                "true"
            // a field at its default is absent
            types
                .first {
                    it
                        .getValue(
                            "key",
                        ).jsonPrimitive.content == "Statement[review]"
                }.containsKey("feedsRecords") shouldBe
                false
        }

        "a 503 is retried until the store takes it; a 422 stops with the store's reason" {
            val (http, seen) =
                client(
                    HttpStatusCode.ServiceUnavailable,
                    HttpStatusCode.ServiceUnavailable,
                    HttpStatusCode.OK,
                )
            val sync = RegistrySync(http, "http://s", "t", retryCap = 1)
            runBlocking { withTimeout(10_000) { sync.start(this, registry).join() } }
            seen.size shouldBe 3
            sync.state shouldBe RegistrySync.State.SYNCED

            val (refusing, _) = client(HttpStatusCode.UnprocessableEntity)
            val refused = RegistrySync(refusing, "http://s", "t")
            runBlocking { refused.syncOnce(registry) } shouldBe true
            refused.state shouldBe RegistrySync.State.REFUSED
            refused.detail shouldContain "422"
        }

        "no service token: nothing is sent" {
            val (http, seen) = client(HttpStatusCode.OK)
            val sync = RegistrySync(http, "http://s", "")
            runBlocking { sync.syncOnce(registry) } shouldBe true
            sync.state shouldBe RegistrySync.State.DISABLED
            seen shouldBe emptyList()
        }

        // ── a 401/403 is retried like a 5xx; only another 4xx is final ───────────────

        for (statuses in listOf(
            listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Unauthorized, HttpStatusCode.OK),
            listOf(HttpStatusCode.Forbidden, HttpStatusCode.OK),
        )) {
            "${statuses.joinToString(" → ") { it.value.toString() }}: retried while PENDING, then SYNCED" {
                val (http, seen) = client(*statuses.toTypedArray())
                val sync = RegistrySync(http, "http://s", "t", retryCap = 1)
                runBlocking { sync.syncOnce(registry) } shouldBe false
                sync.state shouldBe RegistrySync.State.PENDING
                sync.detail shouldContain statuses.first().value.toString()
                runBlocking { withTimeout(10_000) { sync.start(this, registry).join() } }
                sync.state shouldBe RegistrySync.State.SYNCED
                seen.size shouldBe statuses.size
            }
        }

        "a 400 is final — REFUSED, and the loop has stopped" {
            val (http, seen) = client(HttpStatusCode.BadRequest, HttpStatusCode.OK)
            val sync = RegistrySync(http, "http://s", "t", retryCap = 1)
            runBlocking {
                val job = sync.start(this, registry)
                withTimeout(10_000) { job.join() }
                delay(2_000)
            }
            sync.state shouldBe RegistrySync.State.REFUSED
            seen.size shouldBe 1
        }
    })
