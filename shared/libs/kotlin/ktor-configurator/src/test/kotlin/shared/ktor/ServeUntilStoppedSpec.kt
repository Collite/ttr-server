// SPDX-License-Identifier: Apache-2.0
package shared.ktor

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import shared.ktor.Event.ENDS_ITSELF
import shared.ktor.Event.END_HANGS
import shared.ktor.Event.HELD_BEFORE
import shared.ktor.Event.JOB_LOST
import shared.ktor.Event.LONG_DRAIN
import shared.ktor.Event.PORT_CLOSED
import shared.ktor.Event.PORT_TAKEN
import shared.ktor.Event.SECOND_LOST
import shared.ktor.Event.SECOND_NEVER_OPEN
import shared.ktor.Event.SECOND_SILENT
import shared.ktor.Event.SLOW_START
import shared.ktor.Event.WAITS_ON
import shared.ktor.Knock.NO_ANSWER
import shared.ktor.Knock.OPEN
import shared.ktor.Knock.REFUSED
import java.io.File
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.TimeUnit

/** With which code a process ends, and that it does. A code belongs to a process, so each case has one of its own. */
class ServeUntilStoppedSpec :
    StringSpec({
        for (engine in listOf("cio", "netty")) {
            "$engine: a server whose job is lost ends the process with a code of its own and one error line" {
                val ended = serve(engine, JOB_LOST)

                ended.code shouldBe LOST_SERVER_EXIT_CODE
                ended.reports shouldHaveSize 1
                // Ended in order, not cut off.
                ended.said shouldContain ServedProcess.HOOK_RAN
            }

            "$engine: a port that closes while start waits on does the same" {
                val ended = serve(engine, PORT_CLOSED)

                ended.code shouldBe LOST_SERVER_EXIT_CODE
                ended.reports.single() shouldContain "${ended.port}"
                ended.said shouldContain ServedProcess.HOOK_RAN
            }

            "$engine: a process that is told to stop ends with today's code and reports nothing" {
                val ended = serve(engine, signal = true)

                ended.code shouldBe STOPPED
                ended.reports.shouldBeEmpty()
            }

            "$engine: a process that is told to stop while it still starts does the same" {
                val ended = serve(engine, SLOW_START, signal = true, first = ServedProcess.LOADING)

                ended.code shouldBe STOPPED
                ended.reports.shouldBeEmpty()
                ended.said shouldNotContain ServedProcess.ANSWERS
            }

            "$engine: a start that fails ends with today's code and its own error" {
                val ended = serve(engine, PORT_TAKEN)

                ended.code shouldBe 1
                ended.reports.shouldBeEmpty()
                ended.said.count { "BindException" in it } shouldBeGreaterThan 0
            }
        }

        for (loss in listOf(JOB_LOST, PORT_CLOSED)) {
            "$loss: an end that hangs does not hold the process" {
                val ended = serve("cio", loss, END_HANGS)

                ended.code shouldBe LOST_SERVER_EXIT_CODE
                ended.reports shouldHaveSize 1
            }

            "$loss: while the service ends in a way of its own, it has its time for that and keeps its code" {
                val ended = serve("cio", loss, ENDS_ITSELF)

                ended.code shouldBe ServedProcess.OWN_CODE
                ended.sinceAnswer shouldBeGreaterThan ServedProcess.DRAIN.toMillis()
                ended.reports.shouldBeEmpty()
            }
        }

        "a drain longer than three knocks and the time for the end stays a stop" {
            for (start in listOf(emptyArray<Event>(), arrayOf(WAITS_ON))) {
                val ended = serve("cio", LONG_DRAIN, *start, signal = true)

                withClue(start.toList()) { ended.code shouldBe STOPPED }
                ended.sinceSignal shouldBeGreaterThan ServedProcess.DRAIN.toMillis() - 100
                ended.reports.shouldBeEmpty()
            }
        }

        "a start longer than three knocks and the time for the end is left alone" {
            for (before in listOf(emptyArray<Event>(), arrayOf(HELD_BEFORE))) {
                val ended = serve("cio", SLOW_START, *before, seconds = 3)

                withClue(before.toList()) {
                    ended.said shouldContain ServedProcess.ANSWERS
                    ended.code.shouldBeNull()
                }
                ended.reports.shouldBeEmpty()
            }
        }

        "a second server that is named counts as the first does" {
            val ended = serve("cio", SECOND_LOST)

            ended.code shouldBe LOST_SERVER_EXIT_CODE
            ended.reports.single() shouldContain "${ended.second}"
        }

        "a port that was never open does not end the process" {
            val ended = serve("cio", SECOND_NEVER_OPEN, seconds = 3)

            ended.code.shouldBeNull()
            ended.reports.shouldBeEmpty()
        }

        "a port that is open and gives no answer does not end the process" {
            val ended = serve("cio", SECOND_SILENT, seconds = 8)

            ended.said.count { it.startsWith("no answer after") } shouldBe 1
            ended.code.shouldBeNull()
            ended.reports.shouldBeEmpty()
        }

        "only three refusals in a row, after the port was open, are a loss" {
            refusals(REFUSED, REFUSED, REFUSED, REFUSED) shouldBe null
            refusals(NO_ANSWER, REFUSED, REFUSED, REFUSED) shouldBe null
            refusals(OPEN, REFUSED, REFUSED) shouldBe null
            refusals(OPEN, REFUSED, REFUSED, REFUSED) shouldBe 4
            refusals(REFUSED, OPEN, OPEN, REFUSED, REFUSED, REFUSED) shouldBe 6
            refusals(OPEN, REFUSED, REFUSED, OPEN, REFUSED, REFUSED) shouldBe null
            refusals(OPEN, REFUSED, REFUSED, NO_ANSWER, REFUSED, REFUSED) shouldBe null
            refusals(OPEN, REFUSED, REFUSED, NO_ANSWER, REFUSED, REFUSED, REFUSED) shouldBe 7
            refusals(OPEN, NO_ANSWER, NO_ANSWER, NO_ANSWER, NO_ANSWER) shouldBe null
        }
    })

