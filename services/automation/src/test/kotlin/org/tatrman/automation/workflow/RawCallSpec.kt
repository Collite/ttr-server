// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.NamedType
import org.tatrman.automation.runner.NamedValue
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.runner.ReadResult
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID

/** What leaves for a procedure that no model names, and what its answer comes to; the door is a stand-in. */
class RawCallSpec :
    StringSpec({
        val run = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val chat = Caller("chat", "chat", setOf("desk"), TokenKind.SERVICE, "")
        val scope = CallScope(run, "hero", RunIdentity(chat, RunAsRef.Caller, "chat", credential = null))

        class Answers(
            vararg outcomes: CallOutcome,
        ) : Door {
            private val left = outcomes.toMutableList()
            val calls = mutableListOf<DoorCall>()

            override suspend fun read(read: DoorRead): ReadResult = error("nothing is read")

            override suspend fun call(call: DoorCall): CallOutcome {
                calls += call
                return left.removeFirst()
            }
        }

        class Counted : Counting {
            private var sends = 0
            val keys = mutableListOf<String?>()

            override fun leave(
                limit: Int?,
                so: SoFar,
            ): Leave =
                if (limit != null &&
                    sends >= limit
                ) {
                    Leave.NoneLeft(sends, null, null)
                } else {
                    Leave.Go(++sends, null, null)
                }

            override fun met(
                attempt: Int,
                answer: StepAnswer,
            ) = Unit
        }

        fun Door.perform(
            more: String = "",
            counted: Counted = Counted(),
        ): StepAnswer {
            val body =
                """{"world": "hero", "connection": "erp", "procedure": "erp.note", "requestId": "r",
                    "args": {"block_id": 7, "action_id": null}$more}"""
            return ProcedureCall(this, mapOf("hero/erp" to ProcedureRoute("erp-write", "erp-main"))).perform(
                RawRequest.parse(body),
                scope,
                StepCall(run, "call", 1) { key -> counted.also { it.keys += key } },
                retry = 3,
                limit = Duration.ofSeconds(20),
            )
        }

        fun json(text: String) = Json.parseToJsonElement(text)

        "it is sent once, as it was asked for, and an undeclared code confirms nothing" {
            val door = Answers(CallOutcome.Returned(0, emptyMap()))
            val counted = Counted()
            val answer = door.perform(counted = counted) as StepAnswer.Wrote
            with(door.calls.single()) {
                listOf(world, connection, procedure, codeOut, correlationId, checkOnly) shouldContainExactly
                    listOf("hero", "erp", "erp.note", null, "$run/call", false)
                args shouldContainExactly
                    listOf(NamedValue("block_id", "int", 7L), NamedValue("action_id", "text", null))
                outs shouldBe emptyList()
                identity shouldBe scope.identity
            }
            counted.keys shouldContainExactly listOf(null)
            answer.effect shouldBe "done_not_confirmed"
            answer.evaluation!!.getValue("inputs") shouldBe json("""{"block_id": 7, "action_id": null}""")
            answer.evaluation!!.getValue("route") shouldBe json("""{"world": "erp-write", "connection": "erp-main"}""")
        }

        "a lost answer is asked for again only with a key, and with the same one" {
            val lost = CallOutcome.NoAnswer("gone")
            val once = Answers(lost, CallOutcome.Returned(0, emptyMap()))
            (once.perform(""", "returns": {"0": "done"}""") as StepAnswer.Wrote).effect shouldBe "done_not_confirmed"
            once.calls.size shouldBe 1

            val again = Answers(lost, CallOutcome.Returned(0, emptyMap()))
            val counted = Counted()
            val answer = again.perform(""", "returns": {"0": "done"}, "idempotency": "action_id"""", counted)
            (answer as StepAnswer.Wrote).effect shouldBe "done_confirmed"
            counted.keys shouldContainExactly listOf("$run/call")
            again.calls.map { call -> call.args.single { it.name == "action_id" } } shouldContainExactly
                List(2) { NamedValue("action_id", "text", "$run/call") }
        }

        "its outputs come back in the types the body gave them, and one that does not fit is null and noted" {
            val door =
                Answers(
                    CallOutcome.Returned(
                        3,
                        mapOf(
                            "amount" to "1200.10",
                            "paid" to "2026-12-24",
                            "at" to LocalDateTime.parse("2026-12-24T08:30:00"),
                            "count" to 7L,
                            "wrong" to "x",
                        ),
                    ),
                )
            val answer =
                door.perform(
                    """, "code": "result", "returns": {"3": "done"},
                        "outs": {"amount": "decimal", "paid": "date", "at": "timestamp", "count": "int",
                        "wrong": "decimal", "result": "int"}""",
                ) as StepAnswer.Wrote
            door.calls.single().codeOut shouldBe "result"
            door.calls.single().outs shouldContainExactly
                listOf(
                    NamedType("amount", "text"),
                    NamedType("paid", "text"),
                    NamedType("at", "datetime"),
                    NamedType("count", "int"),
                    NamedType("wrong", "text"),
                )
            answer.output.toString() shouldBe
                """{"amount":1200.10,"paid":"2026-12-24","at":"2026-12-24T08:30:00Z","count":7,"wrong":null,"result":3}"""
            answer.evaluation!!.getValue("unread").toString() shouldBe
                """{"wrong":"it does not fit its type (number): x"}"""
        }
    })
