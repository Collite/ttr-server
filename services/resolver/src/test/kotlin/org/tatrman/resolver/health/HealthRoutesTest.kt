// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver.health

import com.sun.net.httpserver.HttpServer
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.resolver.model.ResolverThresholds
import org.tatrman.resolver.module
import org.tatrman.resolver.registry.LexiconArchiveRegistrySource
import org.tatrman.resolver.registry.SnapshotRegistry
import org.tatrman.ttr.lexicon.LexiconArea
import org.tatrman.ttr.lexicon.LexiconDataFile
import org.tatrman.ttr.lexicon.LexiconLoad
import org.tatrman.ttr.lexicon.LexiconValidator
import org.tatrman.ttr.lexicon.TargetClass
import org.tatrman.ttr.lexicon.compile.LexiconCompiler
import org.tatrman.ttr.lexicon.compile.LexiconPacker
import org.tatrman.ttr.lexicon.compile.LexiconSources
import org.tatrman.ttr.lexicon.compile.ModelRefIndex
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/** `/ready` waits for the first lexicon archive to load once; `/status` says what each archive gave. */
class HealthRoutesTest :
    StringSpec({

        val modelHash = "sha256:" + "ab".repeat(32)

        /** An archive as the real producer packs it: one term for each of [refs], and nothing else. */
        fun archive(vararg refs: String): ByteArray {
            val files =
                if (refs.isEmpty()) {
                    emptyList()
                } else {
                    val rows =
                        refs.joinToString("\n") {
                            "  - terms: [ { text: \"${it.substringAfterLast('.')}\" } ]\n    target: $it"
                        }
                    val yaml = "schema: ttr-lexicon/v1\ndefaults: { lang: en }\nentries:\n$rows\n"
                    listOf(
                        LexiconValidator
                            .loadDataFile(yaml, "aliases/a.lex.yaml")
                            .shouldBeInstanceOf<LexiconLoad.Ok<LexiconDataFile>>()
                            .value,
                    )
                }
            val result =
                LexiconCompiler.compile(
                    LexiconSources(area = LexiconArea(files, emptyList())),
                    ModelRefIndex { ref -> if (ref in refs) TargetClass.MODEL_OBJECT else null },
                    modelHash,
                    "2026-12-27T00:00:00Z",
                )
            return LexiconPacker.pack(result, modelHash, "test").bytes
        }

        fun file(
            name: String,
            bytes: ByteArray? = null,
        ): Path = Files.createTempDirectory("ready").resolve(name).also { p -> bytes?.let(p::writeBytes) }

        /** What the service does at boot with mounted archives: one read through the registry. */
        fun booted(vararg paths: Path): LexiconArchiveRegistrySource =
            LexiconArchiveRegistrySource(paths.toList()).also { source ->
                runBlocking { SnapshotRegistry(source, ResolverThresholds.LIVE).current() }
            }

        fun ApplicationTestBuilder.serve(source: LexiconArchiveRegistrySource?) {
            environment { config = MapApplicationConfig() }
            application { routing { healthRoutes(7276, source) } }
        }

        suspend fun HttpClient.ready() = get("/ready")

        suspend fun HttpClient.lexicon(): JsonObject =
            Json
                .parseToJsonElement(get("/status").bodyAsText())
                .jsonObject["lexicon"]!!
                .jsonObject

        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        fun JsonObject.reason(key: String) =
            getValue(key)
                .jsonArray
                .single()
                .jsonObject
                .text("reason")

        "no archive configured: ready, and /status says the vocabulary is empty by choice" {
            testApplication {
                serve(null)
                client.ready().status shouldBe HttpStatusCode.OK
                client.lexicon().text("state") shouldBe "not_configured"
            }
        }

        "a broken first archive: not ready, with the reason; alive all the same" {
            val broken = file("lexicon.tar.zst").also { it.writeText("no archive") }
            testApplication {
                serve(booted(broken))
                client.ready().let {
                    it.status shouldBe HttpStatusCode.ServiceUnavailable
                    it.bodyAsText() shouldContain broken.toString()
                }
                client.get("/health").status shouldBe HttpStatusCode.OK
                client.lexicon().text("state") shouldBe "not_loaded"
                client.lexicon().reason("failing") shouldContain "not a readable archive"
            }
        }

        "an absent mounted archive: not ready, then ready without a restart and without a question" {
            val path = file("lexicon.tar.zst")
            val source = booted(path)
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                val job = source.startUntilLoaded(scope, 50)!!
                testApplication {
                    serve(source)
                    client.ready().let {
                        it.status shouldBe HttpStatusCode.ServiceUnavailable
                        it.bodyAsText() shouldContain "absent"
                    }
                    path.writeBytes(archive("er.entity.order"))
                    eventually(10.seconds) { client.ready().status shouldBe HttpStatusCode.OK }
                    client.lexicon().text("state") shouldBe "loaded"
                    client.lexicon().text("entity_types") shouldBe "1"
                }
                withTimeout(10.seconds) { job.join() } // it ends with the first load
            } finally {
                scope.cancel()
            }
        }

        "a loaded mounted archive starts no timer" {
            val source = booted(file("lexicon.tar.zst", archive("er.entity.order")))
            source.startUntilLoaded(CoroutineScope(Dispatchers.Default), 50) shouldBe null
        }

        "archives by URL: 'lexicon not found' is not ready, the poll recovers, and no probe asks the server" {
            val body = AtomicReference<ByteArray?>(null)
            val asked = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/") { exchange ->
                asked.incrementAndGet()
                val bytes = body.get()
                if (bytes == null) {
                    val error = """{"error":"lexicon not found"}""".toByteArray()
                    exchange.sendResponseHeaders(404, error.size.toLong())
                    exchange.responseBody.use { it.write(error) }
                } else {
                    exchange.responseHeaders.add("ETag", "\"one\"")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            server.start()
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                val source =
                    LexiconArchiveRegistrySource(emptyList(), listOf("http://127.0.0.1:${server.address.port}/a"))
                source.readAtBoot()
                testApplication {
                    serve(source)
                    asked.get() shouldBe 1
                    repeat(5) { client.ready().status shouldBe HttpStatusCode.ServiceUnavailable }
                    repeat(5) { client.lexicon().text("state") shouldBe "not_loaded" }
                    asked.get() shouldBe 1
                    body.set(archive("er.entity.order"))
                    source.startPolling(scope, 50)
                    eventually(10.seconds) { client.ready().status shouldBe HttpStatusCode.OK }
                }
            } finally {
                scope.cancel()
                server.stop(0)
            }
        }

        "a further archive is missing: ready, and /status names it" {
            val missing = file("second.tar.zst")
            testApplication {
                serve(booted(file("first.tar.zst", archive("er.entity.order")), missing))
                client.ready().status shouldBe HttpStatusCode.OK
                client.lexicon().let {
                    it.text("state") shouldBe "partial"
                    it.text("archives_configured") shouldBe "2"
                    it.text("archives_served") shouldBe "1"
                    it.reason("skipped") shouldBe "absent"
                    it.getValue("skipped").toString() shouldContain missing.toString()
                }
            }
        }

        "a later failed read keeps the service ready, and /status says that it fails" {
            val path = file("lexicon.tar.zst", archive("er.entity.order"))
            val source = booted(path)
            testApplication {
                serve(source)
                client
                    .lexicon()
                    .getValue("failing")
                    .jsonArray.size shouldBe 0
                Files.delete(path)
                source.hash() // a question reads the mounted file again
                client.ready().status shouldBe HttpStatusCode.OK
                client.lexicon().let {
                    it.text("state") shouldBe "loaded"
                    it.text("entity_types") shouldBe "1"
                    it.reason("failing") shouldBe "absent"
                }
                path.writeBytes(archive("er.entity.order"))
                source.hash()
                client
                    .lexicon()
                    .getValue("failing")
                    .jsonArray.size shouldBe 0
            }
        }

        "an archive without an entry is loaded, not missing" {
            testApplication {
                serve(booted(file("lexicon.tar.zst", archive())))
                client.ready().status shouldBe HttpStatusCode.OK
                client.lexicon().text("state") shouldBe "loaded"
                client.lexicon().text("entity_types") shouldBe "0"
            }
        }

        "the service itself: not ready on an absent mounted archive, ready when it is there" {
            val path = file("lexicon.tar.zst")
            val cfg =
                ConfigFactory
                    .parseMap(
                        mapOf(
                            "resolver.lexicon-archive-path" to path.toString(),
                            "resolver.lexicon-archive-check-interval-seconds" to 1,
                            "resolver.resume-token.allow-ephemeral-key" to true,
                            "grpc.port" to 0,
                            "mcp.port" to 0,
                            "telemetry.enabled" to false,
                        ),
                    ).withFallback(ConfigFactory.load())
                    .resolve()
            testApplication {
                environment { config = MapApplicationConfig() }
                application { module(cfg) }
                client.ready().status shouldBe HttpStatusCode.ServiceUnavailable
                path.writeBytes(archive("er.entity.order"))
                eventually(15.seconds) { client.ready().status shouldBe HttpStatusCode.OK }
            }
        }
    })
