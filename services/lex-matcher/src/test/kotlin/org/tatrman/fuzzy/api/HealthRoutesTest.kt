// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.api

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.fuzzy.config.AppConfig
import org.tatrman.fuzzy.config.LoaderSourceConfig
import org.tatrman.fuzzy.config.MetadataConfig
import org.tatrman.fuzzy.config.NlpConfig
import org.tatrman.fuzzy.config.TokenBasedConfig
import org.tatrman.fuzzy.core.Candidate
import org.tatrman.fuzzy.core.LoaderWarningInfo
import org.tatrman.fuzzy.core.NoopOverlayStore
import org.tatrman.fuzzy.core.OverlayStore
import org.tatrman.fuzzy.core.StringRepository
import org.tatrman.fuzzy.loader.LexiconArchiveSource
import org.tatrman.fuzzy.loader.LoaderSource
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
import kotlin.io.path.writeBytes
import kotlin.time.Duration.Companion.seconds

/** Each layer is served without the other, so `/ready` does not wait for one; `/status` names what is missing. */
class HealthRoutesTest :
    StringSpec({

        val modelHash = "sha256:" + "ab".repeat(32)

        /** An archive as the real producer packs it: one term for each of [refs], and nothing else. */
        fun archive(vararg refs: String): ByteArray {
            val rows =
                refs.joinToString(
                    "\n",
                ) { "  - terms: [ { text: \"${it.substringAfterLast('.')}\" } ]\n    target: $it" }
            val yaml = "schema: ttr-lexicon/v1\ndefaults: { lang: en }\nentries:\n$rows\n"
            val files =
                if (refs.isEmpty()) {
                    emptyList()
                } else {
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
        ): Path = Files.createTempDirectory("lex-status").resolve(name).also { p -> bytes?.let(p::writeBytes) }

        class Members(
            var up: Boolean = true,
        ) : LoaderSource {
            var asked = 0

            override suspend fun loadNextCache(): Map<String, List<Candidate>>? {
                asked++
                return if (up) mapOf("product" to listOf(Candidate.fromValues("p1", "Octavia"))) else null
            }

            override fun warnings(): List<LoaderWarningInfo> =
                if (up) emptyList() else listOf(LoaderWarningInfo("RG-FUZ-004", "", "no listing"))
        }

        fun repository(
            members: LoaderSource,
            lexicon: LexiconArchiveSource?,
            overlay: OverlayStore = NoopOverlayStore,
        ) = StringRepository(
            AppConfig(
                serverPort = 7104,
                grpcPort = 7204,
                grpcReflectionEnabled = false,
                refreshIntervalSeconds = 0,
                tokenBasedConfig = TokenBasedConfig(),
                nlp = NlpConfig(),
                loaderSource = LoaderSourceConfig(source = "static"),
                metadata = MetadataConfig(),
            ),
            members,
            snapshotSource = lexicon,
            overlayStore = overlay,
        )

        fun ApplicationTestBuilder.serve(
            repository: StringRepository,
            lexicon: LexiconArchiveSource?,
            interval: Long = 600,
        ) = application { routing { healthRoutes(repository, "metadata", interval, lexicon?.let { it::status }) } }

        suspend fun HttpClient.status(): JsonObject = Json.parseToJsonElement(get("/status").bodyAsText()).jsonObject

        fun JsonObject.of(key: String) = getValue(key).jsonObject

        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        fun JsonObject.problem(key: String) = getValue(key).jsonArray.single().jsonObject

        "before the first refresh: not ready, nothing loaded" {
            val lexicon = LexiconArchiveSource(file("l.tar.zst", archive("er.entity.order")))
            testApplication {
                serve(repository(Members(), lexicon), lexicon)
                client.get("/ready").status shouldBe HttpStatusCode.ServiceUnavailable
                client.get("/health").status shouldBe HttpStatusCode.OK
                client.status().let {
                    it.text("ready") shouldBe "false"
                    it.of("members").text("state") shouldBe "not_loaded"
                    it.of("lexicon").text("state") shouldBe "not_loaded"
                }
            }
        }

        "no archive configured: ready, and the status says so" {
            val repo = repository(Members(), null).also { it.forceRefresh() }
            testApplication {
                serve(repo, null)
                client.get("/ready").status shouldBe HttpStatusCode.OK
                client.status().let {
                    it.of("lexicon").text("state") shouldBe "not_configured"
                    it.of("members").text("state") shouldBe "loaded"
                    it.of("members").text("values") shouldBe "1"
                }
            }
        }

        "the archive is absent: ready on the members, and the status names it, since when; then it loads" {
            val path = file("l.tar.zst")
            val lexicon = LexiconArchiveSource(path)
            val repo = repository(Members(), lexicon).also { it.forceRefresh() }
            testApplication {
                serve(repo, lexicon)
                client.get("/ready").status shouldBe HttpStatusCode.OK
                val before = client.status().of("lexicon")
                before.text("state") shouldBe "not_loaded"
                before.problem("failing").let {
                    it.text("archive") shouldBe path.toString()
                    it.text("reason") shouldBe "absent"
                    it.text("since") shouldNotBe ""
                }
                repo.forceRefresh()
                client.status().of("lexicon").problem("failing") shouldBe before.problem("failing")

                path.writeBytes(archive("er.entity.order"))
                repo.forceRefresh()
                client.status().of("lexicon").let {
                    it.text("state") shouldBe "loaded"
                    it.text("targets") shouldBe "1"
                    it.getValue("failing").jsonArray.size shouldBe 0
                }
            }
        }

        "the members never load: ready on the archive, and the status says since when and why; then they load" {
            val members = Members(up = false)
            val lexicon = LexiconArchiveSource(file("l.tar.zst", archive("er.entity.order")))
            val repo = repository(members, lexicon).also { it.forceRefresh() }
            testApplication {
                serve(repo, lexicon)
                client.get("/ready").status shouldBe HttpStatusCode.OK
                client.status().of("members").let {
                    it.text("state") shouldBe "not_loaded"
                    it.text("failing_since") shouldNotBe ""
                    it.problem("warnings").text("code") shouldBe "RG-FUZ-004"
                }
                members.up = true
                repo.forceRefresh()
                members.up = false
                repo.forceRefresh()
                client.status().of("members").let {
                    it.text("state") shouldBe "loaded" // kept from the last good load
                    it.text("values") shouldBe "1"
                    it.text("failing_since") shouldNotBe ""
                }
                members.up = true
                repo.forceRefresh()
                client.status().of("members").text("failing_since") shouldBe ""
            }
        }

        "neither layer has loaded: not ready, with the reason; the first one that loads opens it for good" {
            for (first in listOf("archive", "members")) {
                withClue(first) {
                    val members = Members(up = false)
                    val path = file("l.tar.zst")
                    val lexicon = LexiconArchiveSource(path)
                    val repo = repository(members, lexicon).also { it.forceRefresh() }
                    testApplication {
                        serve(repo, lexicon)
                        client.get("/ready").let {
                            it.status shouldBe HttpStatusCode.ServiceUnavailable
                            it.bodyAsText() shouldContain "neither"
                        }
                        client.status().text("ready") shouldBe "false"

                        if (first == "archive") path.writeBytes(archive("er.entity.order")) else members.up = true
                        repo.forceRefresh()
                        client.get("/ready").status shouldBe HttpStatusCode.OK
                        client.status().text("ready") shouldBe "true"

                        Files.deleteIfExists(path)
                        members.up = false
                        repo.forceRefresh()
                        client.get("/ready").status shouldBe HttpStatusCode.OK
                    }
                }
            }
        }

        "a layer that is read but not yet served does not open it" {
            for (first in listOf("archive", "members")) {
                withClue(first) {
                    var hold = false
                    val read = CompletableDeferred<Unit>()
                    val publish = CompletableDeferred<Unit>()
                    // The overlay is read last, after both layers and before the catalog is published.
                    val overlay =
                        object : OverlayStore by NoopOverlayStore {
                            override fun hash(): String {
                                if (hold) {
                                    read.complete(Unit)
                                    runBlocking { publish.await() }
                                }
                                return ""
                            }
                        }
                    val members = Members(up = false)
                    val path = file("l.tar.zst")
                    val lexicon = LexiconArchiveSource(path)
                    val repo = repository(members, lexicon, overlay).also { it.forceRefresh() }
                    testApplication {
                        serve(repo, lexicon)
                        if (first == "archive") path.writeBytes(archive("er.entity.order")) else members.up = true
                        hold = true
                        val refresh = CoroutineScope(Dispatchers.IO).launch { repo.forceRefresh() }
                        try {
                            withTimeout(10.seconds) { read.await() }
                            repo.knownCategories() shouldBe emptySet()
                            client.get("/ready").status shouldBe HttpStatusCode.ServiceUnavailable
                            client.status().text("ready") shouldBe "false"
                        } finally {
                            publish.complete(Unit)
                        }
                        withTimeout(10.seconds) { refresh.join() }
                        repo.knownCategories().size shouldBe 1
                        client.get("/ready").status shouldBe HttpStatusCode.OK
                    }
                }
            }
        }

        "an archive without an entry opens it, as a loaded layer" {
            val lexicon = LexiconArchiveSource(file("l.tar.zst", archive()))
            val repo = repository(Members(up = false), lexicon).also { it.forceRefresh() }
            testApplication {
                serve(repo, lexicon)
                client.get("/ready").status shouldBe HttpStatusCode.OK
            }
        }

        "nothing to serve, and nothing that would try again or is expected: ready" {
            val lexicon = LexiconArchiveSource(file("l.tar.zst"))
            val manual = repository(Members(up = false), lexicon).also { it.forceRefresh() }
            testApplication {
                serve(manual, lexicon, interval = 0) // before that refresh it is not ready, like any other
                client.get("/ready").status shouldBe HttpStatusCode.OK
            }
            val without = repository(Members(up = false), null).also { it.forceRefresh() }
            testApplication {
                serve(without, null)
                client.get("/ready").status shouldBe HttpStatusCode.OK
            }
        }

        "a further archive is missing, a later read of the first fails: both are named, the words stay" {
            val first = file("a.tar.zst", archive("er.entity.order"))
            val second = file("b.tar.zst")
            val lexicon = LexiconArchiveSource(listOf(first, second))
            val repo = repository(Members(), lexicon).also { it.forceRefresh() }
            testApplication {
                serve(repo, lexicon)
                client.status().of("lexicon").let {
                    it.text("state") shouldBe "partial"
                    it.text("archives_served") shouldBe "1"
                    it.problem("skipped").text("archive") shouldBe second.toString()
                }
                Files.delete(first)
                repo.forceRefresh()
                client.status().of("lexicon").let {
                    it.text("targets") shouldBe "1"
                    it.problem("failing").text("archive") shouldBe first.toString()
                }
                client.get("/ready").status shouldBe HttpStatusCode.OK
            }
        }

        "an archive without an entry is loaded, not missing" {
            val lexicon = LexiconArchiveSource(file("l.tar.zst", archive()))
            val repo = repository(Members(), lexicon).also { it.forceRefresh() }
            testApplication {
                serve(repo, lexicon)
                client.status().of("lexicon").text("state") shouldBe "loaded"
                client.status().of("lexicon").text("targets") shouldBe "0"
            }
        }

        "a refresh that throws shows its error" {
            val broken =
                object : LoaderSource {
                    override suspend fun loadNextCache(): Map<String, List<Candidate>>? = error("the loader broke")
                }
            val repo = repository(broken, null)
            runCatching { repo.forceRefresh() }.isFailure shouldBe true
            testApplication {
                serve(repo, null)
                client.get("/ready").status shouldBe HttpStatusCode.ServiceUnavailable
                client.status().text("last_refresh_error") shouldContain "the loader broke"
            }
        }

        "the pages ask neither the archive's server nor the loader" {
            val asked = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/") { exchange ->
                asked.incrementAndGet()
                val error = """{"error":"lexicon not found"}""".toByteArray()
                exchange.sendResponseHeaders(404, error.size.toLong())
                exchange.responseBody.use { it.write(error) }
            }
            server.start()
            try {
                val lexicon = LexiconArchiveSource(emptyList(), listOf("http://127.0.0.1:${server.address.port}/a"))
                val members = Members()
                val repo = repository(members, lexicon).also { it.forceRefresh() }
                val before = asked.get() to members.asked
                testApplication {
                    serve(repo, lexicon)
                    repeat(5) { client.get("/ready").status shouldBe HttpStatusCode.OK }
                    repeat(5) { client.status().of("lexicon").text("state") shouldBe "not_loaded" }
                }
                (asked.get() to members.asked) shouldBe before
            } finally {
                server.stop(0)
            }
        }
    })
