// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.ttr.metadata.model.OperationReturn
import shared.libs.db.common.DatabaseConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.UUID
import kotlin.io.path.exists

/** A process is killed after the write of a call has left it. What the next one sends is read from the target's own notes. */
class KilledCallsSpec :
    StringSpec({
        fun JsonObject.effect() = getValue("effects").jsonArray.single().jsonObject - "step" - "operation"

        fun texts(vararg values: Pair<String, String>) = values.associate { (k, v) -> k to JsonPrimitive(v) }

        fun killed(
            write: Calls,
            then: (WorkflowRig, UUID, List<String>) -> Unit,
        ) {
            WorkflowRig.reset()
            val dir = Files.createTempDirectory("killed-calls")
            WorkflowRig(write.workflows(dir)).use { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                val run = rig.request("killed")
                HeldProcess(dir, write.name, KilledCalls::class.java).use { process ->
                    process.awaiting("the call has left, or the process waits after it") {
                        val sent = HeldProcess.writes(dir).firstOrNull()
                        sent.takeIf { write != Calls.NEVER_LEFT || dir.resolve("waits").exists() }
                    }
                    process.kill()
                }
                rig.engine.start()
                val result = rig.sealed(run)
                result.text("status") shouldBe "done"
                then(rig, run, HeldProcess.writes(dir))
            }
        }

        "a write with a key leaves again with the same key, and is confirmed" {
            killed(Calls.KEYED) { rig, run, sends ->
                sends shouldContainExactly listOf("$run/release 1", "$run/release 2")
                rig.result(run)!!.effect() shouldBe texts("effect" to "done_confirmed", "code" to "0")
                rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 2")
            }
        }

        "a write whose only send never left leaves again, and is confirmed" {
            killed(Calls.NEVER_LEFT) { rig, run, sends ->
                // The first of them did not reach the target.
                sends shouldContainExactly listOf("$run/release 1", "$run/release 2")
                rig.result(run)!!.effect() shouldBe texts("effect" to "done_confirmed", "code" to "0")
                rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 2")
            }
        }

        "a write with a key that may be sent once does not leave again" {
            killed(Calls.ONCE) { rig, run, sends ->
                sends shouldContainExactly listOf("$run/release 1")
                rig.result(run)!!.effect() shouldBe texts("effect" to "done_not_confirmed", "why" to "restart")
            }
        }

        "a write without a key does not leave again" {
            killed(Calls.UNKEYED) { rig, run, sends ->
                sends shouldContainExactly listOf("- 1")
                rig.result(run)!!.effect() shouldBe texts("effect" to "done_not_confirmed", "why" to "restart")
            }
        }

        "of two replicas one is killed during its calls: every run is sealed, and no key is sent more than twice" {
            WorkflowRig.reset()
            val dir = Files.createTempDirectory("killed-of-two")
            WorkflowRig(Calls.KEYED.workflows(dir), WorkflowConfig("replica-1")).use { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                val runs = (1..40).map { rig.request("two-$it") }
                HeldProcess(dir, Calls.KEYED.name, KilledCalls::class.java).use { other ->
                    // It keeps every call it makes, so each of its threads is in one when it dies.
                    other.awaiting("the other replica is in several calls") {
                        HeldProcess.writes(dir).size.takeIf { it >= 5 }
                    }
                    rig.engine.start()
                    other.awaiting("this replica works too") { rig.lateness().firstOrNull() }
                    other.kill()
                }
                runs.forEach { run ->
                    val result = rig.sealed(run, Duration.ofSeconds(90))
                    result.text("status") shouldBe "done"
                    result.effect().getValue("effect") shouldBe JsonPrimitive("done_confirmed")
                }
                val sends = HeldProcess.writes(dir).groupingBy { it.substringBefore(' ') }.eachCount()
                sends.keys shouldHaveSize 40
                sends.forEach { (key, count) -> withClue(key) { count shouldBeInRange 1..2 } }
                sends.values.count { it == 2 } shouldBeInRange 5..40
            }
        }
    })

/** The write of a call, by its key and by how often it may leave. */
enum class Calls(
    private val keyed: Boolean,
    private val retry: Int,
) {
    KEYED(true, 3),
    ONCE(true, 1),
    UNKEYED(false, 3),

    /** The process that is killed is told that its send did not leave, and waits for the next one. */
    NEVER_LEFT(true, 2),
    ;

    /** Each send is noted in [dir] as `key attempt`; with [stay] its answer never comes. */
    fun workflows(
        dir: Path,
        stay: Boolean = false,
    ): Workflows {
        val outcomes = Outcomes(mapOf("0" to OperationReturn.Done), null)
        val waits = stay && this == NEVER_LEFT

        fun pause(wait: Duration) {
            if (waits) Files.writeString(dir.resolve("waits"), "")
            do Thread.sleep(wait) while (waits)
        }
        val step =
            Step("call", write = true, retryable = keyed, operation = "demo.orders.release", counted = true) { call ->
                val key = "${call.run}/${call.path}".takeIf { keyed }
                Sends(retry, Duration.ofSeconds(60), keyed, write = true, pause = ::pause)
                    .perform(call.sends(key)) { attempt, _ ->
                        Files.writeString(
                            dir.resolve("writes"),
                            "${key ?: "-"} $attempt\n",
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND,
                        )
                        if (waits) return@perform outcomes.sent(NO_WORKER) { JsonObject(emptyMap()) }
                        while (stay && !dir.resolve("open").exists()) Thread.sleep(20)
                        outcomes.sent(CallOutcome.Returned(0, emptyMap())) { JsonObject(emptyMap()) }
                    }
            }
        return StandIns(mapOf("release" to step), Duration.ofMinutes(5))
    }
}

private val NO_WORKER = CallOutcome.NotSent("no worker", again = true, "no_procedure_worker")

/** The process that is killed; its last argument names the [Calls] it makes. */
object KilledCalls {
    @JvmStatic
    fun main(args: Array<String>) {
        val (host, port, dir, calls) = args
        val db = HeldProcess.database(host, port)
        val service = DatabaseConnection(db).also { it.init() }.getDataSource()
        val workflows = Calls.valueOf(calls).workflows(Path.of(dir), stay = true)
        WorkflowEngine(db, service, workflows, WorkflowConfig("replica-0"), Pause(service)).start()
        Thread.sleep(Long.MAX_VALUE)
    }
}
