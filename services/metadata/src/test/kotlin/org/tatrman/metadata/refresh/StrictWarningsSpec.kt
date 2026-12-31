// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.refresh

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import org.tatrman.metadata.health.SourceLoadBoard
import org.tatrman.metadata.health.modelHealthRoutes
import org.tatrman.ttr.metadata.LoadIssue
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.MetadataRegistry
import org.tatrman.ttr.metadata.source.BuiltinStockSource
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LoadWarning
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.source.ModelSource
import org.tatrman.ttr.metadata.source.SourceSnapshot
import java.nio.file.Files

/** The strict report's warnings reach the log and `/status` with the model that they are about, and stop nothing. */
class StrictWarningsSpec :
    StringSpec({
        "a text that has one name twice is served, and the log says it once, with the place" {
            Warned("world" to text("v1", TWICE)).use { f ->
                f.refresh().all { it.success } shouldBe true
                f.tables() shouldBe setOf("orders")
                val line = f.lines(DEFINED_TWICE).single()
                line.level shouldBe Level.WARN
                line.formattedMessage shouldMatch
                    Regex("model-load warning \\[world] \\S*content\\.ttrm:3:\\d+ — duplicate-qname: `orders` is .*")
                f.board
                    .states()
                    .single()
                    .consecutiveFailures shouldBe 0
                f.board.isReady(f.registry.readOrError().swappedAt) shouldBe true
            }
        }

        "it is in the issues of the status too" {
            Warned("world" to text("v1", TWICE)).use { f ->
                f.refresh()
                testApplication {
                    environment { config = MapApplicationConfig() }
                    application { routing { modelHealthRoutes(f.registry, f.board) } }
                    val status = Json.parseToJsonElement(client.get("/status").bodyAsText()).jsonObject
                    val issues = status.getValue("issues").jsonArray.map { it.jsonPrimitive.content }
                    issues.filter { DEFINED_TWICE in it } shouldHaveSize 1
                }
            }
        }

        "a second look at the same version logs nothing, and the next version that has it logs it again" {
            Warned("world" to text("v1", TWICE)).use { f ->
                repeat(3) { f.refresh() }
                f.lines(DEFINED_TWICE) shouldHaveSize 1
                f.sources["world"] = text("v2", "$TWICE\ndef table lines {}")
                repeat(2) { f.refresh() }
                f.tables() shouldBe setOf("orders", "lines")
                f.lines(DEFINED_TWICE) shouldHaveSize 2
                f.sources["world"] = text("v3", ONCE)
                f.refresh()
                f.lines(DEFINED_TWICE) shouldHaveSize 2
                f.registry
                    .readOrError()
                    .warnings
                    .filter { DEFINED_TWICE in it.message }
                    .shouldBeEmpty()
            }
        }

        // The report takes the reconciler's error of a package for a warning, and repeats its warnings.
        "what the reconciler says already is said once" {
            val mismatch = text("v1", "package elsewhere\n$ONCE", "db/content.ttrm")
            val own = LoadWarning("world", "old.ttrm", 4, 2, "an old spelling")
            Warned("world" to mismatch.copy(warnings = mismatch.warnings + own)).use { f ->
                f.refresh().all { it.success } shouldBe true
                val mismatches = f.lines("package-declaration-mismatch")
                mismatches.single().formattedMessage shouldContain "model-load error"
                f.lines("an old spelling") shouldHaveSize 1
                val said = f.registry.readOrError().warnings
                said.count { "package-declaration-mismatch" in it.message } shouldBe 1
                said.count { "an old spelling" in it.message } shouldBe 1
            }
        }

        "a notice of the report is no warning" {
            fun issue(
                severity: LoadIssue.Severity,
                message: String,
            ) = LoadIssue(LoadIssue.Category.BINDING_INCONSISTENCY, severity, null, message)
            val issues = listOf(issue(LoadIssue.Severity.INFO, "a notice"), issue(LoadIssue.Severity.WARNING, "a hint"))
            Warned("world" to text("v1", ONCE).copy(mdHopIssues = issues)).use { f ->
                f.refresh()
                f.lines("a notice").shouldBeEmpty()
                f.lines("a hint").single().formattedMessage shouldContain "[model]"
                f.lines("a hint").single().formattedMessage shouldContain "binding-inconsistency: a hint"
            }
        }

        "a model with an error is refused as before, and nothing is said of its warnings" {
            val broken = LoadWarning("world", "broken.ttrm", 1, 1, "broken")
            val refused = text("v2", TWICE).copy(droppedFiles = listOf(broken))
            Warned("world" to text("v1", ONCE), "other" to text("v1", OTHER, id = "other")).use { f ->
                f.refresh()
                f.sources["world"] = refused
                f.sources["other"] = text("v2", "$OTHER\ndef table other {}", id = "other")
                val results = f.refresh().associateBy { it.sourceId }
                results.getValue("world").errorMessage shouldContain "strict_swap_rejected: dropped-file broken.ttrm"
                results.getValue("other").snapshotSwapped shouldBe true
                // Only of what is published: the source that was refused is not in it.
                f.lines(DEFINED_TWICE).map { it.formattedMessage.substringBefore(']') } shouldContainExactly
                    listOf("model-load warning [other")
            }
        }

        "without the strict swap no report is made, and nothing is said" {
            Warned("world" to text("v1", TWICE), strict = false).use { f ->
                f.refresh().all { it.success } shouldBe true
                f.tables() shouldBe setOf("orders")
                f.lines(DEFINED_TWICE).shouldBeEmpty()
            }
        }
    }) {
    /** The refresher over [sources], which a case can change, and what it logs. */
    private class Warned(
        vararg of: Pair<String, SourceSnapshot>,
        strict: Boolean = true,
    ) : AutoCloseable {
        val sources = linkedMapOf(*of)
        val registry = MetadataRegistry()
        val board = SourceLoadBoard(strictSwap = strict).apply { sources.keys.forEach { register(it, it) } }
        private val ids = sources.keys.toList()
        private val refresher =
            GuardedRefresher(
                listOf(BuiltinStockSource()) + ids.map { id -> ModelSource { sources.getValue(id) } },
                listOf(BuiltinStockSource.SOURCE_ID) + ids,
                ModelReconciler(ModelDescriptor("warned", "warned")),
                registry,
                strict,
                ids.toSet(),
                board,
            )
        private val logger = LoggerFactory.getLogger(GuardedRefresher::class.java) as Logger
        private val log = ListAppender<ILoggingEvent>().apply { start() }.also(logger::addAppender)

        suspend fun refresh() = refresher.refresh("", true)

        fun lines(part: String): List<ILoggingEvent> = log.list.filter { part in it.formattedMessage }

        fun tables(): Set<String> =
            registry
                .readOrError()
                .model
                .objectByQname()
                .values
                .filter { it.kind == "table" }
                .map { it.qname.name }
                .toSet()

        override fun close() {
            logger.detachAppender(log)
            log.stop()
        }
    }

    private companion object {
        const val ONCE = "model db\ndef table orders {}"
        const val TWICE = "$ONCE\ndef table orders {}"
        const val OTHER = "model db\ndef table other {}"
        const val DEFINED_TWICE = "is defined 2 times in this text"

        /** A source with one [text], as it is loaded, under a version of its own. */
        fun text(
            version: String,
            text: String,
            path: String = "content.ttrm",
            id: String = "world",
        ): SourceSnapshot {
            val root = Files.createTempDirectory("strict-warnings")
            return try {
                val file = root.resolve(path)
                Files.createDirectories(file.parent)
                Files.writeString(file, text)
                FileBasedSource(id, 100, LocalFsStorage(id, root)).load().copy(version = version)
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    }
}
