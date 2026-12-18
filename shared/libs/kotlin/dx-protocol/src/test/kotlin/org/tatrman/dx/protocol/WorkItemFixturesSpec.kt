// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.protocol

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Parses the queue message fixtures from `shared/proto/fixtures/dx/` and checks canonical
 * round-trip bytes. A work item stays within the 4 KB pointer budget.
 */
class WorkItemFixturesSpec :
    StringSpec({
        val dir = File(requireNotNull(System.getProperty("dx.fixtures")))

        fun roundTrip(
            name: String,
            encode: (String) -> String,
        ) {
            val text = File(dir, name).readText()
            encode(text) shouldBe text
        }

        "workItem.json round-trips byte-equal" {
            roundTrip("workItem.json") { text ->
                val item = DxJson.decodeFromString(WorkItem.serializer(), text)
                item.runId shouldBe "${item.stepId}/${item.attempt}"
                item.bundleRef shouldBe null
                CanonicalJson.print(DxJson.encodeToJsonElement(WorkItem.serializer(), item))
            }
        }

        "completion.json round-trips byte-equal, its default fields absent" {
            roundTrip("completion.json") { text ->
                val c = DxJson.decodeFromString(Completion.serializer(), text)
                c.childUnitIds shouldBe emptyList()
                c.usage.tokensIn shouldBe 0
                CanonicalJson.print(DxJson.encodeToJsonElement(Completion.serializer(), c))
            }
        }

        "completion.refused.json (W5-4): a permanent FAILED round-trips byte-equal; absent, permanent is false" {
            roundTrip("completion.refused.json") { text ->
                val c = DxJson.decodeFromString(Completion.serializer(), text)
                c.status shouldBe CompletionStatus.FAILED
                c.permanent shouldBe true
                CanonicalJson.print(DxJson.encodeToJsonElement(Completion.serializer(), c))
            }
            DxJson
                .decodeFromString(Completion.serializer(), File(dir, "completion.json").readText())
                .permanent shouldBe false
        }

        "a work item is pointers only: under 4 KB" {
            File(dir, "workItem.json").readBytes().size shouldBeLessThan 4096
            // the wire form (compact) is smaller still
            val item = DxJson.decodeFromString(WorkItem.serializer(), File(dir, "workItem.json").readText())
            DxJson.encodeToString(WorkItem.serializer(), item).toByteArray().size shouldBeLessThan 1024
        }

        "an unknown key or a wrong runId is refused" {
            shouldThrow<SerializationException> {
                DxJson.decodeFromString(
                    Completion.serializer(),
                    """{"runId":"s/1","stepId":"s","status":"SUCCEEDED","extra":1}""",
                )
            }
            shouldThrow<IllegalArgumentException> {
                val text =
                    File(
                        dir,
                        "workItem.json",
                    ).readText().replace("\"runId\": \"step-1/1\"", "\"runId\": \"step-1/2\"")
                DxJson.decodeFromString(WorkItem.serializer(), text)
            }
        }

        "the reader ignores a key a newer producer added; the strict twin refuses it" {
            val text = File(dir, "workItem.json").readText()
            val newer = text.replaceFirst("{\n", "{\n  \"futureField\": 1,\n")
            DxReadJson.decodeFromString(WorkItem.serializer(), newer) shouldBe
                DxJson.decodeFromString(WorkItem.serializer(), text)
            shouldThrow<SerializationException> { DxJson.decodeFromString(WorkItem.serializer(), newer) }
        }

        "an unknown enum value reads as _UNSPECIFIED" {
            DxReadJson
                .decodeFromString(
                    Completion.serializer(),
                    """{"runId":"s/1","stepId":"s","status":"PAUSED"}""",
                ).status shouldBe CompletionStatus.COMPLETION_STATUS_UNSPECIFIED
            val text = File(dir, "workItem.json").readText()
            val visibility = Regex("\"visibility\": \"(CANDIDATE|ACTIVE|SHADOW)\"")
            visibility.containsMatchIn(text) shouldBe true
            DxReadJson
                .decodeFromString(WorkItem.serializer(), visibility.replace(text, "\"visibility\": \"ARCHIVED\""))
                .visibility shouldBe RunVisibility.RUN_VISIBILITY_UNSPECIFIED
            shouldThrow<SerializationException> {
                DxJson.decodeFromString(Completion.serializer(), """{"runId":"s/1","stepId":"s","status":"PAUSED"}""")
            }
        }

        "the shared canonical sample prints byte-equal (ttr-core SchemaJson and Python pin the same file)" {
            val text = File(dir, "canonical.sample.json").readText()
            CanonicalJson.print(Json.parseToJsonElement(text)) shouldBe text
        }

        "the canonical printer is Python's json.dumps(sort_keys=True, indent=2, ensure_ascii=False)" {
            CanonicalJson.print(
                Json.parseToJsonElement("""{"b":[1,{}],"a":"Ž \"q\" \n 😀","c":[],"d":null}"""),
            ) shouldBe
                "{\n  \"a\": \"Ž \\\"q\\\" \\n 😀\",\n  \"b\": [\n    1,\n    {}\n  ],\n  \"c\": [],\n  \"d\": null\n}\n"
        }
    })
