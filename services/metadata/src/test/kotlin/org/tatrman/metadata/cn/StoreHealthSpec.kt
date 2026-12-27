// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.cn

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.metadata.health.SourceLoadBoard
import org.tatrman.metadata.health.modelHealthRoutes
import org.tatrman.metadata.module
import org.tatrman.metadata.startupConfig
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.AreaRecord
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.model.VocabularyVersion
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.MetadataRegistry
import org.tatrman.ttr.metadata.source.ModelSource
import org.tatrman.ttr.metadata.source.SourceSnapshot
import java.io.PrintWriter
import java.nio.file.Files
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.logging.Logger
import javax.sql.DataSource

/** `/status` `candidate_store` is what the store said last, not what a refresh or the model's version says; its first answer opens `/ready`. */
class StoreHealthSpec :
    StringSpec({

        class Down(
            private val error: () -> SQLException,
        ) : DataSource {
            var asked = 0

            override fun getConnection(): Connection {
                asked++
                throw error()
            }

            override fun getConnection(
                username: String?,
                password: String?,
            ): Connection = connection

            override fun getLogWriter(): PrintWriter? = null

            override fun setLogWriter(out: PrintWriter?) = Unit

            override fun setLoginTimeout(seconds: Int) = Unit

            override fun getLoginTimeout(): Int = 0

            override fun getParentLogger(): Logger = Logger.getGlobal()

            override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("no")

            override fun isWrapperFor(iface: Class<*>?): Boolean = false
        }

        suspend fun HttpClient.store(): JsonObject =
            Json
                .parseToJsonElement(get("/status").bodyAsText())
                .jsonObject["candidate_store"]!!
                .jsonObject

        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        fun on(store: CandidateStore) =
            CnSetup(CnSurface.On(CandidateService(store, CnTestKit.policy), CnTestKit.callers), store)

        "a store that was never asked, then one that fails: since when, why, and how many are not known" {
            var now = 1_000_000L
            val source = Down { SQLException("pool timeout", SQLException("connection refused", "08001")) }
            val store = PostgresCandidateStore(source, nowMillis = { now })
            testApplication {
                environment { config = MapApplicationConfig() }
                application { routing { modelHealthRoutes(MetadataRegistry(), SourceLoadBoard(), cn = on(store)) } }
                client.store().text("state") shouldBe "not_asked"
                source.asked shouldBe 0 // the page asks the store nothing

                shouldThrow<Exception> { store.vocabularyVersions() }
                val asked = source.asked
                val first = client.store()
                source.asked shouldBe asked
                first.text("state") shouldBe "unavailable"
                first.text("last_error") shouldBe "connection refused"
                first["vocabulary_versions"] shouldBe JsonNull
                first.text("failing_since") shouldBe Instant.ofEpochMilli(now).toString()

                // Within the pause between two migrations the store is not asked; the cause stays.
                now += 1_000
                shouldThrow<IllegalStateException> { store.vocabularyVersions() }
                source.asked shouldBe asked
                client.store() shouldBe first

                now += 60_000
                shouldThrow<Exception> { store.vocabularyVersions() }
                client.store().text("failing_since") shouldBe first.text("failing_since")
            }
        }

        "an address in the store's error is shown without its password" {
            val store =
                PostgresCandidateStore(
                    Down { SQLException("no route to jdbc:postgresql://u:s3cret-word@h/x", "08001") },
                )
            shouldThrow<Exception> { store.vocabularyVersions() }
            store.health.lastError shouldBe "no route to jdbc:postgresql://***@h/x"
        }

        "an answer ends the failure and keeps its time" {
            val at = Instant.parse("2026-12-27T10:00:00Z")
            val failed = StoreHealth().failed(at, "a").failed(at.plusSeconds(5), "b")
            failed.failingSince shouldBe at
            failed.lastError shouldBe "b"
            val answered = failed.answered(at.plusSeconds(9))
            answered shouldBe StoreHealth(StoreHealth.State.READY, lastAnswerAt = at.plusSeconds(9))
            answered.failed(at.plusSeconds(20), "c").let {
                it.failingSince shouldBe at.plusSeconds(20)
                it.lastAnswerAt shouldBe at.plusSeconds(9)
            }
        }

        "an empty store is ready with 0; a registration that the served model lacks shows as the difference" {
            val store = InMemoryCandidateStore()
            testApplication {
                environment { config = MapApplicationConfig() }
                application { routing { modelHealthRoutes(MetadataRegistry(), SourceLoadBoard(), cn = on(store)) } }
                client.store().let {
                    it.text("state") shouldBe "ready"
                    it.text("vocabulary_versions") shouldBe "0"
                }
                store.register(VocabularyVersion("icd-10", "2026", null, Instant.EPOCH), "importer")
                client.store().let {
                    it.text("vocabulary_versions") shouldBe "1"
                    it.text("vocabulary_versions_served") shouldBe "0"
                }
            }
        }

        /** Fails until [up]; says so in its health, as the Postgres store does. */
        class Flaky(
            private val inner: InMemoryCandidateStore = InMemoryCandidateStore(),
        ) : CandidateStore by inner {
            @Volatile var up = false

            @Volatile override var health = StoreHealth()

            override fun vocabularyVersions(): List<VocabularyVersion> {
                if (!up) {
                    health = health.failed(Instant.EPOCH, "away")
                    error("away")
                }
                return inner.vocabularyVersions().also { health = health.answered(Instant.EPOCH) }
            }
        }

        listOf(0, 1).forEach { registered ->
            "the gate, $registered registration(s): closed until the first answer, then open whatever the store does" {
                val registry = MetadataRegistry()
                val board = SourceLoadBoard()
                val model =
                    board.recording(
                        "m",
                        "files",
                        object : ModelSource {
                            override fun load() =
                                SourceSnapshot(
                                    sourceId = "m",
                                    priority = 100,
                                    version = "v1",
                                    areas =
                                        mapOf(
                                            "a" to
                                                AreaRecord(
                                                    name = "a",
                                                    description = "",
                                                    tags = emptyList(),
                                                    packages = listOf("a"),
                                                ),
                                        ),
                                )
                        },
                    )
                val store = Flaky()
                repeat(
                    registered,
                ) { store.register(VocabularyVersion("icd-10", "202$it", null, Instant.EPOCH), "importer") }
                // The refresh's own reading: it swallows the failure, and its version does not tell it from an empty store.
                val vocabulary = VocabularySource(store)
                val built =
                    ModelReconciler(ModelDescriptor(id = "t", name = "t"))
                        .reconcile(listOf(model.load(), vocabulary.load()))
                        .model
                registry.swap(built, ModelGraph.build(built))
                testApplication {
                    environment { config = MapApplicationConfig() }
                    application { routing { modelHealthRoutes(registry, board, cn = on(store)) } }
                    client.get("/ready").let {
                        it.status shouldBe HttpStatusCode.ServiceUnavailable
                        it.bodyAsText() shouldContain "away"
                    }
                    val failedVersion = vocabulary.load().version
                    store.up = true
                    // Empty: the same version, so nothing new is published. Not empty: read, but refused with its model.
                    (vocabulary.load().version == failedVersion) shouldBe (registered == 0)
                    client.store().text("vocabulary_versions_served") shouldBe "0"
                    client.get("/ready").status shouldBe HttpStatusCode.OK

                    store.up = false
                    vocabulary.load()
                    client.store().text("state") shouldBe "unavailable"
                    client.get("/ready").status shouldBe HttpStatusCode.OK
                }
            }
        }

        "while it waits the store is asked again by itself, and its registrations are published once" {
            val store = Flaky()
            store.register(VocabularyVersion("icd-10", "2026", null, Instant.EPOCH), "importer")
            runCatching { store.vocabularyVersions() }
            var published = 0
            val waiting = launch { askUntilAnswered(store, 20) { published++ } }
            delay(200)
            published shouldBe 0
            waiting.isActive shouldBe true
            store.up = true
            withTimeout(10_000) { waiting.join() }
            published shouldBe 1

            askUntilAnswered(store, 20) { published++ } // it has answered: nothing to wait for
            published shouldBe 1
        }

        fun world(vararg cn: Pair<String, Any>) =
            startupConfig(
                mapOf(
                    "metadata.sources.world.type" to "filesystem",
                    "metadata.sources.world.path" to
                        Files
                            .createTempDirectory("store-health")
                            .also { Files.writeString(it.resolve("db.ttrm"), "model db\ndef table orders {}") }
                            .toString(),
                ) + cn,
            )

        "the service, the store switched off: ready, and the page says what is missing" {
            testApplication {
                environment { config = MapApplicationConfig() }
                application { module(world("metadata.cn.db.host" to "db.example")) }
                client.post("/refresh").status shouldBe HttpStatusCode.OK
                client.get("/ready").status shouldBe HttpStatusCode.OK
                client.store().text("state") shouldBe "off"
                client.store().text("reason") shouldContain "METADATA_CN_DB_PASSWORD"
            }
        }

        "the service, the store on and away: the refresh succeeds, but not ready, and both pages say why" {
            testApplication {
                environment { config = MapApplicationConfig() }
                application {
                    module(
                        world(
                            "metadata.cn.db.host" to "127.0.0.1",
                            "metadata.cn.db.port" to "1",
                            "metadata.cn.db.password" to "s3cret-word",
                            "metadata.cn.auth.issuer" to "https://issuer.example",
                            "metadata.cn.auth.jwks-uri" to "https://issuer.example/certs",
                        ),
                    )
                }
                val refresh = client.post("/refresh")
                Json
                    .parseToJsonElement(refresh.bodyAsText())
                    .jsonObject["status"]
                    .shouldNotBeNull()
                    .jsonPrimitive.content shouldBe "ok"
                client.get("/ready").let {
                    it.status shouldBe HttpStatusCode.ServiceUnavailable
                    it.bodyAsText() shouldContain "the candidate store has not answered since the start"
                    it.bodyAsText() shouldContain "refused"
                    it.bodyAsText() shouldNotContain "s3cret-word"
                }
                client.get("/status").bodyAsText() shouldContain "\"ready\":false"
                client.store().text("state") shouldBe "unavailable"
                client.store().text("last_error") shouldContain "refused"
                client.get("/status").bodyAsText() shouldNotContain "s3cret-word"
            }
        }
    })