/** With the times of the services. The port closes long before the second knock, so the first one has to come at once. */
class ServeUntilStoppedInRealTimesSpec :
    StringSpec({
        "as the services start it, a lost server ends the process within thirty seconds" {
            val ended = serve("cio", PORT_CLOSED, seconds = 40, every = null)

            ended.code shouldBe LOST_SERVER_EXIT_CODE
            ended.sinceAnswer shouldBeLessThan 30_000 + ServedProcess.OPEN_FOR.toMillis()
        }
    })

/** What the virtual machine ends with after a SIGTERM. */
private const val STOPPED = 143

/** At which of the [knocks] the server counts as lost. */
private fun refusals(vararg knocks: Knock): Int? {
    val refusals = Refusals()
    return knocks.indexOfFirst { refusals.lost(it) }.takeIf { it >= 0 }?.plus(1)
}

private class Ended(
    val port: Int,
    val second: Int,
    /** Null when the process was alive at the end of the time given. */
    val code: Int?,
    val sinceAnswer: Long,
    val sinceSignal: Long,
    val said: List<String>,
) {
    /** The error lines of the function itself. */
    val reports = said.filter { "ERROR shared.ktor." in it }
}

private fun freePort() = ServerSocket(0, 1, ServedProcess.LOOPBACK).use { it.localPort }

/**
 * The knocks come every 200 ms and the end has half a second. With [every] null it is started as the services do.
 * What happens to it from outside happens after its line [first].
 */
private fun serve(
    engine: String,
    vararg events: Event,
    signal: Boolean = false,
    first: String = ServedProcess.ANSWERS,
    seconds: Long = 15,
    every: Duration? = Duration.ofMillis(200),
): Ended {
    val out = File.createTempFile("served", ".txt")
    val (port, second) = freePort() to freePort()
    val process =
        ProcessBuilder(
            listOf(
                File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx64m",
                "-cp",
                System.getProperty("java.class.path"),
                ServedProcess::class.java.name,
                engine,
                "$port",
                "$second",
                every?.toMillis()?.toString() ?: "-",
                "500",
            ) + events.map { it.name },
        ).redirectErrorStream(true).redirectOutput(out).start()
    try {
        val begun = System.nanoTime()
        while (process.isAlive && since(begun) < 30_000 && first !in out.readLines()) Thread.sleep(50)
        val answered = System.nanoTime()
        if (signal) {
            Thread.sleep(ServedProcess.OPEN_FOR.toMillis())
            process.destroy()
        }
        val told = System.nanoTime()
        val over = process.waitFor(seconds, TimeUnit.SECONDS)
        return Ended(
            port,
            second,
            if (over) process.exitValue() else null,
            since(answered),
            since(told),
            out.readLines(),
        )
    } finally {
        process.destroyForcibly().waitFor()
        out.delete()
    }
}

private fun since(nanos: Long) = (System.nanoTime() - nanos) / 1_000_000
