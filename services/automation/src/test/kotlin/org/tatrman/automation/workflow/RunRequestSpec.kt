// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.PreviewPerson

/** Which requests are the same request. */
class RunRequestSpec :
    StringSpec({
        fun request(
            key: String,
            workflow: String? = "w",
            recipe: String? = null,
            deployment: String? = null,
            origin: String? = null,
            callback: RunRequest.Callback? = null,
        ) = RunRequest(workflow, recipe, Json.parseToJsonElement(key).jsonObject, "r", callback, origin, deployment)

        val base = request("""{"order": 44442, "block": "b-1", "more": [1, {"x": null}]}""").contentHash()

        "the order of names and the spelling of a number do not matter, nor do origin and callback" {
            for (same in listOf(
                request("""{"more":[1.0,{"x":null}],"block":"b-1","order":4.4442E4}"""),
                request("""{"order": 44442.00, "block": "b-1", "more": [1, {"x": null}]}""", origin = "retry"),
                request(
                    """{"order": 44442, "block": "b-1", "more": [1, {"x": null}]}""",
                    callback = RunRequest.Callback("https://caller.example"),
                ),
            )) {
                same.contentHash() shouldBe base
            }
        }

        "every other difference is another content" {
            val key = """{"order": 44442, "block": "b-1", "more": [1, {"x": null}]}"""
            val others =
                listOf(
                    request("""{"order": "44442", "block": "b-1", "more": [1, {"x": null}]}"""),
                    request("""{"order": 44442, "block": "b-1", "more": [{"x": null}, 1]}"""),
                    request("""{"order": 44442, "block": "b-1", "more": [1, {}]}"""),
                    request("""{"order": 44442, "block": "b-1", "more": [1, {"x": "null"}]}"""),
                    request(key, workflow = "v"),
                    request(key, workflow = null, recipe = "w"),
                    request(key, deployment = "d"),
                ).map { it.contentHash() } + request(key).contentHash(user = "maya")
            others.forEach { it shouldNotBe base }
            others.toSet().size shouldBe others.size
        }

        "a word or a number that JSON does not have is refused, also deep inside" {
            for (bad in listOf(
                "TRUE",
                "True",
                "NULL",
                "yes",
                "NaN",
                "Infinity",
                "01",
                "-01",
                "+1",
                ".5",
                "1.",
                "1.e5",
                "0x1",
                "-",
            )) {
                for (key in listOf("""{"n": $bad}""", """{"a": [{"n": [$bad]}]}""")) {
                    withClue(key) {
                        val refused = shouldThrow<AutomationException> { request(key).check() }
                        refused.code shouldBe ErrorCode.BAD_REQUEST
                        refused.message shouldBe "the body holds a word or a number that JSON does not have"
                    }
                }
            }
        }

        "every number and word of JSON passes" {
            for (good in listOf(
                "true",
                "false",
                "null",
                "0",
                "-0",
                "1.0",
                "1e0",
                "1E+2",
                "-12.50e-3",
                "\"TRUE\"",
                "\"01\"",
            )) {
                withClue(good) { request("""{"n": $good}""").check() }
            }
        }

        "a body that is no request is refused, and what is wrong is named" {
            for ((body, word) in listOf(
                "" to "",
                "[]" to "object",
                "{" to "",
                """{"workflow": "w", "key": {"n": 1}}""" to "requestId",
                """{"workflow": "w", "requestId": "r", "key": 1}""" to "",
                """{"workflow": "w", "requestId": "r", "key": {}, "dryRun": "yes"}""" to "dryRun",
                """{"workflow": "w", "requestId": "r", "key": {}, "slot": 1.5e}""" to "",
                """{"workflow": "w", "requestId": "r", "key": {}, "bundleId": "b"}""" to "bundleId",
                """{"workflow": "w", "requestId": "r", "key": {}, "slot": "main", "bundleId": "b"}""" to "bundleId",
                """{workflow: "w", "requestId": "r", "key": {}}""" to "",
                """{"requestId": "r", "key": {}}""" to "workflow",
            )) {
                withClue(body) {
                    val refused = shouldThrow<AutomationException> { RunRequest.parse(body) }
                    refused.code shouldBe ErrorCode.BAD_REQUEST
                    refused.detail!!
                        .jsonObject
                        .getValue("problem")
                        .jsonPrimitive.content shouldContain word
                }
            }
            RunRequest.parse("""{"workflow": "w", "requestId": "r", "key": {}, "later": 1}""").workflow shouldBe "w"
        }

        "a dry run is another content; not asked for, it leaves the content as it was before there was one" {
            fun hash(more: String) =
                RunRequest.parse("""{"workflow": "w", "requestId": "r", "key": {}$more}""").contentHash()
            hash("") shouldBe "00d342ea3900f3c3a646a51269b41a0300eaf211cde5bcf066ac2ffd9843cbdb"
            hash(""", "dryRun": false""") shouldBe hash("")
            hash(""", "dryRun": true""") shouldNotBe hash("")
        }

        "a trial is another content: its slot, the bundle it expects and the person are parts of it" {
            fun parsed(more: String) = RunRequest.parse("""{"workflow": "w", "requestId": "r", "key": {}$more}""")
            val maya = PreviewPerson("https://realm.test", "sub-maya")
            for (none in listOf("", """, "slot": "main"""", """, "slot": null, "bundleId": null""")) {
                parsed(none).trial shouldBe false
                parsed(none).contentHash() shouldBe parsed("").contentHash()
            }
            val trial = parsed(""", "slot": "model/maya/1", "dryRun": true""")
            trial.trial shouldBe true
            val others =
                listOf(
                    parsed(""", "dryRun": true""").contentHash(),
                    trial.contentHash(person = maya),
                    parsed(""", "slot": "model/maya/2", "dryRun": true""").contentHash(person = maya),
                    parsed(""", "slot": "model/maya/1", "dryRun": true, "bundleId": "b"""").contentHash(person = maya),
                    parsed(""", "slot": "model/maya/1", "dryRun": true, "bundleId": "c"""").contentHash(person = maya),
                    trial.contentHash(person = PreviewPerson("https://realm.test", "sub-karel")),
                    trial.contentHash(person = PreviewPerson("https://other.test", "sub-maya")),
                )
            others.toSet().size shouldBe others.size
            trial.contentHash("maya", maya) shouldBe trial.contentHash("maya", maya)
            // A name can be given to another person later; the subject cannot.
            trial.contentHash("maya", maya) shouldNotBe trial.contentHash("maya", maya.copy(subject = "sub-maya-2"))
            trial.contentHash("maya", maya) shouldNotBe trial.contentHash("maya.novak", maya)
        }

        "numbers keep every digit" {
            request("""{"n": 9007199254740993}""").contentHash() shouldNotBe
                request("""{"n": 9007199254740992}""").contentHash()
            RunRequest.canonical(Json.parseToJsonElement("""[0, -0.0, 0e5, 100, 1e2]""")) shouldBe "[0,0,0,1E+2,1E+2]"
        }
    })
