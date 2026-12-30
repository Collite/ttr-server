// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.protocol

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.ledger.*
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ProtocolSpec :
    StringSpec({
        LedgerTestDb.ready()
        val now = Instant.parse("2026-10-23T12:00:00Z")
        val clock = MutableClock(now)
        val ledger = Ledger(Duration.ofMinutes(30), clock)
        beforeEach {
            LedgerTestDb.reset()
            clock.now = now
        }

        fun open(subject: String? = "subject-1") =
            ledger
                .claimRun(
                    RunOpen(
                        "recipe",
                        caller = "display-name",
                        callerSubject = subject,
                        openingProtocol = buildJsonObject { put("event", "opened") },
                    ),
                ).runId

        val part =
            buildJsonObject {
                put("kind", "part")
                put("name", "erp")
                put("rows", 3)
            }
        val output =
            buildJsonObject {
                put("kind", "output")
                put("name", "decision")
                put("rows", 2)
            }

        "verified subject persists independently of the principal, and a new ledger assembles all sections in order" {
            val id = open()
            OldRuns.write(id, ProtocolSection.ISLANDS, part, now)
            OldRuns.write(id, ProtocolSection.ISLANDS, output, now)
            OldRuns.write(id, ProtocolSection.SIGNALS, buildJsonObject { put("ref", "signal:1") }, now)
            OldRuns.seal(id, now)
            storedRun(id)[Runs.callerSubject] shouldBe "subject-1"
            storedRun(id)[Runs.caller] shouldBe "display-name"
            val document = Ledger(Duration.ofMinutes(30), clock).readProtocol(id, "subject-1")
            document.run shouldBe id.toString()
            document.schema shouldBe "protocol/v1"
            document.sections.keys.toList() shouldBe ProtocolSection.entries.map { it.wire }
            document.sections.getValue("automation").map { it.seq } shouldBe listOf(1, 2)
            document.sections
                .getValue("automation")
                .last()
                .payload.jsonObject["sealed"] shouldBe JsonPrimitive(true)
            document.sections.getValue("islands").map { it.seq } shouldBe listOf(1, 2)
            document.sections.values
                .flatten()
                .forEach { it.at shouldBe now.toString() }
            document.sections.getValue("receipts") shouldBe emptyList()
            clock.now = now.plusSeconds(90000)
            ledger.readProtocol(id, "subject-1") shouldBe document // Observations are not subject to execution budgets.
        }

        "raw decimals, integers, nulls and strings survive storage and HTTP encoding exactly" {
            val id = open()
            val payload =
                Json.parseToJsonElement(
                    """
                    {"amount":12345678901234567890.123456789,
                     "nested":[123456789012345678901234567890,null,true,"1.230"]}
                    """.trimIndent(),
                )
            OldRuns.write(id, ProtocolSection.SIGNALS, payload, now)
            val document = ledger.readProtocol(id, "subject-1")
            document.sections
                .getValue("signals")
                .single()
                .payload shouldBe payload
            val wire = Json.encodeToString(document)
            wire.contains("12345678901234567890.123456789") shouldBe true
            wire.contains("123456789012345678901234567890") shouldBe true
            wire.contains("\"1.230\"") shouldBe true
        }

        "an opening's parameters, stored as JSON text, are answered as the object with its exact numbers" {
            val parameters = """{"amount":{"type":"decimal","value":12345678901234567890.123456789}}"""
            val opening =
                buildJsonObject {
                    put("event", "opened")
                    put("effectiveParameters", parameters)
                }
            val id = ledger.claimRun(RunOpen("recipe", callerSubject = "subject-1", openingProtocol = opening)).runId
            ledger
                .readProtocol(id, "subject-1")
                .sections
                .getValue("automation")
                .single()
                .payload
                .jsonObject
                .getValue("effectiveParameters")
                .toString() shouldBe parameters
        }

        "other subjects, reused display names, unknown handles and legacy rows all refuse durable reads" {
            val id = open()
            shouldThrow<NoSuchRun> { ledger.readProtocol(id, "display-name") }
            shouldThrow<NoSuchRun> { ledger.readProtocol(id, "subject-2") }
            shouldThrow<NoSuchRun> { ledger.readProtocol(UUID.randomUUID(), "subject-1") }
            shouldThrow<NoSuchRun> { ledger.readProtocol(open(null), "display-name") }
            shouldThrow<IllegalArgumentException> { ledger.readProtocol(id, " ") }
        }

        "a protocol is not read inside another transaction" {
            val id = open()
            shouldThrow<IllegalStateException> { transaction { ledger.readProtocol(id, "subject-1") } }
        }
    })
