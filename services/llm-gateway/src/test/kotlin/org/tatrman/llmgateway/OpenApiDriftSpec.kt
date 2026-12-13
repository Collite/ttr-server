// SPDX-License-Identifier: Apache-2.0
package org.tatrman.llmgateway

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.assertions.fail
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import org.tatrman.testkit.openapi.OpenApiDrift
import java.io.File

/**
 * `docs/openapi/openapi.json` is written by hand: the gateway declares no spec in code. This keeps it true to the
 * routes the running application registers (the storeless boot here; the routes that need Postgres and the admin
 * block carry `x-requires` and are checked by the component tier's OpenApiDriftComponentSpec). It runs in
 * `just docs-check`.
 */
class OpenApiDriftSpec :
    StringSpec({
        "every route the storeless gateway serves is in openapi.json, and the file names no other" {
            var drift = listOf<String>()
            testApplication {
                environment { config = MapApplicationConfig() }
                application {
                    module(ConfigFactory.load())
                    drift = OpenApiDrift.check(this, File("docs/openapi/openapi.json"))
                }
                startApplication()
            }
            if (drift.isNotEmpty()) fail("openapi.json drifted from the routes:\n" + drift.joinToString("\n"))
        }
    })
