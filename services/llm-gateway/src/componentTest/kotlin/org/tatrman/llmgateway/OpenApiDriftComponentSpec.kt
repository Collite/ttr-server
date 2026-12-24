// SPDX-License-Identifier: Apache-2.0
package org.tatrman.llmgateway

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.assertions.fail
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import org.tatrman.testkit.openapi.OpenApiDrift
import org.testcontainers.containers.PostgreSQLContainer
import java.io.File
import java.security.KeyPairGenerator
import java.util.Base64
import org.tatrman.testkit.containers.withMemoryLimit

/**
 * The other half of OpenApiDriftSpec: with Postgres and the admin block, the gateway mounts the inspect and admin
 * planes too, so every operation of `docs/openapi/openapi.json`, `x-requires` ones included, must be served.
 */
class OpenApiDriftComponentSpec :
    StringSpec({
        val pgc =
            PostgreSQLContainer("postgres:16-alpine")
                .withMemoryLimit()
                .withDatabaseName("llmgateway")
                .withUsername("tatrman")
                .withPassword("tatrman")
        lateinit var cfg: Config

        beforeSpec {
            pgc.start()
            val publicKey =
                KeyPairGenerator
                    .getInstance("RSA")
                    .apply { initialize(2048) }
                    .generateKeyPair()
                    .public
            cfg =
                ConfigFactory
                    .parseString(
                        """
                        db { enabled = true, host = "${pgc.host}", port = "${pgc.firstMappedPort}", database = "${pgc.databaseName}", user = "${pgc.username}", password = "${pgc.password}" }
                        admin {
                            enabled = true
                            realmPublicKey = "${Base64.getEncoder().encodeToString(publicKey.encoded)}"
                        }
                        """.trimIndent(),
                    ).withFallback(ConfigFactory.load())
                    .resolve()
        }
        afterSpec { pgc.stop() }

        "with Postgres and the admin block, the gateway serves exactly the operations of openapi.json" {
            var drift = listOf<String>()
            testApplication {
                environment { config = MapApplicationConfig() }
                application {
                    module(cfg)
                    drift = OpenApiDrift.check(this, File("docs/openapi/openapi.json"), setOf("postgres", "admin"))
                }
                startApplication()
            }
            if (drift.isNotEmpty()) fail("openapi.json drifted from the routes:\n" + drift.joinToString("\n"))
        }
    })
