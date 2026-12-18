// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import io.opentelemetry.api.common.AttributeKey
import kotlinx.coroutines.*
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.obs.RecipeObservationFixture
import org.tatrman.automation.queue.RunDelivery
import org.tatrman.automation.queue.RunWorkQueue
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RunWorkersTelemetrySpec :
    StringSpec({
        val result = EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList())

        "redelivery during a claim cannot start work and archive retries see an already ended observation" {
            val claiming = CompletableDeferred<RunDelivery>()
            val allowClaim = CountDownLatch(1)
            val archived = CompletableDeferred<Pair<Int, Int>>()
            val retried = CompletableDeferred<Unit>()
            val archivePending = AtomicBoolean()
            val bodies = AtomicInteger()
            RecipeObservationFixture().use { observations ->
                val queue =
                    ObservationQueue(
                        onClaim = {
                            claiming.complete(it)
                            check(allowClaim.await(5, TimeUnit.SECONDS))
                            true
                        },
                        onArchive = {
                            archived.complete(observations.spans.size to observations.logs.size)
                            archivePending.set(true)
                            error("transient archive failure")
                        },
                        onArchiveFinished = {
                            if (archivePending.compareAndSet(true, false)) {
                                retried.complete(Unit)
                                1
                            } else {
                                0
                            }
                        },
                    )
                withWorkers(queue, observations) { workers, run ->
                    try {
                        coroutineScope {
                            val work =
                                async {
                                    workers.evaluate(UUID.randomUUID(), run) {
                                        bodies.incrementAndGet()
                                        result
                                    }
                                }
                            try {
                                val delivery = withTimeout(5000) { claiming.await() }
                                queue.tickets.add(delivery)
                                withTimeout(5000) { while (queue.reads.get() < 2) delay(5) }
                                queue.claims.get() shouldBe 1
                                bodies.get() shouldBe 0
                                observations.spans.size shouldBe 0
                                observations.logs.size shouldBe 0
                            } finally {
                                allowClaim.countDown()
                            }
                            withTimeout(5000) { work.await() } shouldBe result
                            withTimeout(5000) { archived.await() } shouldBe (1 to 1)
                            withTimeout(5000) { retried.await() }
                            bodies.get() shouldBe 1
                            queue.claims.get() shouldBe 1
                            observations.spans.size shouldBe 1
                            observations.logs.size shouldBe 1
                        }
                    } finally {
                        allowClaim.countDown()
                    }
                }
            }
        }

        "a denied or broken claim archives with no observation or execution" {
            val failed = IllegalStateException("failed to commit claim")
            for (cause in listOf(null, failed)) {
                val archived = CompletableDeferred<Unit>()
                RecipeObservationFixture().use { observations ->
                    val queue =
                        ObservationQueue(
                            onClaim = { if (cause == null) false else throw cause },
                            onArchive = { archived.complete(Unit) },
                        )
                    withWorkers(queue, observations) { workers, run ->
                        val thrown =
                            shouldThrow<Exception> {
                                withTimeout(5000) {
                                    workers.evaluate(UUID.randomUUID(), run) { error("must not enter") }
                                }
                            }
                        if (cause == null) {
                            (thrown as AutomationException).code shouldBe ErrorCode.RUN_ABANDONED
                        } else {
                            thrown shouldBe cause
                        }
                        withTimeout(5000) { archived.await() }
                        observations.spans.size shouldBe 0
                        observations.logs.size shouldBe 0
                    }
                }
            }
        }

        "cancellation after a committed claim produces no observation when the owned body cannot start" {
            val committed = CompletableDeferred<Unit>()
            val archived = CompletableDeferred<Unit>()
            val completeClaim = CountDownLatch(1)
            val bodies = AtomicInteger()
            RecipeObservationFixture().use { observations ->
                val queue =
                    ObservationQueue(
                        onClaim = {
                            committed.complete(Unit)
                            check(completeClaim.await(5, TimeUnit.SECONDS))
                            true
                        },
                        onArchive = { archived.complete(Unit) },
                    )
                withWorkers(queue, observations) { workers, run ->
                    coroutineScope {
                        val work =
                            async {
                                workers.evaluate(UUID.randomUUID(), run) {
                                    bodies.incrementAndGet()
                                    result
                                }
                            }
                        try {
                            withTimeout(5000) { committed.await() }
                            run.cancel()
                        } finally {
                            completeClaim.countDown()
                        }
                        withTimeout(5000) { work.join() }
                        work.isCancelled shouldBe true
                        withTimeout(5000) { archived.await() }
                        bodies.get() shouldBe 0
                        observations.spans.size shouldBe 0
                        observations.logs.size shouldBe 0
                    }
                }
            }
        }

        "a worker cancelled after its claim, before the evaluation installs, still runs and observes the body" {
            val armed = AtomicBoolean()
            val owned = AtomicReference<CoroutineScope>()
            val archived = CompletableDeferred<Unit>()
            val bodies = AtomicInteger()
            RecipeObservationFixture().use { observations ->
                val queue =
                    ObservationQueue(
                        onClaim = {
                            armed.set(true)
                            true
                        },
                        onArchive = { archived.complete(Unit) },
                        deliver = { delivery ->
                            spyk(delivery).also { spy ->
                                // The first read after the claim is the observer call inside the owned body:
                                // the untraced worker calls the body there with no cancellation check.
                                every { spy.run } answers {
                                    if (armed.getAndSet(false)) owned.get().cancel()
                                    callOriginal()
                                }
                            }
                        },
                    )
                withWorkers(queue, observations) { workers, run ->
                    owned.set(run)
                    coroutineScope {
                        val work =
                            async {
                                workers.evaluate(UUID.randomUUID(), run) {
                                    bodies.incrementAndGet()
                                    result
                                }
                            }
                        withTimeout(5000) { work.join() }
                        work.isCancelled shouldBe true
                        withTimeout(5000) { archived.await() }
                        bodies.get() shouldBe 1
                        observations.logs.size shouldBe 1
                        val outcome = AttributeKey.stringKey("run.outcome")
                        observations.spans.map { it.attributes.get(outcome) } shouldBe listOf("succeeded")
                    }
                }
            }
        }
    })

