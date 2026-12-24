// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.http.*
import org.slf4j.LoggerFactory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.OpenRequest
import org.tatrman.automation.apply.PlanPlacement
import org.tatrman.automation.apply.PreviewObligationStorage
import org.tatrman.automation.identity.*
import org.tatrman.automation.ledger.Claim
import org.tatrman.automation.runner.Open
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText
import org.tatrman.ttr.metadata.model.RunAsRef as ModelRunAs

/** Real producer evidence and checked actions; failure injection replaces only the placement boundary. */
class PlacementIsolationSpec :
    StringSpec({
        val original =
            BundleFixture.load(
                ApprovalFixture.copyTo(tempdir().toPath().resolve("branch"), fulfilment = true),
            )

        "unexpected warm-up failure is cached and both fulfilment and insert planning refuse before claiming" {
            val attempts = AtomicInteger()
            val failure = IllegalStateException("injected placement failure")
            val insert =
                RecipeManifest.JSON
                    .decodeFromString<RecipeManifest>(
                        Path
                            .of(
                                "src/test/resources/approval-evidence/obligations/release_order.bundle/manifest.json",
                            ).readText(),
                    ).let { manifest ->
                        val recipe = manifest.recipe!!.copy(name = "insert_order")
                        LoadedRecipe("insert_order", manifest.copy(recipe = recipe), recipe, emptyMap())
                    }
            val selected =
                original.copy(
                    recipes = original.recipes + (insert.name to insert),
                    programs =
                        original.programs + (
                            "morning_release" to
                                original.programs.getValue("morning_release").copy(recipe = insert.name)
                        ),
                    deployments =
                        original.deployments.mapValues { (_, deployment) ->
                            deployment.copy(runAs = ModelRunAs.Caller)
                        },
                    preparation =
                        BundlePreparation(original.model, original.packages, original.loadedAt) { _, _ ->
                            attempts.incrementAndGet()
                            throw failure
                        },
                )
            val logger = LoggerFactory.getLogger(ApprovalDependencies::class.java) as Logger
            val messages =
                ListAppender<ILoggingEvent>().also {
                    it.start()
                    logger.addAppender(it)
                }
            try {
                val ready = ApprovalDependencies.prepare(selected)
                ApprovalDependencies.prepare(ready)
                ready.recipes
                    .getValue("release_order")
                    .coverage.refusal shouldBe null
                ready.recipes
                    .getValue("insert_order")
                    .coverage.refusal shouldBe null
                ready.recipes
                    .getValue("insert_order")
                    .coverage.actions
                    .getValue("expect")
                    .transition shouldBe null
                attempts.get() shouldBe 1
                val warnings = messages.list.filter { it.formattedMessage.contains("obligation placement") }
                warnings.size shouldBe 1
                warnings.single().formattedMessage.contains("demo") shouldBe true
                repeat(2) {
                    (
                        shouldThrow<IllegalStateException> {
                            PreviewObligationStorage.resolve(ready, "demo")
                        } === failure
                    ) shouldBe true
                }
                var claims = 0
                val open =
                    Open(
                        { ready },
                        ApprovalReader { _, _, _ -> true },
                        ServiceTokens(emptyMap(), { error("no exchange") }),
                        {
                            claims++
                            Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                        },
                        { null },
                        { false },
                        Duration.ofSeconds(60),
                        Duration.ofMinutes(30),
                        BundleFixture.clock,
                        engineClient = "process-engine",
                    )
                val caller = Caller("s", "maya", emptySet(), TokenKind.PERSON, "t")

                fun refused(
                    recipe: String,
                    deployment: String,
                    port: JsonObject,
                ) = shouldThrow<IllegalStateException> {
                    open.open(recipe, OpenRequest(deployment = deployment, port = port), caller)
                }
                repeat(2) {
                    val key = buildJsonObject { put("key", "4711") }
                    (refused("release_order", "release_native_event", key) === failure) shouldBe true
                }
                val none = buildJsonObject { put("none", true) }
                (refused("insert_order", "release_native_morning", none) === failure) shouldBe true
                claims shouldBe 0
                attempts.get() shouldBe 1
            } finally {
                logger.detachAppender(messages)
                messages.stop()
            }
        }

        "plan placement fatal errors escape uncached while exceptions keep the original cached failure" {
            val recipe = original.recipes.getValue("release_order")
            val fatal = AssertionError("fatal plan placement")
            val failed = IllegalStateException("failed plan placement")
            for (failure in listOf(fatal, failed)) {
                val attempts = AtomicInteger()
                val selected =
                    original.copy(
                        preparation =
                            BundlePreparation(
                                original.model,
                                original.packages,
                                original.loadedAt,
                                placePlan = { _, _, _ ->
                                    attempts.incrementAndGet()
                                    throw failure
                                },
                            ),
                    )
                repeat(2) {
                    (shouldThrow<Throwable> { PlanPlacement.source(selected, "demo", recipe) } === failure) shouldBe
                        true
                    selected.prepared.planSources.size shouldBe if (failure === fatal) 0 else 1
                }
                attempts.get() shouldBe if (failure === fatal) 2 else 1
            }
        }

        "fatal placement errors are not cached or swallowed by warm-up" {
            val failure = AssertionError("fatal placement")
            val selected =
                original.copy(
                    preparation =
                        BundlePreparation(
                            original.model,
                            original.packages,
                            original.loadedAt,
                        ) { _, _ -> throw failure },
                )
            (shouldThrow<AssertionError> { ApprovalDependencies.prepare(selected) } === failure) shouldBe true
            selected.prepared.obligationPlacements.isEmpty() shouldBe true
        }
    })
