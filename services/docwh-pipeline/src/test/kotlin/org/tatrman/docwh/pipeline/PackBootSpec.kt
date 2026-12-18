// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.pipeline.clients.MartSync
import org.tatrman.docwh.pipeline.clients.RegistrySync
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.manifest.TypeRegistry
import java.util.concurrent.atomic.AtomicInteger
import org.tatrman.docwh.pipeline.manifest.TestPack

/**
 * The boot reads `docwh.pipeline.pack.path`: none set runs as v1, a loaded pack is reported, a refused one
 * keeps the process up with `/ready` 503 naming the slug and the file (nothing half-loaded).
 */
class PackBootSpec :
    StringSpec({
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

        "no path is no pack (v1); a missing directory and a broken pack are refused" {
            PackState.boot("", emptyMap()) shouldBe PackState.None
            val missing = PackState.boot("/nope/hartland-mini", emptyMap())
            missing.shouldBeInstanceOf<PackState.Refused>().refusal.slug shouldBe "pack/invalid"
            val loaded = PackState.boot(TestPack.dir.toString(), emptyMap())
            loaded.shouldBeInstanceOf<PackState.Loaded>().pack.name shouldBe "hartland-mini"
        }

        "a refused pack: /ready is 503 with the slug and the file; /health stays UP" {
            val root = TestPack.with("processors/lemmatize.yaml") { it.replace("host: docproc", "host: pipeline") }
            val refused = PackState.boot(root.toString(), emptyMap())
            testApplication {
                application { module(meters, refused) }
                val ready = client.get("/ready")
                ready.status shouldBe HttpStatusCode.ServiceUnavailable
                ready.bodyAsText().also {
                    it shouldContain "\"slug\":\"manifest/host-mismatch\""
                    it shouldContain "\"file\":\"processors/lemmatize.yaml\""
                }
                client.get("/health").status shouldBe HttpStatusCode.OK
            }
        }

        "a loaded pack: /ready is 200 and /status names the pack, its feeds and registry" {
            val loaded = PackState.boot(TestPack.dir.toString(), emptyMap())
            testApplication {
                application { module(meters, loaded) }
                client.get("/ready").status shouldBe HttpStatusCode.OK
                client.get("/status").bodyAsText().also {
                    it shouldContain "\"name\":\"hartland-mini\""
                    it shouldContain "\"feeds\":[\"mini-rag\",\"mini-extract\"]"
                    it shouldContain "\"registry\":\"hartland-mini.v1."
                }
            }
        }

        "the hosts' code versions read from application.conf, the hyphenated docproc-llm included" {
            codeVersionsOf(ConfigFactory.load()) shouldBe mapOf("pipeline" to "", "docproc" to "", "docproc-llm" to "")
            val set =
                ConfigFactory
                    .parseMap(mapOf("docwh.pipeline.hosts.docproc-llm.code-version" to "0.11.0"))
                    .withFallback(ConfigFactory.load())
            codeVersionsOf(set).getValue("docproc-llm") shouldBe "0.11.0"
        }

        "a file the loader cannot read is a refusal, not a crash" {
            val root =
                TestPack.copy().also {
                    java.nio.file.Files
                        .write(it.resolve("processors/split.yaml"), byteArrayOf(0xC3.toByte(), 0x28))
                }
            val state = PackState.boot(root.toString(), emptyMap()).shouldBeInstanceOf<PackState.Refused>()
            state.refusal.slug shouldBe "manifest/yaml"
            // an I/O failure no rule names (a directory where a manifest should be) is pack/unreadable
            val dir =
                TestPack.copy().also {
                    java.nio.file.Files
                        .createDirectory(it.resolve("processors/broken.yaml"))
                }
            PackState
                .boot(dir.toString(), emptyMap())
                .shouldBeInstanceOf<PackState.Refused>()
                .refusal.slug shouldBe
                "pack/unreadable"
        }

        "no pack: /ready is 200 as before (v1)" {
            testApplication {
                application { module(meters) }
                client.get("/ready").status shouldBe HttpStatusCode.OK
            }
        }

        // ── a registry sync that has stopped without the pack's types is not ready ────

        fun sync(
            vararg statuses: HttpStatusCode,
            token: String = "t",
        ): RegistrySync {
            val n = AtomicInteger()
            val http = HttpClient(MockEngine { respond("{}", statuses[minOf(n.getAndIncrement(), statuses.size - 1)]) })
            return RegistrySync(http, "http://docwh-store", token)
        }

        "a loaded PX pack whose sync is DISABLED (no token) or REFUSED (a 400) — /ready 503, the sync named" {
            val loaded = PackState.boot(TestPack.dir.toString(), emptyMap()) as PackState.Loaded
            val disabled =
                sync(
                    HttpStatusCode.OK,
                    token = "",
                ).also { runBlocking { it.syncOnce(loaded.pack.registry) } }
            val refused = sync(HttpStatusCode.BadRequest).also { runBlocking { it.syncOnce(loaded.pack.registry) } }
            for ((s, state) in listOf(disabled to "DISABLED", refused to "REFUSED")) {
                testApplication {
                    application { module(meters, loaded, s) }
                    val ready = client.get("/ready")
                    ready.status shouldBe HttpStatusCode.ServiceUnavailable
                    ready.bodyAsText() shouldContain "\"registrySync\":{\"state\":\"$state\""
                    client.get("/status").bodyAsText() shouldContain "\"warehouseTypes\":\"${state.lowercase()}\""
                }
            }
        }

        "marts REFUSED or DISABLED — /ready 503 with the mart sync named; synced, UP" {
            val loaded = PackState.boot(TestPack.dir.toString(), emptyMap()) as PackState.Loaded
            val types = sync(HttpStatusCode.OK).also { runBlocking { it.syncOnce(loaded.pack.registry) } }

            fun marts(
                status: HttpStatusCode,
                token: String = "t",
            ) = MartSync(HttpClient(MockEngine { respond("{}", status) }), "http://s", token, "hartland-mini")
                .also { runBlocking { it.syncOnce(loaded.pack.marts) } }
            for ((m, state) in listOf(
                marts(HttpStatusCode.OK, token = "") to "DISABLED",
                marts(HttpStatusCode.BadRequest) to "REFUSED",
            )) {
                testApplication {
                    application { module(meters, loaded, types, martSync = m) }
                    val ready = client.get("/ready")
                    ready.status shouldBe HttpStatusCode.ServiceUnavailable
                    ready.bodyAsText() shouldContain "\"martSync\":{\"state\":\"$state\""
                }
            }
            testApplication {
                application { module(meters, loaded, types, martSync = marts(HttpStatusCode.OK)) }
                val ready = client.get("/ready")
                ready.status shouldBe HttpStatusCode.OK
                ready.bodyAsText() shouldNotContain "\"stage\""
                ready.bodyAsText() shouldContain "\"warehouseMarts\":\"synced\""
                // /status names the marts' sync too, and neither answer carries a build-stage field
                client.get("/status").bodyAsText().also {
                    it shouldContain "\"warehouseMarts\":\"synced\""
                    it shouldNotContain "\"stage\""
                }
            }
            // a 503 for a refused registry shows the marts' state as well
            val refused = sync(HttpStatusCode.BadRequest).also { runBlocking { it.syncOnce(loaded.pack.registry) } }
            testApplication {
                application { module(meters, loaded, refused, martSync = marts(HttpStatusCode.OK)) }
                val ready = client.get("/ready")
                ready.status shouldBe HttpStatusCode.ServiceUnavailable
                ready.bodyAsText() shouldContain "\"registrySync\":{\"state\":\"REFUSED\""
                ready.bodyAsText() shouldContain "\"warehouseMarts\":\"synced\""
            }
        }

        "while the sync retries (a 503) /ready stays 200; SYNCED after, still 200" {
            val loaded = PackState.boot(TestPack.dir.toString(), emptyMap()) as PackState.Loaded
            val s = sync(HttpStatusCode.ServiceUnavailable, HttpStatusCode.OK)
            testApplication {
                application { module(meters, loaded, s) }
                runBlocking { s.syncOnce(loaded.pack.registry) } shouldBe false
                s.state shouldBe RegistrySync.State.PENDING
                client.get("/ready").status shouldBe HttpStatusCode.OK
                runBlocking { s.syncOnce(loaded.pack.registry) } shouldBe true
                s.state shouldBe RegistrySync.State.SYNCED
                client.get("/ready").status shouldBe HttpStatusCode.OK
            }
        }

        "a pack with no pack types holds nothing — DISABLED does not make it unready" {
            val px = (PackState.boot(TestPack.dir.toString(), emptyMap()) as PackState.Loaded).pack
            val engineOnly =
                Pack(
                    px.root,
                    px.name,
                    px.version,
                    TypeRegistry(
                        px.registry.version,
                        px.registry.types.values
                            .filter { it.engine },
                    ),
                    px.processors,
                    px.feeds,
                    px.warnings,
                )
            engineOnly.registry.packTypes shouldBe emptyList()
            val disabled = sync(HttpStatusCode.OK, token = "").also { runBlocking { it.syncOnce(engineOnly.registry) } }
            disabled.state shouldBe RegistrySync.State.DISABLED
            testApplication {
                application { module(meters, PackState.Loaded(engineOnly), disabled) }
                client.get("/ready").status shouldBe HttpStatusCode.OK
            }
        }
    })