private suspend fun withWorkers(
    queue: RunWorkQueue,
    observations: RecipeObservationFixture,
    check: suspend (RunWorkers, CoroutineScope) -> Unit,
) {
    val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val run = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val workers =
        RunWorkers(
            queue,
            parent,
            workers = 2,
            poll = Duration.ofMillis(5),
            maintenanceEvery = Duration.ofMillis(5),
            maintenance = {},
            report = {},
            recipeEvaluation = observations.telemetry,
        )
    try {
        check(workers, run)
    } finally {
        workers.shutdown()
        run.cancel()
        parent.cancel()
    }
}

private class ObservationQueue(
    private val onClaim: (RunDelivery) -> Boolean,
    private val onArchive: () -> Unit,
    private val onArchiveFinished: () -> Int = { 0 },
    private val deliver: (RunDelivery) -> RunDelivery = { it },
) : RunWorkQueue {
    val tickets = ConcurrentLinkedQueue<RunDelivery>()
    val reads = AtomicInteger()
    val claims = AtomicInteger()

    override fun enqueue(
        run: UUID,
        owner: UUID,
    ) {
        tickets.add(RunDelivery(run, owner))
    }

    override fun read(
        owner: UUID,
        visibilitySeconds: Int,
    ) = tickets.poll()?.also { reads.incrementAndGet() }?.let(deliver)

    override fun claim(delivery: RunDelivery): Boolean {
        claims.incrementAndGet()
        return onClaim(delivery)
    }

    override fun archive(delivery: RunDelivery) = onArchive()

    override fun archiveFinished(limit: Int) = onArchiveFinished()
}
