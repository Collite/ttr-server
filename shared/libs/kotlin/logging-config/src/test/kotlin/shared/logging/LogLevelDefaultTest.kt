// SPDX-License-Identifier: Apache-2.0
package shared.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * `LOG_LEVEL` in the `logback.xml` a service ships: INFO where it is not set, and the call log follows it. A new
 * service is covered as soon as its file reads the variable.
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

        "every service that logs its gRPC calls reads LOG_LEVEL" {
            reading.keys shouldContainAll
                listOf(
                    "chrono",
                    "dispatch",
                    "geo",
                    "grounding-mcp",
                    "money",
                    "query",
                    "resolver",
                    "translate",
                    "validate",
                ).map { "services/$it" } + listOf("workers/worker-mssql", "workers/worker-postgres")
        }

        reading.toSortedMap().forEach { (service, file) ->
            "$service: LOG_LEVEL defaults to INFO, and sets the level of the call log" {
                val named = NAMED.findAll(file.readText()).map { it.groupValues[1] }.toList()
                named shouldContainAll listOf("grpc.in", "grpc.out")

                levels(file, named, set = null) shouldBe named.associateWith { Level.INFO }
                levels(file, named, set = "DEBUG") shouldBe named.associateWith { Level.DEBUG }
            }
        }
    }) {
    private companion object {
        val NAMED = Regex("<logger name=\"([^\"]+)\" level=\"\\\$\\{LOG_LEVEL")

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
