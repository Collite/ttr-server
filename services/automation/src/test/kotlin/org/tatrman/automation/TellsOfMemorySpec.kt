// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import io.grpc.Status
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.cibseven.bpm.engine.impl.jobexecutor.ExecuteJobHelper
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.runner.Upkeep
import org.tatrman.automation.staging.BoundedStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.workflow.HandBacks
import org.tatrman.automation.workflow.StagedSets
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** Whoever lets an error of the memory go no further says so in the one place by which the process ends. */
class TellsOfMemorySpec :
    StringSpec({
        val heap = OutOfMemoryError("Java heap space")
        val wrapped = IllegalStateException("not read", Status.CANCELLED.withCause(heap).asException())

        /** Whether the process would have ended by what [work] met. */
        suspend fun ends(work: suspend () -> Unit): Boolean {
            val told = CompletableFuture<Unit>()
            EndOfMemory.install(EndOfMemory(Duration.ofMinutes(1), { told.complete(Unit) }, {}, {}))
            try {
                runCatching { work() }
                return try {
                    told.get(500, TimeUnit.MILLISECONDS)
                    true
                } catch (_: TimeoutException) {
                    false
                }
            } finally {
                EndOfMemory.ofProcess = null
            }
        }

        fun storeThat(error: Throwable) =
            object : StagingStore {
                override fun putIfAbsent(
                    path: String,
                    bytes: ByteArray,
                ): Boolean = throw error

                override fun get(path: String): ByteArray = throw error

                override fun delete(path: String) = throw error
            }

        suspend fun answered(error: Throwable): HttpStatusCode {
            lateinit var response: HttpResponse
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) { installAutomationErrors() }
                    routing { get("/") { throw error } }
                }
                response = client.get("/")
            }
            return response.status
        }

        val places: Map<String, suspend (Throwable) -> Unit> =
            mapOf(
                "a wait of a loop" to { e -> pause(1) { throw e } },
                "a pass of a loop" to { e -> onePass { throw e } },
                "the poll" to { e -> refreshQuietly { throw e } },
                "the upkeep" to { e -> Upkeep(Duration.ofSeconds(1), mapOf("only" to { throw e })).pass() },
                "an error of the engine's job" to { e ->
                    HandBacks(mockk<ExecuteJobHelper.ExceptionLoggingHandler>(relaxed = true))
                        .exceptionWhileExecutingJob("1", e)
                },
                "a staged set that is read" to { e ->
                    StagedSets.read(storeThat(e), JsonObject(mapOf("ref" to JsonPrimitive("a"))))
                },
                "a request that ends as a 500" to { e -> answered(e) shouldBe HttpStatusCode.InternalServerError },
            )

        for ((place, meets) in places) {
            "$place tells" {
                // The staging store's client is caught as an exception; the error itself goes on to the step's entry.
                val forms = if ("staged" in place) listOf(wrapped) else listOf(heap, wrapped)
                for (error in forms) withClue("$error") { ends { meets(error) } shouldBe true }
                withClue("another error") { ends { meets(IllegalStateException("away")) } shouldBe false }
            }
        }

        "a refusal that was made of such an error tells, and any other does not" {
            fun refusal(cause: Throwable?) =
                AutomationException(ErrorCode.CONNECTOR_UNAVAILABLE, "away").also { e -> cause?.let(e::initCause) }
            ends { answered(refusal(heap)) } shouldBe true
            ends { refreshQuietly { throw refusal(heap) } } shouldBe true
            ends { answered(refusal(null)) } shouldBe false
        }

        "a store that refuses a set for lack of memory tells" {
            ends {
                BoundedStagingStore(
                    storeThat(IOException("closed", heap)),
                    10,
                ).putIfAbsent("a", ByteArray(1))
            } shouldBe
                true
        }

        "a thread of a library that such an error ends tells; that and any other error goes on to where it went before" {
            val first = Thread.getDefaultUncaughtExceptionHandler()
            val errors = System.err
            val another = IllegalStateException("another")
            try {
                val went = CopyOnWriteArrayList<Pair<String, Throwable>>()
                Thread.setDefaultUncaughtExceptionHandler { thread, error -> went += thread.name to error }
                EndOfMemory.hearEndedThreads()
                ends { thread(name = "selector") { throw heap }.join() } shouldBe true
                ends { thread(name = "worker") { throw another }.join() } shouldBe false
                went.toList() shouldBe listOf("selector" to heap, "worker" to another)

                val printed = ByteArrayOutputStream()
                Thread.setDefaultUncaughtExceptionHandler(null)
                EndOfMemory.hearEndedThreads()
                System.setErr(PrintStream(printed, true, Charsets.UTF_8))
                thread(name = "worker") { throw another }.join()
                printed.toString(Charsets.UTF_8) shouldStartWith
                    "Exception in thread \"worker\" java.lang.IllegalStateException: another"
            } finally {
                System.setErr(errors)
                Thread.setDefaultUncaughtExceptionHandler(first)
            }
        }

        "without a process of its own nothing happens" {
            EndOfMemory.ofProcess = null
            EndOfMemory.tell(heap)
        }
    })
