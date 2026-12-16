// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tatrman.automation.bundle.LoadedRecipe
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestCombine
import org.tatrman.automation.bundle.ManifestIsland
import org.tatrman.automation.bundle.ManifestOutput
import org.tatrman.automation.bundle.ManifestPart
import org.tatrman.automation.bundle.ManifestRecipe
import org.tatrman.automation.bundle.RecipeManifest
import org.tatrman.automation.obs.NativeStepProbe
import org.tatrman.automation.obs.step
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.Staging
import java.util.concurrent.atomic.AtomicInteger

class NativeStepContextSpec :
    StringSpec({
        "shared work keeps its first execution parent across IO and survives cancellation of that waiter" {
            NativeStepProbe().use { probe ->
                val firstParent = probe.tracer.spanBuilder("first").startSpan()
                val laterParent = probe.tracer.spanBuilder("later waiter").startSpan()
                val secondParent = probe.tracer.spanBuilder("second run").startSpan()
                val first = runnerContext(stepRecipe(combine = true))
                val second = runnerContext(stepRecipe(combine = true))
                val workJob = SupervisorJob()
                val work = CoroutineScope(workJob + Dispatchers.Default)
                val firstRead = CompletableDeferred<SpanContext>()
                val secondRead = CompletableDeferred<SpanContext>()
                val finishRead = CompletableDeferred<Unit>()
                val calls = AtomicInteger()
                val door =
                    Door { read ->
                        withContext(Dispatchers.IO) {
                            calls.incrementAndGet()
                            if (read.run == first.id) {
                                firstRead.complete(Span.current().spanContext)
                                finishRead.await()
                            } else {
                                secondRead.complete(Span.current().spanContext)
                            }
                            ReadResult(stepTable)
                        }
                    }
                val firstRunner =
                    PartRunner(
                        first,
                        door,
                        Staging(LocalStagingStore(tempdir().toPath())) {},
                        work,
                        nativeTelemetry = probe.telemetry,
                    )
                val secondRunner =
                    PartRunner(
                        second,
                        door,
                        Staging(LocalStagingStore(tempdir().toPath())) {},
                        work,
                        nativeTelemetry = probe.telemetry,
                    )
                try {
                    withTimeout(10_000) {
                        coroutineScope {
                            val owner = async(firstParent.asContextElement()) { firstRunner.all() }
                            val entered = firstRead.await()
                            val waiter =
                                async(laterParent.asContextElement(), CoroutineStart.UNDISPATCHED) { firstRunner.all() }
                            owner.cancelAndJoin()
                            finishRead.complete(Unit)
                            waiter
                                .await()
                                .single()
                                .table.rows shouldBe stepTable.rows
                            withContext(secondParent.asContextElement()) {
                                secondRunner
                                    .all()
                                    .single()
                                    .table.rows shouldBe stepTable.rows
                                Span.current().spanContext shouldBe secondParent.spanContext
                            }
                            val groups = probe.spans.groupBy { it.traceId }
                            groups.keys shouldBe
                                setOf(firstParent.spanContext.traceId, secondParent.spanContext.traceId)
                            for ((parent, read) in listOf(firstParent to entered, secondParent to secondRead.await())) {
                                val spans = groups.getValue(parent.spanContext.traceId)
                                val port = spans.single { it.step("kind") == "port" }
                                val part = spans.single { it.step("kind") == "part" }
                                port.parentSpanId shouldBe parent.spanContext.spanId
                                part.parentSpanId shouldBe port.spanId
                                read.spanId shouldBe part.spanId
                            }
                            calls.get() shouldBe 2
                            probe.logs
                                .map { log -> log.keyValuePairs.single { it.key == "runId" }.value }
                                .groupingBy { it }
                                .eachCount() shouldBe
                                mapOf(first.id.toString() to 2, second.id.toString() to 2)
                        }
                    }
                } finally {
                    workJob.cancelAndJoin()
                    firstRunner.close()
                    secondRunner.close()
                    firstParent.end()
                    laterParent.end()
                    secondParent.end()
                }
            }
        }

        "cancelling the execution ends and logs its started port once and leaves unstarted work unobserved" {
            NativeStepProbe().use { probe ->
                val context = runnerContext(stepRecipe(combine = false))
                val workJob = SupervisorJob()
                val work = CoroutineScope(workJob + Dispatchers.Default)
                val entered = CompletableDeferred<Unit>()
                val door =
                    Door {
                        entered.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                val runner =
                    PartRunner(
                        context,
                        door,
                        Staging(LocalStagingStore(tempdir().toPath())) {},
                        work,
                        nativeTelemetry = probe.telemetry,
                    )
                try {
                    withTimeout(10_000) {
                        coroutineScope {
                            val waiter = async { shouldThrow<CancellationException> { runner.all() } }
                            entered.await()
                            workJob.cancel(CancellationException("owner stopped"))
                            workJob.join()
                            waiter.await().message shouldBe "owner stopped"
                        }
                    }
                    val unstarted =
                        PartRunner(
                            context,
                            door,
                            Staging(LocalStagingStore(tempdir().toPath())) {},
                            work,
                            nativeTelemetry = probe.telemetry,
                        )
                    unstarted.use { shouldThrow<CancellationException> { it.all() } }
                    probe.spans.single().step("outcome") shouldBe "cancelled"
                    probe.logs
                        .single()
                        .keyValuePairs
                        .associate { it.key to it.value } shouldBe
                        mapOf(
                            "runId" to context.id.toString(),
                            "step.kind" to "port",
                            "step.engine" to "query",
                            "step.outcome" to "cancelled",
                        )
                } finally {
                    workJob.cancelAndJoin()
                    runner.close()
                }
            }
        }
    })

private val stepColumns = listOf(ManifestColumn("value", "int"))
private val stepTable = Table(stepColumns, listOf(listOf(12L)))

private fun stepRecipe(combine: Boolean): LoadedRecipe {
    val part = ManifestPart("source", "erp_db", file = "source.sql", columns = stepColumns)
    val output =
        if (combine) {
            ManifestOutput(
                "rows",
                "direct.sql",
                columns = stepColumns,
                combine = ManifestCombine("combine.sql", parts = listOf("source")),
            )
        } else {
            ManifestOutput("rows", "direct.sql", columns = stepColumns, storage = "erp_db")
        }
    return LoadedRecipe(
        "step",
        RecipeManifest(
            3,
            islands = listOf(ManifestIsland("output", outputs = listOf(output))),
            waves = listOf(listOf("output")),
        ),
        ManifestRecipe("step", parts = if (combine) listOf(part) else emptyList()),
        mapOf("source.sql" to "SOURCE", "combine.sql" to "SELECT value FROM source", "direct.sql" to "DIRECT"),
    )
}
