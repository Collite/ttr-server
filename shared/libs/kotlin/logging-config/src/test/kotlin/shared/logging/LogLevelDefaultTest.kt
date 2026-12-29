// SPDX-License-Identifier: Apache-2.0
package shared.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * `LOG_LEVEL` in the `logback.xml` a service ships: it sets the service's own log and its call log, and is INFO where
 * it is not set or is no level. A new service whose file reads the variable is added to [PACKAGES].
 */
class LogLevelDefaultTest :
    StringSpec({

        val root = File(System.getProperty("repoRoot"))
        val reading =
            listOf("infra", "services", "tools", "workers")
                .flatMap {
                    root
                        .resolve(it)
                        .listFiles()
                        .orEmpty()
                        .toList()
                }.map { it.resolve("src/main/resources/logback.xml") }
                .filter { it.isFile && "\${LOG_LEVEL" in it.readText() }
                .associateBy { it.relativeTo(root).invariantSeparatorsPath.substringBefore("/src/") }

        "every service that reads LOG_LEVEL is known here by its package" {
            reading.keys shouldBe PACKAGES.keys
        }

        reading.toSortedMap().forEach { (service, file) ->
            "$service: LOG_LEVEL sets its own log and its call log, and is INFO where it is not set or is no level" {
                val loggers = listOf(PACKAGES[service] ?: "no package", "grpc.in", "grpc.out")

                fun all(level: Level) = loggers.associateWith { level }

                levels(file, loggers, set = null) shouldBe all(Level.INFO)
                levels(file, loggers, set = "") shouldBe all(Level.INFO)
                levels(file, loggers, set = "WARNING") shouldBe all(Level.INFO)
                levels(file, loggers, set = "DEBUG") shouldBe all(Level.DEBUG)
                levels(file, loggers, set = "warn") shouldBe all(Level.WARN)
                // a library without a rule of its own
                levels(file, listOf("some.library"), set = null) shouldBe mapOf("some.library" to Level.INFO)
            }
        }

        "services/resolver: the libraries in it stay at INFO whatever LOG_LEVEL says" {
            val file = reading.getValue("services/resolver")
            val loggers = listOf(Logger.ROOT_LOGGER_NAME, "some.library")

            listOf(null, "DEBUG", "WARN").forEach { set ->
                levels(file, loggers, set) shouldBe loggers.associateWith { Level.INFO }
            }
        }
    }) {
    private companion object {
        val PACKAGES =
            mapOf(
                "services/automation" to "org.tatrman.automation",
                "services/chrono" to "org.tatrman.chrono",
                "services/dispatch" to "org.tatrman.dispatch",
                "services/geo" to "org.tatrman.geo",
                "services/grounding-mcp" to "org.tatrman.grounding.mcp",
                "services/money" to "org.tatrman.money",
                "services/query" to "org.tatrman.query",
                "services/resolver" to "org.tatrman.resolver",
                "services/translate" to "org.tatrman.translate",
                "services/validate" to "org.tatrman.validate",
                "workers/worker-mssql" to "org.tatrman.worker.mssql",
                "workers/worker-postgres" to "org.tatrman.worker.postgres",
            )

        fun levels(
            file: File,
            loggers: List<String>,
            set: String?,
        ): Map<String, Level> {
            val context = LoggerContext()
            set?.let { context.putProperty("LOG_LEVEL", it) }
            try {
                JoranConfigurator().also { it.context = context }.doConfigure(file)
                return loggers.associateWith { context.getLogger(it).effectiveLevel }
            } finally {
                context.stop()
            }
        }
    }
}
