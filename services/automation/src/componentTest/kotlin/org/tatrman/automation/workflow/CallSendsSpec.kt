// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.NamedValue
import org.tatrman.automation.runner.StandInDoor
import org.tatrman.automation.runner.StandInDoor.Meets
import org.tatrman.ttr.metadata.model.OperationReturn
import java.time.Duration
import java.util.UUID

/** A write that counts its sends in the ledger, up to the run's result, on a door with a target behind it. */
class CallSendsSpec :
    StringSpec({
        val done = CallOutcome.Returned(0, emptyMap())
        val lost = Meets.LostAnswer(done)
        val noWorker = Meets.Answer(CallOutcome.NotSent("no worker", again = true))

        fun step(
            door: StandInDoor,
            keyed: Boolean,
        ) = Step(
            kind = "call",
            write = true,
            retryable = keyed,
            operation = "demo.orders.release",
            counted = true,
        ) { call ->
            val key = "${call.run}/${call.path}"
            val outcomes = Outcomes(mapOf("0" to OperationReturn.Done), null)
            Sends(3, Duration.ofSeconds(20), keyed, write = true)
                .perform({ limit -> call.leave(key.takeIf { keyed }, limit) }) { _, rest ->
                    val args = if (keyed) listOf(NamedValue("action_id", "text", key)) else emptyList()
                    outcomes.sent(runBlocking { door.call(doorCall(key, args, rest)) }) { JsonObject(emptyMap()) }
                }
        }

        fun run(
            keyed: Boolean,
            vararg meets: Meets,
            block: (WorkflowRig, StandInDoor) -> Unit,
        ) {
            val door = StandInDoor("action_id").apply { script(*meets) }
            WorkflowRig.rig(StandIns(mapOf("release" to step(door, keyed)))) { block(it, door) }
        }

        fun JsonObject.effects() = (getValue("effects") as JsonArray).map { it.jsonObject - "step" - "operation" }

        fun texts(vararg values: Pair<String, String>) = values.associate { (k, v) -> k to JsonPrimitive(v) }

        "after a lost answer a keyed write leaves again with the same key, which the ledger had before" {
            run(keyed = true, lost, Meets.Answer(done)) { rig, door ->
                val before = mutableListOf<String>()
                door.onSend = {
                    val row = "SELECT concat_ws(' ', state, attempt, idempotency_key) FROM automation.effects"
                    before += rig.rows(row) { r -> r.getString(1) }
                }
                val run = rig.request("r")
                val result = rig.sealed(run)
                result.text("status") shouldBe "done"
                result.effects() shouldBe listOf(texts("effect" to "done_confirmed", "code" to "0"))
                door.sends.map { it.key } shouldContainExactly List(2) { "$run/release" }
                door.changes shouldBe 1
                before shouldContainExactly listOf("started 1 $run/release", "started 2 $run/release")
                rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 2")
            }
        }

        "without a key it leaves once, and the run goes on with a write that is not confirmed" {
            run(keyed = false, lost, Meets.Answer(done)) { rig, door ->
                val run = rig.request("r")
                val result = rig.sealed(run)
                result.text("status") shouldBe "done"
                result.effects() shouldBe listOf(texts("effect" to "done_not_confirmed", "why" to "no_answer"))
                door.sends.size shouldBe 1
                rig.journal(run) shouldContainExactly listOf("release not_confirmed ok done_not_confirmed 1")
            }
        }

        "a refusal by the policy fails the run, and is an effect of it" {
            run(keyed = true, Meets.Answer(CallOutcome.Refused("rule 7", "no grant"))) { rig, door ->
                val result = rig.sealed(rig.request("r"))
                result.text("status") shouldBe "failed"
                result.effects() shouldBe
                    listOf(
                        texts(
                            "effect" to "refused",
                            "refusedBy" to "policy",
                            "whose" to "rule 7",
                            "reason" to "no grant",
                        ),
                    )
                door.sends.size shouldBe 1
            }
        }

        "a write that never left fails the run after all its sends, and leaves no effect" {
            run(keyed = true, noWorker) { rig, door ->
                val run = rig.request("r")
                val result = rig.sealed(run)
                result.getValue("failure").jsonObject.text("message") shouldBe "the call was not sent: no worker"
                result.effects() shouldBe emptyList()
                door.sends.size shouldBe 3
                rig.journal(run) shouldContainExactly listOf("release not_sent failed - 3")
            }
        }

        "past the run's deadline nothing leaves again" {
            run(keyed = true, lost, Meets.Answer(done)) { rig, door ->
                door.onSend = { rig.expire(UUID.fromString(it.key!!.substringBefore('/'))) }
                val result = rig.sealed(rig.request("r"))
                result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                result.effects().map { it.getValue("effect") } shouldBe listOf(JsonPrimitive("done_not_confirmed"))
                door.sends.size shouldBe 1
            }
        }

        "an answer after the seal goes into the protocol's addendum, and changes nothing else" {
            run(keyed = true, Meets.Answer(done)) { rig, door ->
                door.onSend = {
                    val id = UUID.fromString(it.key!!.substringBefore('/'))
                    rig.due(id)
                    rig.sealed(id)
                }
                val run = rig.request("r")
                val result = rig.sealed(run)
                result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                result.effects() shouldBe listOf(texts("effect" to "done_not_confirmed", "why" to "deadline"))
                val journal = rig.journal(run)
                val late =
                    await("the late answer is recorded") {
                        rig
                            .rows(
                                "SELECT payload::text FROM automation.run_protocol WHERE run = ? AND section = 'addendum'",
                                run,
                            ) { Json.parseToJsonElement(it.getString(1)).jsonObject }
                            .singleOrNull()
                    }
                listOf("what", "step", "attempt", "state", "effect").map(late::text) shouldBe
                    listOf("late_answer", "release", "1", "finished", "done_confirmed")
                rig.result(run) shouldBe result
                rig.journal(run) shouldBe journal
            }
        }

        "a dry run sends no write, goes on, and marks the steps after it" {
            val door = StandInDoor("action_id")
            val steps =
                linkedMapOf("before" to read(), "release" to step(door, keyed = true), "after" to read())
            WorkflowRig.rig(StandIns(steps)) { rig ->
                val run = rig.request("r", dry = true)
                val result = rig.sealed(run)
                listOf("status", "dryRun").map(result::text) shouldBe listOf("done", "true")
                result.effects() shouldBe listOf(texts("effect" to "skipped"))
                door.sends.size shouldBe 0
                rig.journal(run) shouldContainExactly
                    listOf("before finished ok - 1", "release skipped ok skipped 0", "after finished ok - 1")
                rig.rows(
                    "SELECT concat_ws(' ', payload ->> 'step', payload ->> 'afterSkippedWrite') " +
                        "FROM automation.run_protocol WHERE run = ? AND section = 'step' ORDER BY seq",
                    run,
                ) { it.getString(1) } shouldContainExactly listOf("before", "release", "after true")
            }
        }

        "the count goes on over entries; before the first send even a write without a key is performed again" {
            val steps = StandIns(mapOf("release" to step(StandInDoor(), keyed = true)))
            WorkflowRig.rig(steps, start = false) { rig ->
                steps.all().forEach(rig.engine::deploy)
                val journal = Journal(rig.db, "replica-0")
                val run = rig.request("keyed")
                val keyed = step(StandInDoor(), keyed = true)

                fun leave() = journal.leave(run, "release", keyed, "k", 2)

                fun enter() = journal.enter(run, "release", keyed, "i")
                enter() shouldBe Entry.Perform(0)
                leave() shouldBe Leave.Go(1, "restart")
                enter() shouldBe Entry.Perform(1)
                leave() shouldBe Leave.Go(2, "restart")
                enter() shouldBe Entry.Perform(2)
                leave() shouldBe Leave.NoneLeft("restart")
                journal.broke(run, "release", IllegalStateException("cut"))
                leave() shouldBe Leave.NoneLeft("no_answer")

                val other = rig.request("unkeyed")
                val unkeyed = step(StandInDoor(), keyed = false)
                repeat(2) { journal.enter(other, "release", unkeyed, "i") shouldBe Entry.Perform(0) }
                journal.leave(other, "release", unkeyed, null, 1) shouldBe Leave.Go(1, "restart")
                journal.enter(other, "release", unkeyed, "i") shouldBe Entry.Answered("ok")
                rig.journal(other) shouldContainExactly listOf("release not_confirmed ok done_not_confirmed 1")
            }
        }

        "a write that was entered and never left has no effect when the deadline seals its run" {
            val steps = StandIns(mapOf("release" to step(StandInDoor(), keyed = true)))
            WorkflowRig.rig(steps, start = false) { rig ->
                steps.all().forEach(rig.engine::deploy)
                val run = rig.request("r")
                Journal(rig.db, "replica-0").enter(run, "release", step(StandInDoor(), keyed = true), "i")
                rig.due(run)
                rig.engine.start()
                val result = rig.sealed(run)
                result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                result.effects() shouldBe emptyList()
                rig.journal(run) shouldContainExactly listOf("release held failed - 0")
            }
        }
    })

private fun doorCall(
    key: String,
    args: List<NamedValue>,
    rest: Duration,
) = DoorCall(
    identity = RunIdentity(WorkflowRig.CALLER, RunAsRef.Caller, WorkflowRig.CALLER.principal, credential = null),
    connection = "erp",
    procedure = "erp.release_order",
    args = args,
    outs = emptyList(),
    checkOnly = false,
    correlationId = key,
    timeout = rest,
)
