// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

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

        "numbers keep every digit" {
            request("""{"n": 9007199254740993}""").contentHash() shouldNotBe
                request("""{"n": 9007199254740992}""").contentHash()
            RunRequest.canonical(Json.parseToJsonElement("""[0, -0.0, 0e5, 100, 1e2]""")) shouldBe "[0,0,0,1E+2,1E+2]"
        }
    })
