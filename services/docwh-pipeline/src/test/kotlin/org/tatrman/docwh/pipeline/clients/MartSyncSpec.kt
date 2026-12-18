// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import com.google.protobuf.util.JsonFormat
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
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.warehouseReadiness
import org.tatrman.docwh.store.v1.Notebook
import org.tatrman.docwh.store.v1.RetrievalProfile
import org.tatrman.common.v1.Severity

/**
 * Synchronizes the pack's marts before splits write to the warehouse. A split targeting a missing mart receives
 * `404 notebook_not_found` from `POST /load/source`. A missing mart is created (proto
 * `Notebook`), every mart's profile is written (proto `RetrievalProfile`), an existing mart's ACL is not touched, and
 * the dispatcher holds `split` until the marts are synced and pack-type families until the types are.
 */
class MartSyncSpec :
    StringSpec({
        val marts = TestPack.pack.marts

        /** docwh-store with [existing] notebooks; [answer] overrides a call (`"PUT hartland-claims"`) with a status. */
        fun store(
            existing: Set<String>,
            answer: Map<String, HttpStatusCode> = emptyMap(),
        ): Pair<HttpClient, MutableList<HttpRequestData>> {
            val seen = mutableListOf<HttpRequestData>()
            val engine =
                MockEngine { request ->
                    seen += request
                    val id =
                        request.url.encodedPath
                            .removePrefix("/notebooks")
                            .removePrefix("/")
                            .substringBefore("/")
                    val key = "${request.method.value} $id".trim()
                    answer[key]?.let { return@MockEngine respond("""{"error":"x"}""", it) }
                    when (request.method) {
                        HttpMethod.Get ->
                            respond(
                                "{}",
                                if (id in
                                    existing
                                ) {
                                    HttpStatusCode.OK
                                } else {
                                    HttpStatusCode.NotFound
                                },
                            )
                        HttpMethod.Post -> respond("{}", HttpStatusCode.Created)
                        else -> respond("{}", HttpStatusCode.OK)
                    }
                }
            return HttpClient(engine) to seen
        }

        fun body(r: HttpRequestData) = (r.body as TextContent).text

        "hartland-mini's two marts: the profiles as the YAML writes them, both visible to kantheon-area-hartland" {
            marts.map { it.id } shouldContainExactly listOf("hartland-public", "hartland-claims")
            marts.forEach { it.visibilityRoles shouldBe listOf("kantheon-area-hartland") }
            marts.first().profile.let {
                it.chunking shouldBe "chunk-recursive"
                it.k shouldBe 8
                it.graphHops shouldBe 2
                it.weights.vector shouldBe 0.4
                it.mmr shouldBe "off"
                it.includePages shouldBe true
            }
        }

        "a missing mart is created (proto Notebook) and every mart's profile written, with the bearer" {
            val (http, seen) = store(existing = setOf("hartland-claims"))
            val sync = MartSync(http, "http://docwh-store:7261", "s3cret", "hartland-mini")
            runBlocking { sync.syncOnce(marts) } shouldBe true
            sync.state shouldBe MartSync.State.SYNCED
            sync.detail shouldBe "2 marts, created hartland-public"
            seen.map { "${it.method.value} ${it.url.encodedPath}" } shouldContainExactly
                listOf(
                    "GET /notebooks/hartland-public",
                    "POST /notebooks",
                    "PUT /notebooks/hartland-public/retrievalProfile",
                    "GET /notebooks/hartland-claims",
                    "PUT /notebooks/hartland-claims/retrievalProfile",
                )
            seen.forEach { it.headers["Authorization"] shouldBe "Bearer s3cret" }
            val created = Notebook.newBuilder().also { JsonFormat.parser().merge(body(seen[1]), it) }.build()
            created.id shouldBe "hartland-public"
            created.displayName shouldBe "The product sheets and the reviews."
            created.ownerUserId shouldBe "pack:hartland-mini"
            created.visibilityRolesList shouldContainExactly listOf("kantheon-area-hartland")
            val profile = RetrievalProfile.newBuilder().also { JsonFormat.parser().merge(body(seen[2]), it) }.build()
            profile shouldBe marts.first().profile
            // camelCase on the wire, as docwh-store's ProfileOverrides reads it
            body(seen[2]) shouldContain "\"graphHops\":2"
            body(seen[2]) shouldContain "\"includePages\":true"
        }

        "a 503 stays PENDING (retried); a refused profile is REFUSED; no token is DISABLED, nothing sent" {
            val (busy, _) =
                store(
                    existing = emptySet(),
                    answer =
                        mapOf(
                            "GET hartland-public" to HttpStatusCode.ServiceUnavailable,
                        ),
                )
            MartSync(busy, "http://s", "t", "p").let {
                runBlocking { it.syncOnce(marts) } shouldBe false
                it.state shouldBe MartSync.State.PENDING
                it.detail shouldContain "GET /notebooks/hartland-public → 503"
            }
            val (refusing, _) =
                store(
                    existing = marts.map { it.id }.toSet(),
                    answer =
                        mapOf(
                            "PUT hartland-claims" to HttpStatusCode.UnprocessableEntity,
                        ),
                )
            MartSync(refusing, "http://s", "t", "p").let {
                runBlocking { it.syncOnce(marts) } shouldBe true
                it.state shouldBe MartSync.State.REFUSED
                it.detail shouldContain "PUT /notebooks/hartland-claims/retrievalProfile → 422"
            }
            val (http, seen) = store(existing = emptySet())
            MartSync(http, "http://s", "", "p").let {
                runBlocking { it.syncOnce(marts) } shouldBe true
                it.state shouldBe MartSync.State.DISABLED
            }
            seen shouldBe emptyList()
        }

        "warehouseReadiness: the types from RegistrySync, the marts from MartSync; a pack without marts holds nothing" {
            val (ok, _) = store(existing = marts.map { it.id }.toSet())
            val synced = MartSync(ok, "http://s", "t", "p").also { runBlocking { it.syncOnce(marts) } }
            val pending = MartSync(ok, "http://s", "t", "p")
            val (typesHttp, _) = store(existing = emptySet())
            val types =
                RegistrySync(
                    typesHttp,
                    "http://s",
                    "t",
                ).also { runBlocking { it.syncOnce(TestPack.pack.registry) } }
            types.state shouldBe RegistrySync.State.SYNCED
            warehouseReadiness(types, pending).let {
                it.typesReady() shouldBe true
                it.martsReady() shouldBe false
                it.martsState() shouldBe "PENDING"
            }
            warehouseReadiness(types, synced).martsReady() shouldBe true
            warehouseReadiness(types, null).let {
                it.martsReady() shouldBe true
                it.martsState() shouldBe "none"
            }
            warehouseReadiness(RegistrySync(typesHttp, "http://s", "t"), synced).typesReady() shouldBe false
        }

        "types SYNCED, marts PENDING — a sheet's split is held and counted, and queued once they sync" {
            val (ok, _) = store(existing = marts.map { it.id }.toSet())
            val (typesHttp, _) = store(existing = emptySet())
            val types =
                RegistrySync(
                    typesHttp,
                    "http://s",
                    "t",
                ).also { runBlocking { it.syncOnce(TestPack.pack.registry) } }
            val martSync = MartSync(ok, "http://s", "t", "p")
            // the readiness production's startProcessing and RegisterAsset are built with
            val h = Harness(warehouse = warehouseReadiness(types, martSync))
            val blocked = {
                h.meters
                    .get("pipeline_dispatch_blocked")
                    .gauge()
                    .value()
            }

            val sheet = h.register(Registrations.of("sheet-001.en"))
            sheet.messagesList.single().let {
                it.code shouldBe "asset/marts-pending"
                it.severity shouldBe Severity.WARNING
                it.humanMessage shouldContain "MartSync PENDING"
            }
            h.queued("split") shouldBe emptyList()
            h.dispatcher.tick(h.state)
            h.queued("split") shouldBe emptyList()
            blocked() shouldBe 1.0

            runBlocking { martSync.syncOnce(marts) } shouldBe true
            martSync.state shouldBe MartSync.State.SYNCED
            h.dispatcher.tick(h.state)
            h.queued("split").size shouldBe 1
            blocked() shouldBe 0.0
            h.register(Registrations.of("sheet-002.cs")).messagesList shouldBe emptyList()
        }

        "a create answered 409 notebook/exists is another pod's: the mart exists, its profile written" {
            val (http, seen) = store(existing = emptySet(), answer = mapOf("POST" to HttpStatusCode.Conflict))
            val sync = MartSync(http, "http://s", "t", "hartland-mini")
            runBlocking { sync.syncOnce(marts) } shouldBe true
            sync.state shouldBe MartSync.State.SYNCED
            sync.detail shouldBe "2 marts"
            seen.count { it.method == HttpMethod.Put } shouldBe 2
        }
    })
