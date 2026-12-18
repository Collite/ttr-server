// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.protocol

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * Verifies that a tolerant read reports `*_UNSPECIFIED` fields by dotted wire name,
 * matching the Python worker so consumers can refuse unsupported messages.
 */
class UnspecifiedFieldsSpec :
    StringSpec({
        val dir = File(requireNotNull(System.getProperty("dx.fixtures")))

        "a work item whose visibility a newer producer added names visibility" {
            val text = File(dir, "workItem.json").readText()
            val future = Regex("\"visibility\": \"[A-Z_]+\"").replace(text, "\"visibility\": \"FUTURE\"")
            unspecifiedFields(DxReadJson.decodeFromString(WorkItem.serializer(), future)) shouldBe listOf("visibility")
        }

        "a completion with an unknown status names status" {
            val c =
                DxReadJson.decodeFromString(
                    Completion.serializer(),
                    """{"runId":"s/1","stepId":"s","status":"PAUSED"}""",
                )
            unspecifiedFields(c) shouldBe listOf("status")
        }

        "the canonical fixtures name nothing" {
            unspecifiedFields(
                DxJson.decodeFromString(WorkItem.serializer(), File(dir, "workItem.json").readText()),
            ) shouldBe emptyList()
            unspecifiedFields(
                DxJson.decodeFromString(Completion.serializer(), File(dir, "completion.json").readText()),
            ) shouldBe emptyList()
        }

        "nested DX messages are walked with a dotted prefix" {
            data class Outer(
                val inner: Completion,
            )
            // Outer lives in this package too, so the walk descends into it and then into Completion.
            unspecifiedFields(Outer(Completion(runId = "s/1", stepId = "s"))) shouldBe listOf("inner.status")
        }
    })
