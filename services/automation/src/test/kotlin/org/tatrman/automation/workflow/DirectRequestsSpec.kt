// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.runner.NamedType
import org.tatrman.automation.runner.NamedValue
import org.tatrman.ttr.metadata.model.OperationReturn
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

/** The bodies of the two direct routes: how a value is typed, what is refused, and which requests are the same one. */
class DirectRequestsSpec :
    StringSpec({
        fun json(text: String) = Json.parseToJsonElement(text)

        val raw =
            json(
                """{"world": "hero", "connection": "hartland_erp", "procedure": "erp.release_order_block",
                    "args": {"block_id": 7, "action_id": null, "other_id": null}, "outs": {"said": "text"}, "code": "result_code",
                    "returns": {"0": "done", "1": {"refused": "it is released already"}}, "onError": "refused",
                    "idempotency": "action_id", "requestId": "r-1"}""",
            ).jsonObject

        fun raw(vararg changes: Pair<String, JsonElement?>): RawRequest =
            RawRequest.parse(
                JsonObject(
                    changes.fold(raw.toMap()) { all, (name, value) ->
                        if (value == null) all - name else all + (name to value)
                    },
                ).toString(),
            )

        fun args(text: String) = raw("args" to json(text), "idempotency" to null).args

        fun invalid(
            clue: String,
            parse: () -> Unit,
        ): String =
            withClue(clue) {
                val refused = shouldThrow<RequestRefused> { parse() }
                refused.code shouldBe RequestErrorCode.ARGS_INVALID
                refused.message.orEmpty()
            }

        "a raw body is read whole" {
            with(raw()) {
                listOf(world, connection, procedure, code, onError, idempotency, requestId) shouldContainExactly
                    listOf(
                        "hero",
                        "hartland_erp",
                        "erp.release_order_block",
                        "result_code",
                        "refused",
                        "action_id",
                        "r-1",
                    )
                outs shouldContainExactly listOf(NamedType("said", "text"))
                returns shouldContainExactly
                    mapOf("0" to OperationReturn.Done, "1" to OperationReturn.Refused("it is released already"))
            }
        }

        "what a raw body leaves out: the code is the return value, no code is declared, and it is sent once" {
            with(raw("outs" to null, "code" to null, "returns" to null, "onError" to null, "idempotency" to null)) {
                outs shouldBe emptyList()
                code shouldBe null
                returns shouldBe emptyMap()
                onError shouldBe null
                idempotency shouldBe null
            }
        }

        "a plain value is typed by its kind, and a number keeps its digits" {
            args(
                """{"text": "7", "whole": -7, "fraction": 1200.10, "long": 0.12345678901234567890123, "power": 1e2, "point": 7.0,
                    "large": 99999999999999999999, "yes": true, "nothing": null}""",
            ) shouldContainExactly
                listOf(
                    NamedValue("text", "text", "7"),
                    NamedValue("whole", "int", -7L),
                    NamedValue("fraction", "decimal", BigDecimal("1200.10")),
                    NamedValue("long", "decimal", BigDecimal("0.12345678901234567890123")),
                    NamedValue("power", "int", 100L),
                    NamedValue("point", "decimal", BigDecimal("7.0")),
                    NamedValue("large", "decimal", BigDecimal("99999999999999999999")),
                    NamedValue("yes", "bool", true),
                    NamedValue("nothing", "text", null),
                )
        }

        "a value with its type is read as that type" {
            args(
                """{"i": {"type": "int", "value": 7}, "d": {"type": "decimal", "value": "12.50"},
                    "e": {"type": "decimal", "value": 12.50}, "f": {"type": "float", "value": 0.1},
                    "b": {"type": "bool", "value": false}, "t": {"type": "text", "value": "x"},
                    "on": {"type": "date", "value": "2026-12-24"},
                    "at": {"type": "timestamp", "value": "2026-12-24T09:30:00+01:00"},
                    "none": {"type": "date", "value": null}}""",
            ) shouldContainExactly
                listOf(
                    NamedValue("i", "int", 7L),
                    NamedValue("d", "decimal", BigDecimal("12.50")),
                    NamedValue("e", "decimal", BigDecimal("12.50")),
                    NamedValue("f", "float", 0.1),
                    NamedValue("b", "bool", false),
                    NamedValue("t", "text", "x"),
                    NamedValue("on", "date", LocalDate.parse("2026-12-24")),
                    NamedValue("at", "timestamp", LocalDateTime.parse("2026-12-24T08:30:00")),
                    NamedValue("none", "date", null),
                )
        }

        "a value that cannot be read is refused, and the refusal names the argument" {
            for (value in listOf(
                "[1]",
                "{}",
                """{"value": 1}""",
                """{"type": "int"}""",
                """{"type": "int", "value": 1, "more": 2}""",
                """{"type": "money", "value": 1}""",
                """{"type": "int", "value": 1.5}""",
                """{"type": "int", "value": [1]}""",
                """{"type": "date", "value": "24.12.2026"}""",
                """{"type": "timestamp", "value": "2026-12-24T09:30:00"}""",
                """{"type": "float", "value": 1e999}""",
                """{"type": "bool", "value": "yes"}""",
            )) {
                invalid(value) { args("""{"amount": $value}""") } shouldContain "amount"
            }
        }

        "a raw body that does not say what it means is refused" {
            for ((name, value) in listOf(
                "world" to null,
                "connection" to null,
                "procedure" to null,
                "args" to null,
                "world" to "7",
                "procedure" to "\" \"",
                "args" to "[]",
                "outs" to """{"said": "money"}""",
                "outs" to """["said"]""",
                "code" to "7",
                "returns" to """{"0": "fine"}""",
                "returns" to """{"0": {"refused": 1}}""",
                "returns" to """{"zero": "done"}""",
                "onError" to "\"done\"",
                "idempotency" to "\"key\"",
                "idempotency" to "true",
                // A name that is not known could be one that was meant: without its key a write is sent once.
                "idempotancy" to "\"action_id\"",
            )) {
                invalid("$name: $value") { raw(name to value?.let(::json)) }
            }
        }

        "a value for the argument that takes the key is refused" {
            invalid("given") { raw("args" to json("""{"block_id": 7, "action_id": "mine"}""")) } shouldContain
                "action_id"
        }

        "a code is written as the number it is, or it could never be the one that comes back" {
            for (code in listOf("00", "01", "-0", "-01", "+1", "1.0", "2147483648", "-2147483649", "")) {
                invalid(code) { raw("returns" to json("""{"$code": "done"}""")) } shouldContain "is no code"
            }
            for (code in listOf("0", "7", "-7", "10", "2147483647", "-2147483648")) {
                raw("returns" to json("""{"$code": "done"}""")).returns.keys shouldBe setOf(code)
            }
        }

        "two arguments that a database could take for one are refused, the one that takes the key above all" {
            for ((args, key) in listOf(
                """{"k": null, "K": "mine"}""" to JsonPrimitive("k"),
                """{"K": "mine", "k": null}""" to JsonPrimitive("k"),
                """{"block_id": 7, "Block_Id": 8}""" to null,
            )) {
                invalid(args) { raw("args" to json(args), "idempotency" to key) } shouldContain "differ only"
            }
        }

        "what was kept of a raw body is read as the body was" {
            val first = raw()
            val again = RawRequest.stored(first.content)
            again.args shouldContainExactly first.args
            again.returns shouldBe first.returns
            listOf(again.world, again.code, again.onError, again.idempotency) shouldContainExactly
                listOf(first.world, first.code, first.onError, first.idempotency)
        }

        "the same body of another person is another request, on both routes" {
            val call = OperationRequest.parse("note_block", """{"args": {}, "requestId": "r"}""")
            call.contentHash("maya") shouldNotBe call.contentHash("chat")
            raw().contentHash("maya") shouldNotBe raw().contentHash("chat")
        }

        "a trial or a callback is refused on both routes, whatever its value" {
            for ((name, value) in listOf(
                "dryRun" to JsonPrimitive(true),
                "dryRun" to JsonPrimitive(false),
                "callback" to JsonNull,
                "callback" to json("""{"address": "https://chat.hartland.example"}"""),
            )) {
                invalid("raw $name $value") { raw(name to value) } shouldContain name
                invalid("call $name $value") {
                    OperationRequest.parse("note_block", """{"args": {}, "requestId": "r", "$name": $value}""")
                } shouldContain name
            }
        }

        "what is no JSON object, and a request id that is missing or cannot be kept, is a bad request on both routes" {
            val ids = listOf("", "\"requestId\": \"\"", "\"requestId\": 7", "\"requestId\": \"${"x".repeat(201)}\"")
            val rest = JsonObject(raw - "requestId").toString().dropLast(1)
            for (id in ids) {
                val tail = if (id.isEmpty()) "}" else ", $id}"
                for (parse in listOf(
                    { RawRequest.parse(rest + tail) },
                    { OperationRequest.parse("note_block", """{"args": {}$tail""") },
                )) {
                    withClue(id) {
                        shouldThrow<AutomationException> { parse() }.code shouldBe ErrorCode.BAD_REQUEST
                    }
                }
            }
            for (body in listOf("", "[]", "7", "{")) {
                withClue(body) {
                    shouldThrow<AutomationException> { RawRequest.parse(body) }.code shouldBe ErrorCode.BAD_REQUEST
                    shouldThrow<AutomationException> {
                        OperationRequest.parse("note_block", body)
                    }.code shouldBe ErrorCode.BAD_REQUEST
                }
            }
        }

        "a call's body has args and a request id, and nothing else" {
            with(OperationRequest.parse("note_block", """{"args": {"block_id": 7}, "requestId": "r-1"}""")) {
                operation shouldBe "note_block"
                args shouldBe json("""{"block_id": 7}""")
                requestId shouldBe "r-1"
            }
            for (body in listOf("\"other\": 1, \"args\": {}", "\"args\": []", "\"arg\": {}")) {
                invalid(body) { OperationRequest.parse("note_block", """{$body, "requestId": "r"}""") }
            }
        }

        "the same raw body in another order or spelling is the same request, and its id is no part of it" {
            val other =
                JsonObject(
                    raw.entries.reversed().associate { it.toPair() } +
                        ("args" to json("""{"other_id": null, "action_id": null, "block_id": 7.0}""")),
                )
            val hash = raw().contentHash("chat")
            RawRequest
                .parse(
                    JsonObject(raw.entries.reversed().associate { it.toPair() }).toString(),
                ).contentHash("chat") shouldBe
                hash
            RawRequest.parse(other.toString()).contentHash("chat") shouldBe hash
            raw("requestId" to JsonPrimitive("r-2")).contentHash("chat") shouldBe hash
        }

        "a raw body with any one field changed is another request" {
            val changes =
                listOf<Pair<String, JsonElement?>>(
                    "world" to JsonPrimitive("other"),
                    "connection" to JsonPrimitive("other"),
                    "procedure" to JsonPrimitive("erp.other"),
                    "args" to json("""{"block_id": 8, "action_id": null, "other_id": null}"""),
                    "outs" to json("""{"said": "int"}"""),
                    "outs" to null,
                    "code" to JsonPrimitive("other"),
                    "code" to null,
                    "returns" to json("""{"0": "done"}"""),
                    "returns" to null,
                    "onError" to JsonPrimitive("not_confirmed"),
                    "onError" to null,
                    "idempotency" to JsonPrimitive("other_id"),
                    "idempotency" to null,
                )
            // Every field there is, but the id.
            changes.map { it.first }.toSet() shouldBe raw.keys - "requestId"
            val hashes = changes.map { raw(it).contentHash("chat") } + raw().contentHash("chat")
            hashes.toSet().size shouldBe hashes.size
        }

        "the route and the operation are a part of what an id stands for" {
            val args = """{"block_id": 7}"""

            fun call(name: String) =
                OperationRequest.parse(name, """{"args": $args, "requestId": "r"}""").contentHash("chat")
            val same = "note_block"
            val hashes =
                listOf(
                    call(same),
                    call("release_order_block"),
                    raw(
                        "procedure" to JsonPrimitive(same),
                        "args" to json(args),
                        "idempotency" to null,
                    ).contentHash("chat"),
                    RunRequest(workflow = same, key = json(args).jsonObject, requestId = "r").contentHash(),
                    RunRequest(recipe = same, key = json(args).jsonObject, requestId = "r").contentHash(),
                )
            hashes.toSet().size shouldBe hashes.size
            call(same) shouldBe call(same)
            call(same) shouldNotBe
                OperationRequest.parse(same, """{"args": {"block_id": 8}, "requestId": "r"}""").contentHash("chat")
        }
    })
