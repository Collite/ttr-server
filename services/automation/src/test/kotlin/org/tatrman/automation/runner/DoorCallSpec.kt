// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.StandInDoor.Meets
import java.time.Duration

private val CALLER = Caller("maya", "maya", emptySet(), TokenKind.PERSON, "")

/** What a door answers to a call, and that the door the other specs stand on does what they take for granted. */
class DoorCallSpec :
    StringSpec({
        val done = CallOutcome.Returned(0, mapOf("released" to 1L))
        val refused = CallOutcome.Returned(1, emptyMap())

        fun call(
            key: String = "run/release",
            checkOnly: Boolean = false,
        ) = DoorCall(
            identity = RunIdentity(CALLER, RunAsRef.Caller, CALLER.principal, credential = null),
            world = "demo",
            connection = "erp",
            procedure = "erp.release_order",
            args = listOf(NamedValue("order_id", "int", 7L), NamedValue("action_id", "text", key)),
            outs = listOf(NamedType("released", "int")),
            checkOnly = checkOnly,
            correlationId = key,
            timeout = Duration.ofSeconds(5),
        )

        "a door without a procedure path refuses a call, and nothing ran" {
            Door { ReadResult(Table(emptyList(), emptyList())) }.call(call()) shouldBe
                CallOutcome.Refused("door", "this door has no procedure path")
        }

        "the stand-in keeps every send with its key, and its last answer stays" {
            val door = StandInDoor("action_id")
            door.script(Meets.Answer(CallOutcome.NotSent("no worker", again = true)), Meets.Answer(done))
            door.call(call()).shouldBeInstanceOf<CallOutcome.NotSent>()
            door.call(call()) shouldBe done
            door.call(call("run/other")) shouldBe done
            door.sends.map { it.key to it.call.correlationId } shouldBe
                listOf("run/release" to "run/release", "run/release" to "run/release", "run/other" to "run/other")
            door.changes shouldBe 2
        }

        "after a lost answer the same key gets the first outcome, and the target has worked once" {
            val door = StandInDoor("action_id")
            door.script(Meets.LostAnswer(done), Meets.Answer(refused))
            door.call(call()).shouldBeInstanceOf<CallOutcome.NoAnswer>()
            door.changes shouldBe 1
            door.call(call()) shouldBe done
            door.changes shouldBe 1
        }

        "without a key a second send is a second change" {
            val door = StandInDoor()
            door.script(Meets.LostAnswer(done), Meets.Answer(done))
            repeat(2) { door.call(call()) }
            door.sends.map { it.key } shouldBe listOf(null, null)
            door.changes shouldBe 2
        }

        "a call that is only checked is a send and no change" {
            val door = StandInDoor("action_id")
            door.script(Meets.Answer(done))
            door.call(call(checkOnly = true)) shouldBe done
            door.sends.map { it.call.checkOnly } shouldBe listOf(true)
            door.changes shouldBe 0
        }
    })
