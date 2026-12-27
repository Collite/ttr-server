// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.NamedValue
import org.tatrman.automation.runner.StandInDoor
import org.tatrman.automation.runner.StandInDoor.Meets
import org.tatrman.ttr.metadata.model.OperationReturn
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The one check before a step and before each send of a write. The door shows that nothing left. */
class WriteGateSpec :
    StringSpec({
        val done = CallOutcome.Returned(0, emptyMap())
        val lost = Meets.LostAnswer(done)
        val noWorker = Meets.Answer(CallOutcome.NotSent("no worker", again = true))
        val broken = AtomicBoolean()

        fun release(
            door: StandInDoor,
            keyed: Boolean = true,
            between: (UUID) -> Unit = {},
        ) = Step("call", write = true, retryable = keyed, operation = "demo.orders.release", counted = true) { call ->
            val key = "${call.run}/${call.path}".takeIf { keyed }
            val outcomes = Outcomes(mapOf("0" to OperationReturn.Done), null)
            Sends(3, Duration.ofSeconds(20), keyed, write = true, pause = { between(call.run) })
                .perform(call.sends(key)) { _, rest ->
                    outcomes.sent(runBlocking { door.call(callOf(key, rest)) }) { JsonObject(emptyMap()) }
                }
        }

        fun door(vararg meets: Meets) = StandInDoor("action_id").apply { script(*meets) }

        fun JsonObject.effects() = (getValue("effects") as JsonArray).map { it.jsonObject - "step" - "operation" }

        fun JsonObject.failure() = getValue("failure").jsonObject.let { listOf(it["step"], it["kind"]) }

        fun failure(
            step: String?,
            kind: String,
        ) = listOf(step?.let(::JsonPrimitive) ?: JsonNull, JsonPrimitive(kind))

        fun notConfirmed(why: String): List<Map<String, JsonElement>> =
            listOf(mapOf("effect" to JsonPrimitive("done_not_confirmed"), "why" to JsonPrimitive(why)))

        /** A run of [step] alone whose engine does not run yet: the spec makes the entries itself. */
        fun byHand(
            step: Step,
            dry: Boolean = false,
            block: (WorkflowRig, Journal, UUID) -> Unit,
        ) = WorkflowRig.rig(StandIns(mapOf("release" to step)), start = false) { rig ->
            rig.workflows.all().forEach(rig.engine::deploy)
            block(rig, Journal(rig.db, "replica-0", rig.pause), rig.request("r", dry = dry))
        }

        for (cause in Holds.entries) {
            "${cause.heldBy}: a write that is not started is held, and nothing leaves" {
                val door = door(Meets.Answer(done))
                lateinit var hold: (UUID) -> Unit
                val before =
                    read {
                        hold(it.run)
                        StepAnswer.Done()
                    }
                WorkflowRig.rig(StandIns(linkedMapOf("before" to before, "release" to release(door)))) { rig ->
                    hold = { cause.set(rig, it) }
                    val run = rig.request("r")
                    val result = rig.sealed(run)
                    result.text("status") shouldBe "failed"
                    result.failure() shouldBe failure("release", cause.kind)
                    result.getValue("failure").jsonObject.text("message") shouldBe cause.message
                    result.effects() shouldBe emptyList()
                    door.sends.size shouldBe 0
                    rig.journal(run) shouldContainExactly listOf("before finished ok - 1", "release held failed - 0")
                    rig.protocol(run).last().text("heldBy") shouldBe cause.heldBy
                }
            }

            "${cause.heldBy}: a write whose first send lost its answer is not sent again" {
                val door = door(lost, Meets.Answer(done))
                WorkflowRig.rig(StandIns(mapOf("release" to release(door)))) { rig ->
                    door.onSend = { cause.set(rig, UUID.fromString(it.key!!.substringBefore('/'))) }
                    val run = rig.request("r")
                    val result = rig.sealed(run)
                    result.failure() shouldBe failure("release", cause.kind)
                    result.effects() shouldBe notConfirmed("no_answer")
                    door.sends.size shouldBe 1
                    rig.journal(run) shouldContainExactly listOf("release not_confirmed failed done_not_confirmed 1")
                }
            }

            "${cause.heldBy}: a write whose first send never left is held" {
                val door = door(noWorker, Meets.Answer(done))
                WorkflowRig.rig(StandIns(mapOf("release" to release(door)))) { rig ->
                    door.onSend = { cause.set(rig, UUID.fromString(it.key!!.substringBefore('/'))) }
                    val run = rig.request("r")
                    val result = rig.sealed(run)
                    result.failure() shouldBe failure("release", cause.kind)
                    result.effects() shouldBe emptyList()
                    door.sends.size shouldBe 1
                    rig.journal(run) shouldContainExactly listOf("release held failed - 1")
                }
            }

            "${cause.heldBy}: it holds between the entry and the first send" {
                val step = release(door())
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i") shouldBe Entry.Perform(0)
                    cause.set(rig, run)
                    journal.leave(run, "release", step, "k", 3, SoFar()) shouldBe Leave.Over("failed")
                    rig.journal(run) shouldContainExactly listOf("release held failed - 0")
                }
            }

            "${cause.heldBy}: a keyed write that was sent before a restart is not sent again" {
                val door = door(Meets.Answer(done))
                val step = release(door)
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    journal.leave(run, "release", step, "$run/release", 3, SoFar())
                    cause.set(rig, run)
                    rig.engine.start()
                    val result = rig.sealed(run)
                    result.failure() shouldBe failure("release", cause.kind)
                    result.effects() shouldBe notConfirmed("restart")
                    door.sends.size shouldBe 0
                }
            }

            "${cause.heldBy}: a dry run's write is held as its real run's would be" {
                val door = door(Meets.Answer(done))
                byHand(release(door), dry = true) { rig, _, run ->
                    cause.set(rig, run)
                    rig.engine.start()
                    val result = rig.sealed(run)
                    result.failure() shouldBe failure("release", cause.kind)
                    result.effects() shouldBe emptyList()
                    door.sends.size shouldBe 0
                }
            }
        }

        /** Lets [ask] wait for the run's row, which another transaction holds; [meanwhile] happens in that wait. */
        fun <T> waiting(
            rig: WorkflowRig,
            run: UUID,
            meanwhile: (Connection) -> Unit,
            ask: () -> T,
        ): T =
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { holder ->
                holder.autoCommit = false
                holder.query("SELECT 1 FROM automation.runs WHERE id = ? FOR UPDATE", run) {}
                val asked = CompletableFuture.supplyAsync(ask)
                await("it waits for the run's row") {
                    rig
                        .rows("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") { it.getInt(1) }
                        .single()
                        .takeIf { it > 0 }
                }
                meanwhile(holder)
                holder.commit()
                asked.get(20, TimeUnit.SECONDS)
            }

        for (cause in Holds.entries) {
            // The holder of the row changes it for the cancel only, as the ledger's own transactions do.
            fun comes(rig: WorkflowRig): (Connection) -> Unit =
                when (cause) {
                    Holds.CANCEL -> { holder ->
                        holder.exec("UPDATE automation.runs SET cancel_requested_at = clock_timestamp()")
                    }
                    Holds.DEADLINE -> { _ -> Thread.sleep(2500) }
                    Holds.PAUSE -> { _ -> rig.pause.set(true, null, "maya") }
                }

            fun near(rig: WorkflowRig) {
                if (cause == Holds.DEADLINE) {
                    rig.execute("UPDATE automation.runs SET deadline = clock_timestamp() + interval '2 seconds'")
                }
            }

            "${cause.heldBy}: it holds when it comes while the gate waits for the run's row" {
                val step = release(door())
                for (entered in listOf(false, true)) {
                    byHand(step) { rig, journal, run ->
                        if (entered) journal.enter(run, "release", step, "i")
                        near(rig)
                        withClue("entered: $entered") {
                            waiting(rig, run, comes(rig)) {
                                if (entered) {
                                    journal.leave(run, "release", step, "k", 3, SoFar()) shouldBe Leave.Over("failed")
                                } else {
                                    journal.enter(run, "release", step, "i") shouldBe Entry.Answered("failed")
                                }
                            }
                            rig.journal(run) shouldContainExactly listOf("release held failed - 0")
                            rig.protocol(run).single().text("heldBy") shouldBe cause.heldBy
                        }
                    }
                }
            }

            if (cause != Holds.PAUSE) {
                "${cause.heldBy}: a run is not done when it comes while the seal waits for the run's row" {
                    val step = read()
                    byHand(step) { rig, journal, run ->
                        journal.enter(run, "release", step, "i")
                        journal.finish(run, "release", step, 1, StepAnswer.Done())
                        near(rig)
                        waiting(rig, run, comes(rig)) { Sealing(rig.db).seal(run, null, null) }
                        rig.result(run)!!.failure() shouldBe failure(null, cause.kind)
                    }
                }
            }

            "${cause.heldBy}: a held entry leaves the row to the entry that has sent after it" {
                val step = release(door())
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    repeat(2) { journal.leave(run, "release", step, "k", 3, SoFar()) }
                    cause.set(rig, run)
                    journal.leave(run, "release", step, "k", 3, SoFar(1)).shouldBeInstanceOf<Leave.NoneLeft>()
                    rig.journal(run) shouldContainExactly listOf("release started - 2")
                }
            }
        }

        "a send gets what is left of the run when the gate has the run's row, not when it asked for it" {
            val step = release(door())
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                rig.execute("UPDATE automation.runs SET deadline = clock_timestamp() + interval '30 seconds'")
                val go =
                    waiting(rig, run, { Thread.sleep(2000) }) {
                        journal.leave(run, "release", step, "k", 3, SoFar())
                    }
                go.shouldBeInstanceOf<Leave.Go>().rest!! shouldBeLessThanOrEqualTo Duration.ofSeconds(28)
            }
        }

        "a write that does not count its sends is held the same way" {
            val step = write(retryable = true)
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i") shouldBe Entry.Perform(1)
                rig.pause.set(true, null, "maya")
                journal.enter(run, "release", step, "i") shouldBe Entry.Answered("failed")
                rig.journal(run) shouldContainExactly listOf("release not_confirmed failed done_not_confirmed 1")
            }
        }

        "the pause holds no step that writes nothing; after a cancel no step is entered, and the one in flight ends" {
            for (cause in listOf(Holds.PAUSE, Holds.CANCEL)) {
                lateinit var hold: (UUID) -> Unit
                val first =
                    read {
                        hold(it.run)
                        StepAnswer.Done()
                    }
                WorkflowRig.rig(StandIns(linkedMapOf("first" to first, "second" to read()))) { rig ->
                    hold = { cause.set(rig, it) }
                    val run = rig.request("r")
                    val result = rig.sealed(run)
                    if (cause == Holds.PAUSE) {
                        result.text("status") shouldBe "done"
                        rig.journal(run) shouldContainExactly listOf("first finished ok - 1", "second finished ok - 1")
                    } else {
                        result.failure() shouldBe failure("second", "cancelled")
                        rig.journal(run) shouldContainExactly listOf("first finished ok - 1", "second held failed - 1")
                    }
                }
            }
        }

        "a read between two sends goes on under the pause, and stops at a cancel" {
            for ((cause, sends) in listOf(Holds.PAUSE to 2, Holds.CANCEL to 1)) {
                var sent = 0
                lateinit var hold: (UUID) -> Unit
                val step =
                    Step("call", write = false, counted = true) { call ->
                        Sends(
                            3,
                            Duration.ofSeconds(20),
                            repeatable = true,
                            write = false,
                        ).perform(call.sends(null)) { n, _ ->
                            sent++
                            hold(call.run)
                            val noWorker = StepAnswer.Failed("no worker", FailureCode.of("UNAVAILABLE"))
                            if (n == 1) Sent.Again(noWorker) else Sent.Final(StepAnswer.Done())
                        }
                    }
                WorkflowRig.rig(StandIns(mapOf("lines" to step))) { rig ->
                    hold = { cause.set(rig, it) }
                    val result = rig.sealed(rig.request("r"))
                    sent shouldBe sends
                    result.text("status") shouldBe if (cause == Holds.PAUSE) "done" else "failed"
                    if (cause == Holds.CANCEL) result.failure() shouldBe failure("lines", "cancelled")
                }
            }
        }

        "under the pause a write that would not leave again anyway ends as without it, and the run goes on" {
            for (keyed in listOf(true, false)) {
                val door = door(Meets.Answer(done))
                val step = release(door, keyed)
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    repeat(if (keyed) 3 else 1) { journal.leave(run, "release", step, "k", 3, SoFar()) }
                    rig.pause.set(true, null, "maya")
                    rig.engine.start()
                    val result = rig.sealed(run)
                    result.text("status") shouldBe "done"
                    result.effects() shouldBe notConfirmed("restart")
                    door.sends.size shouldBe 0
                }
            }
        }

        val never = StepAnswer.NotSent("no worker at db1.internal", FailureCode.of("no_procedure_worker"))

        /** What a process leaves behind that dies in the wait after so many [sends], none of which left. */
        fun Journal.died(
            run: UUID,
            step: Step,
            sends: Int,
        ) {
            enter(run, "release", step, "i")
            for (n in 1..sends) {
                leave(run, "release", step, "k", 3, SoFar(n - 1))
                met(run, "release", step, n, never)
            }
        }

        "after a restart a write whose every send never left goes on, and is confirmed when the target answers" {
            val door = door(Meets.Answer(done))
            val step = release(door)
            byHand(step) { rig, journal, run ->
                journal.died(run, step, sends = 1)
                rig.engine.start()
                val result = rig.sealed(run)
                result.text("status") shouldBe "done"
                result.effects() shouldBe
                    listOf(mapOf("effect" to JsonPrimitive("done_confirmed"), "code" to JsonPrimitive("0")))
                door.sends.size shouldBe 1
                rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 2")
            }
        }

        "after a restart such a write fails its step when the next send does not leave either" {
            val door = door(Meets.Answer(CallOutcome.NotSent("wrong model", again = false, "procedure_plan_changed")))
            val step = release(door)
            byHand(step) { rig, journal, run ->
                journal.died(run, step, sends = 1)
                rig.engine.start()
                val result = rig.sealed(run)
                result.failure() shouldBe failure("release", "step")
                result.getValue("failure").jsonObject.text("message") shouldBe
                    "procedure_plan_changed: the call was changed on its way, and was not made"
                result.effects() shouldBe emptyList()
                door.sends.size shouldBe 1
                rig.journal(run) shouldContainExactly listOf("release not_sent failed - 2")
            }
        }

        "after a restart such a write with no send left fails its step, and nothing leaves" {
            for ((keyed, sends) in listOf(true to 3, false to 1)) {
                val door = door(Meets.Answer(done))
                val step = release(door, keyed)
                byHand(step) { rig, journal, run ->
                    journal.died(run, step, sends)
                    rig.engine.start()
                    val result = rig.sealed(run)
                    result.failure() shouldBe failure("release", "step")
                    result.getValue("failure").jsonObject.text("message") shouldBe
                        "no_procedure_worker: no worker that can do this is ready"
                    result.effects() shouldBe emptyList()
                    door.sends.size shouldBe 0
                    rig.journal(run) shouldContainExactly listOf("release not_sent failed - $sends")
                    rig.protocol(run).last().text("error") shouldBe "no worker at db1.internal"
                }
            }
        }

        "after a restart past the deadline such a write is held" {
            for (keyed in listOf(true, false)) {
                val door = door(Meets.Answer(done))
                val step = release(door, keyed)
                byHand(step) { rig, journal, run ->
                    journal.died(run, step, sends = 1)
                    rig.expire(run)
                    rig.engine.start()
                    val result = rig.sealed(run)
                    result.failure() shouldBe failure("release", "deadline")
                    result.effects() shouldBe emptyList()
                    door.sends.size shouldBe 0
                    rig.journal(run) shouldContainExactly listOf("release held failed - 1")
                }
            }
        }

        "a send in flight at the restart, or a row of an older version, leaves the write not confirmed" {
            for (older in listOf(false, true)) {
                val door = door(Meets.Answer(CallOutcome.NotSent("wrong model", again = false)))
                val step = release(door)
                byHand(step) { rig, journal, run ->
                    journal.died(run, step, sends = 1)
                    if (older) {
                        rig.execute("UPDATE automation.effects SET sends = NULL")
                    } else {
                        journal.leave(run, "release", step, "k", 3, SoFar(1))
                    }
                    rig.engine.start()
                    val result = rig.sealed(run)
                    result.text("status") shouldBe "done"
                    result.effects() shouldBe notConfirmed("restart")
                    door.sends.size shouldBe 1
                }
            }
        }

        "a read with two live entries at the deadline ends the run by the deadline" {
            val step = Step("call", write = false, counted = true) { StepAnswer.Done() }
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                repeat(2) { journal.leave(run, "release", step, null, null, SoFar()) }
                rig.expire(run)
                journal.leave(run, "release", step, null, 3, SoFar(1)).shouldBeInstanceOf<Leave.NoneLeft>()
                journal.finish(run, "release", step, 1, StepAnswer.Failed("no worker", FailureCode.of("UNAVAILABLE")))
                Sealing(rig.db).seal(run, "step", "release")
                rig
                    .result(run)!!
                    .getValue("failure")
                    .jsonObject
                    .text("message") shouldBe
                    "the run's deadline passed; step release kept failing: UNAVAILABLE"
                rig.result(run)!!.failure() shouldBe failure("release", "deadline")
            }
        }

        "a cancelled run ends cancelled, whatever ends it" {
            val step = read()
            for ((kind, at) in listOf("fail" to "refuse", "deadline" to null, "step" to "release", null to null)) {
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    rig.cancel(run)
                    // The step in flight ends by itself, and its own error stays in the protocol.
                    journal.finish(run, "release", step, 1, StepAnswer.Failed("no such table", FailureCode.OWN))
                    if (kind == "deadline") rig.expire(run)
                    Sealing(rig.db).seal(run, kind, at, message = "the order is closed")
                    withClue("$kind") { rig.result(run)!!.failure() shouldBe failure(null, "cancelled") }
                    rig.protocol(run).single().text("error") shouldBe "no such table"
                }
            }
        }

        "a write in flight when the timer seals a cancelled run is not confirmed for the deadline's sake" {
            val step = release(door())
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                journal.leave(run, "release", step, "k", 3, SoFar())
                rig.cancel(run)
                rig.expire(run)
                Sealing(rig.db).seal(run, "deadline", null)
                rig.result(run)!!.failure() shouldBe failure(null, "cancelled")
                rig.result(run)!!.effects() shouldBe notConfirmed("deadline")
            }
        }

        "a write that never left is held by the cancel when the timer seals a cancelled run" {
            val step = release(door())
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                journal.leave(run, "release", step, "k", 3, SoFar())
                journal.met(
                    run,
                    "release",
                    step,
                    1,
                    StepAnswer.NotSent("no worker", FailureCode.of("no_procedure_worker")),
                )
                rig.cancel(run)
                rig.expire(run)
                Sealing(rig.db).seal(run, "deadline", null)
                rig.protocol(run).single().text("heldBy") shouldBe "cancel"
                rig.result(run)!!.failure() shouldBe failure("release", "cancelled")
            }
        }

        "when several causes hold, the cancel counts before the deadline, and the deadline before the pause" {
            val step = release(door())
            for ((causes, first) in listOf(
                Holds.entries.toList() to Holds.CANCEL,
                listOf(Holds.PAUSE, Holds.DEADLINE) to Holds.DEADLINE,
            )) {
                byHand(step) { rig, journal, run ->
                    causes.forEach { it.set(rig, run) }
                    journal.enter(run, "release", step, "i") shouldBe Entry.Answered("failed")
                    rig.protocol(run).single().text("heldBy") shouldBe first.heldBy
                    Sealing(rig.db).seal(run, "step", "release")
                    rig.result(run)!!.failure() shouldBe failure("release", first.kind)
                }
            }
        }

        "when the deadline's timer seals the run between two sends, the row says what became of them" {
            for ((meets, effects, state) in listOf(
                Triple(noWorker, emptyList(), "release held failed - 2"),
                Triple(lost, notConfirmed("no_answer"), "release not_confirmed done_not_confirmed 2"),
            )) {
                val door = door(meets, meets, Meets.Answer(done))
                lateinit var between: (UUID) -> Unit
                WorkflowRig.rig(StandIns(mapOf("release" to release(door) { between(it) }))) { rig ->
                    between = {
                        if (door.sends.size == 2) {
                            rig.due(it)
                            rig.sealed(it)
                        }
                    }
                    val run = rig.request("r")
                    val result = rig.sealed(run)
                    result.failure()[1] shouldBe JsonPrimitive("deadline")
                    result.effects() shouldBe effects
                    door.sends.size shouldBe 2
                    rig.journal(run) shouldContainExactly listOf(state)
                    val record = rig.protocol(run).single()
                    record.text("attempt") shouldBe "2"
                    record.text("message") shouldBe
                        if (meets == lost) "the answer was lost" else "the call was not sent: no worker"
                }
            }
        }

        "the seal says of each write what is known of its sends" {
            val never = StepAnswer.NotSent("no worker", FailureCode.of("no_procedure_worker"))
            val gone = StepAnswer.Wrote("done_not_confirmed", JsonObject(mapOf("why" to JsonPrimitive("no_answer"))))
            val step = release(door())
            for ((met, why) in listOf(
                listOf(never, null) to "deadline",
                listOf(gone, null) to "no_answer",
                listOf(gone, never) to "no_answer",
                listOf(never, gone) to "no_answer",
                // Nobody has said what the first send met: its process ended.
                listOf(null, gone) to "restart",
                listOf(null, never) to "restart",
                listOf(null, null) to "restart",
                listOf(never, never) to null,
            )) {
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    repeat(2) { journal.leave(run, "release", step, "k", 3, SoFar()) }
                    met.forEachIndexed { i, answer -> answer?.let { journal.met(run, "release", step, i + 1, it) } }
                    rig.expire(run)
                    Sealing(rig.db).seal(run, "deadline", null)
                    withClue("$met") {
                        rig.result(run)!!.effects() shouldBe (why?.let(::notConfirmed) ?: emptyList())
                        rig.result(run)!!.failure() shouldBe failure("release".takeIf { why == null }, "deadline")
                    }
                }
            }
        }

        "a write whose answer an exception has lost is not confirmed for that, when the timer seals its run" {
            val step = release(door())
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                journal.leave(run, "release", step, "k", 3, SoFar())
                journal.broke(run, "release", IllegalStateException("the answer could not be read"), lost = 1)
                rig.expire(run)
                Sealing(rig.db).seal(run, "deadline", null)
                rig.result(run)!!.effects() shouldBe notConfirmed("no_answer")
            }
        }

        "an exception before a send lost no answer: the send in flight at the deadline is told as that" {
            val step = release(door())
            for (sends in listOf(0, 1)) {
                byHand(step) { rig, journal, run ->
                    journal.died(run, step, sends)
                    journal.broke(run, "release", IllegalStateException("no connection"))
                    journal.enter(run, "release", step, "i")
                    journal.leave(run, "release", step, "k", 3, SoFar())
                    rig.expire(run)
                    Sealing(rig.db).seal(run, "deadline", null)
                    withClue("$sends") { rig.result(run)!!.effects() shouldBe notConfirmed("deadline") }
                }
            }
        }

        "an exception before the first send, in the engine: the send after it is in flight at the deadline" {
            val door = door(Meets.Answer(done))
            val sending = release(door)
            val step =
                Step(
                    "call",
                    write = true,
                    retryable = true,
                    operation = "demo.orders.release",
                    counted = true,
                ) { call ->
                    if (broken.compareAndSet(false, true)) error("no connection")
                    sending.perform(call)
                }
            broken.set(false)
            WorkflowRig.rig(StandIns(mapOf("release" to step))) { rig ->
                door.onSend = {
                    val run = UUID.fromString(it.key!!.substringBefore('/'))
                    rig.due(run)
                    rig.sealed(run)
                }
                rig.sealed(rig.request("r"), Duration.ofSeconds(60)).effects() shouldBe notConfirmed("deadline")
            }
        }

        "an exception that takes the answer of a send with it, in the engine: the write has lost an answer" {
            val door = door(Meets.Answer(done))
            val sending = release(door)
            val lost = AtomicBoolean()
            val step =
                Step(
                    "call",
                    write = true,
                    retryable = true,
                    operation = "demo.orders.release",
                    counted = true,
                ) { call ->
                    sending
                        .perform(
                            call,
                        ).also { if (lost.compareAndSet(false, true)) error("the answer could not be read") }
                }
            WorkflowRig.rig(StandIns(mapOf("release" to step))) { rig ->
                door.onSend = {
                    if (door.sends.size == 2) {
                        val run = UUID.fromString(it.key!!.substringBefore('/'))
                        rig.due(run)
                        rig.sealed(run)
                    }
                }
                rig.sealed(rig.request("r"), Duration.ofSeconds(60)).effects() shouldBe notConfirmed("no_answer")
                door.sends.size shouldBe 2
            }
        }

        "a read that breaks keeps nothing of its sends; an error whose origin nobody knows is not repeated" {
            val step = Step("call", write = false, counted = true) { StepAnswer.Done() }
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                journal.leave(run, "release", step, null, 3, SoFar())
                journal.broke(run, "release", IllegalStateException("cut"), lost = 1)
                rig.rows("SELECT sends::text FROM automation.effects") { it.getString(1) } shouldBe listOf(null)
                rig.execute(
                    "UPDATE automation.effects SET state = 'failed', outcome = 'failed', " +
                        "error = 'db1.internal is away', failure_code = NULL",
                )
                Sealing(rig.db).seal(run, "step", "release")
                rig
                    .result(run)!!
                    .getValue("failure")
                    .jsonObject
                    .text("message") shouldBe
                    "step-broken: an unexpected error ended the step"
            }
        }

        "a late report of a living entry corrects the row while it is not finished" {
            val step = release(door())
            for (final in listOf(false, true)) {
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    repeat(2) { journal.leave(run, "release", step, "k", 3, SoFar()) }
                    journal.met(run, "release", step, 2, never)
                    if (final) {
                        journal.finish(run, "release", step, 0, never.copy(own = 1)) shouldBe null
                    } else {
                        journal.met(run, "release", step, 1, never)
                    }
                    rig.expire(run)
                    Sealing(rig.db).seal(run, "deadline", null)
                    withClue("$final") { rig.result(run)!!.effects() shouldBe emptyList() }
                }
            }
        }

        "a row that the version before this one wrote is read as it was meant" {
            val step = release(door())
            for ((sends, why) in listOf(
                """{"neverLeft": 2}""" to null,
                """{"neverLeft": 1}""" to "deadline",
                """{"neverLeft": 0}""" to "restart",
                """{"neverLeft": 0, "why": "no_answer"}""" to "no_answer",
            )) {
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    rig.execute("UPDATE automation.effects SET attempt = 2, sends = ?::jsonb", sends)
                    rig.expire(run)
                    Sealing(rig.db).seal(run, "deadline", null)
                    withClue(sends) {
                        rig.result(run)!!.effects() shouldBe (why?.let(::notConfirmed) ?: emptyList())
                    }
                }
            }
        }

        "a row that a version before this one left says nothing of its sends: what was counted may have run" {
            val door = door(Meets.Answer(done))
            val step = release(door)
            for ((attempt, effects) in listOf(0 to emptyList(), 2 to notConfirmed("restart"))) {
                byHand(step) { rig, journal, run ->
                    journal.enter(run, "release", step, "i")
                    rig.execute("UPDATE automation.effects SET attempt = ?, sends = NULL", attempt)
                    rig.expire(run)
                    Sealing(rig.db).seal(run, "deadline", null)
                    rig.result(run)!!.effects() shouldBe effects
                }
            }
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                rig.execute("UPDATE automation.effects SET attempt = 2, sends = NULL")
                rig.engine.start()
                rig.sealed(run).text("status") shouldBe "done"
                door.sends.size shouldBe 1
                rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 3")
            }
        }

        "what a send met after its run was sealed is kept beside the result" {
            val step = release(door())
            byHand(step) { rig, journal, run ->
                journal.enter(run, "release", step, "i")
                journal.leave(run, "release", step, "k", 3, SoFar())
                rig.expire(run)
                Sealing(rig.db).seal(run, "deadline", null)
                val result = rig.result(run)!!
                journal.met(
                    run,
                    "release",
                    step,
                    1,
                    StepAnswer.NotSent("no worker", FailureCode.of("no_procedure_worker")),
                )
                rig.result(run) shouldBe result
                result.effects() shouldBe notConfirmed("deadline")
                val late = rig.protocol(run, "addendum").single()
                listOf("what", "state", "error").map(late::text) shouldBe listOf("late_answer", "not_sent", "no worker")
            }
        }

        "a run that the pause ended is not taken up when the pause ends" {
            val door = door(Meets.Answer(done))
            WorkflowRig.rig(StandIns(mapOf("release" to release(door)))) { rig ->
                rig.pause.set(true, "stocktaking", "maya")
                val run = rig.request("held")
                val result = rig.sealed(run)
                result.failure() shouldBe failure("release", "paused")
                rig.pause.set(false, null, "maya")
                rig.sealed(rig.request("next")).text("status") shouldBe "done"
                rig.result(run) shouldBe result
                door.sends.size shouldBe 1
            }
        }

        "the installation's own switch holds a write without a row in the ledger" {
            val step = release(door())
            byHand(step) { rig, _, run ->
                Journal(rig.db, "replica-0", Pause(rig.db, static = true)).enter(run, "release", step, "i") shouldBe
                    Entry.Answered("failed")
                rig.journal(run) shouldContainExactly listOf("release held failed - 0")
            }
        }

        "the installation's own switch reaches the engine" {
            val door = door(Meets.Answer(done))
            WorkflowRig.reset()
            val pause = Pause(LedgerTestDb.ready().getDataSource(), static = true)
            WorkflowRig(StandIns(mapOf("release" to release(door))), pause = pause).use { rig ->
                rig.engine.start()
                rig.sealed(rig.request("r")).failure() shouldBe failure("release", "paused")
                door.sends.size shouldBe 0
            }
        }

        "a gate that cannot read the switch lets nothing leave" {
            val step = release(door())
            byHand(step) { rig, journal, run ->
                rig.execute("ALTER TABLE automation.switches RENAME TO switches_away")
                try {
                    shouldThrow<SQLException> { journal.enter(run, "release", step, "i") }
                    rig.journal(run) shouldBe emptyList()
                } finally {
                    rig.execute("ALTER TABLE automation.switches_away RENAME TO switches")
                }
            }
        }
    })

/** The three causes, as a client, the clock or an operator sets them. */
private enum class Holds(
    val heldBy: String,
    val kind: String,
    val message: String,
    val set: (WorkflowRig, UUID) -> Unit,
) {
    CANCEL("cancel", "cancelled", "the run was cancelled", { rig, run -> rig.cancel(run) }),
    DEADLINE("deadline", "deadline", "the run's deadline passed", { rig, run -> rig.expire(run) }),
    PAUSE(
        "pause",
        "paused",
        "the service was paused when the run reached a write",
        { rig, _ -> rig.pause.set(true, "stocktaking", "maya") },
    ),
}

private fun callOf(
    key: String?,
    rest: Duration,
) = DoorCall(
    identity = RunIdentity(WorkflowRig.CALLER, RunAsRef.Caller, WorkflowRig.CALLER.principal, credential = null),
    connection = "erp",
    procedure = "erp.release_order",
    args = listOfNotNull(key?.let { NamedValue("action_id", "text", it) }),
    outs = emptyList(),
    checkOnly = false,
    correlationId = key ?: "none",
    timeout = rest,
)
