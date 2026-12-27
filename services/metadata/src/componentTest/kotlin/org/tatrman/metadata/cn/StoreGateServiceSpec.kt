// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.cn

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import org.postgresql.ds.PGSimpleDataSource
import org.tatrman.metadata.module
import org.tatrman.testkit.containers.withMemoryLimit
import org.tatrman.ttr.metadata.model.VocabularyVersion
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.time.Instant
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * The whole service on a real Postgres that is away at the start: not ready, then ready without a restart and with the
 * registrations in the model, and still ready when the database goes away again. No scheduled refresh runs.
 */
class StoreGateServiceSpec :
    FunSpec({
        /** One local port in front of the database: nothing listens before [open], nothing passes after [close]. */
        class Door(
            private val target: Int,
        ) {
            private val loopback = InetAddress.getByName("127.0.0.1")
            val port = ServerSocket(0, 1, loopback).use { it.localPort }
            private var server: ServerSocket? = null
            private val sockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()

            fun open() {
                val s = ServerSocket(port, 50, loopback).also { server = it }
                thread(isDaemon = true) {
                    runCatching {
                        while (true) {
                            val client = s.accept()
                            val db = Socket(loopback, target)
                            sockets += listOf(client, db)
                            pump(client, db)
                            pump(db, client)
                        }
                    }
                }
            }

            private fun pump(
                from: Socket,
                to: Socket,
            ) = thread(isDaemon = true) {
                runCatching { from.getInputStream().copyTo(to.getOutputStream()) }
                runCatching { to.close() }
            }

            fun close() {
                server?.close()
                sockets.forEach { runCatching { it.close() } }
            }
        }

        test("away at the start, back, away again") {
            val pg =
                PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                    .withMemoryLimit()
                    .withDatabaseName("metadata")
                    .withUsername("metadata")
                    .withPassword("metadata")
                    .also { it.start() }
            val door = Door(pg.getMappedPort(5432))
            try {
                PostgresCandidateStore(
                    PGSimpleDataSource().apply {
                        setURL(pg.jdbcUrl)
                        user = "metadata"
                        password = "metadata"
                    },
                ).register(VocabularyVersion("icd-10", "2026", null, Instant.EPOCH), "importer")
                val world = Files.createTempDirectory("store-gate")
                Files.writeString(world.resolve("db.ttrm"), "model db\ndef table orders {}")
                val cfg =
                    ConfigFactory
                        .parseMap(
                            mapOf(
                                "metadata.sources.github-model.remote-uri" to "",
                                "metadata.sources.github-model.fallback" to "",
                                "metadata.sources.local-model.enabled" to false,
                                "metadata.sources.second-model.enabled" to false,
                                "metadata.sources.world.type" to "filesystem",
                                "metadata.sources.world.path" to world.toString(),
                                "metadata.refresh-scheduler.interval-seconds" to 0,
                                "metadata.cn.db.host" to "127.0.0.1",
                                "metadata.cn.db.port" to door.port.toString(),
                                "metadata.cn.db.password" to "metadata",
                                "metadata.cn.auth.issuer" to "https://issuer.example",
                                "metadata.cn.auth.jwks-uri" to "https://issuer.example/certs",
                                "grpc.port" to 0,
                                "telemetry.enabled" to false,
                            ),
                        ).withFallback(ConfigFactory.load())
                        .resolve()
                testApplication {
                    environment { config = MapApplicationConfig() }
                    application { module(cfg) }
                    eventually(60.seconds) {
                        val ready = client.get("/ready")
                        ready.status shouldBe HttpStatusCode.ServiceUnavailable
                        ready.bodyAsText() shouldContain "the candidate store has not answered since the start"
                        client.get("/status").bodyAsText() shouldContain "\"state\":\"unavailable\""
                    }
                    door.open()
                    eventually(50.seconds) { client.get("/ready").status shouldBe HttpStatusCode.OK }
                    eventually(30.seconds) {
                        client.get("/status").bodyAsText() shouldContain "\"vocabulary_versions_served\":1"
                    }
                    door.close()
                    client.get("/ready").status shouldBe HttpStatusCode.OK
                }
            } finally {
                door.close()
                pg.stop()
            }
        }
    })
