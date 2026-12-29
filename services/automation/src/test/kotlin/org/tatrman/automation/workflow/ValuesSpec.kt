// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import java.sql.SQLException
import org.tatrman.automation.byLackOfMemory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.runner.BoundValue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The types of values, the database that computes with them, and what a step is refused for. */
class ValuesSpec :
    StringSpec({
        lateinit var dir: Path
        beforeEach { dir = WorkflowBundles.compiled() }
        afterEach { dir.toFile().deleteRecursively() }

        fun piece(
            name: String,
            change: (String) -> String = { it },
        ): LoadedPiece {
            dir.resolve(WorkflowBundles.manifest(name)).let { it.writeText(change(it.readText())) }
            return WorkflowBundles.load(dir).pieces.getValue(name)
        }

        fun LoadedPiece.lacks() = steps.mapNotNull { ValuePerformers.lacks(this, it) }

        fun evaluate(
            sql: String,
            vararg inputs: Pair<String, Any?>,
        ) = Expressions.evaluate(sql, inputs.toMap().mapValues { BoundValue("", it.value) }).toString()

        "a workflow of values lacks nothing" {
            for (name in listOf("format_release", "answer_only", "quote_parcel", "pass_values", "rate_parcel")) {
                piece(name).lacks() shouldBe emptyList()
            }
        }

        "a return that reads one value of a set is refused, and so is what the manifest does not declare" {
            piece("trailing_names") { it.replace("\"blocks\": \"b_\"", "\"blocks\": \"a_.block_id\"") }
                .lacks()
                .last() shouldBe "it reads a_.block_id from a set, and no step reads a set yet"
            piece("answer_only") { it.replace("\"request.message\"", "\"request.other\"") }.lacks() shouldBe
                listOf("it reads request.other, which the manifest does not declare as a single value")
            piece(
                "format_release",
            ) { it.replace("\"message\": \"message\"", "\"message\": \"nothing\"") }.lacks() shouldBe
                listOf("it reads nothing, which the manifest does not declare as a single value")
        }

        "what became of a write is a text of its step, and a read has none" {
            val b = WorkflowBundles.load(WorkflowBundles.copy())
            val piece = b.pieces.getValue("release_order")
            for (field in listOf("effect", "refusedBy", "reason")) {
                Reference(piece, "release.$field").type shouldBe ValueType.TEXT
                Reference(piece, "read_type.$field").type shouldBe null
            }
        }

        "the database of an expression reaches no file, and its settings stay" {
            val secret = Files.createTempFile("secret", ".csv").also { it.writeText("a\n1\n") }
            shouldThrow<ValueException> { evaluate("(SELECT count(*) FROM read_csv('$secret'))") }
                .message
                .shouldNotBeNull() shouldContain "disabled"
            evaluate("current_setting('enable_external_access')") shouldBe "false"
            evaluate("current_setting('autoinstall_known_extensions')") shouldBe "false"
            evaluate("current_setting('autoload_known_extensions')") shouldBe "false"
            evaluate("current_setting('lock_configuration')") shouldBe "true"
            evaluate("current_setting('TimeZone')") shouldBe "\"UTC\""
        }

        "an expression that finds no memory is no fault of the workflow" {
            val sql = "(SELECT max(t) FROM (SELECT DISTINCT md5(range::VARCHAR) AS t FROM range(3000000)))"
            val small = listOf("SET memory_limit = '8MB'", "SET temp_directory = ''")
            shouldThrow<SQLException> { Expressions.evaluate(sql, emptyMap(), small) }.byLackOfMemory() shouldBe true
        }

        "a float is written as a number, and one that is none fails" {
            evaluate("CAST(:x AS DOUBLE PRECISION)", "x" to ValueType.NUMBER.bound(JsonPrimitive(0.1))) shouldBe "0.1"
            evaluate("CAST(1 AS DOUBLE PRECISION) / 3") shouldBe "0.3333333333333333"
            // As JSON may write it; it is the number 1e300.
            evaluate("CAST('1e300' AS DOUBLE PRECISION)") shouldBe "1.0E300"
            for ((sql, value) in listOf("'NaN'" to "NaN", "'Infinity'" to "Infinity", "'-Infinity'" to "-Infinity")) {
                shouldThrow<ValueException> { evaluate("CAST($sql AS DOUBLE PRECISION)") }.message shouldBe
                    "the expression gives $value, which is no number"
            }
        }

        "a number without digits is a float, but a decimal in a bundle of the compiler that wrote both so" {
            fun types(change: (String) -> String = { it }): List<ValueType?> {
                val current = WorkflowBundles.compiledNow()
                current.resolve(WorkflowBundles.manifest("rate_steps")).let { it.writeText(change(it.readText())) }
                val piece = WorkflowBundles.load(current).pieces.getValue("rate_steps")
                return listOf("request.rate", "request.amount", "share", "half").map { Reference(piece, it).type }
            }
            types() shouldBe listOf(ValueType.FLOAT, ValueType.NUMBER, ValueType.FLOAT, ValueType.NUMBER)
            // As a build without a version of its own names itself.
            types { it.replace("ttrp:0.23.2", "ttrp:0.0.1-LOCAL") } shouldBe types()
            types { it.replace("ttrp:0.23.2", "ttrp:0.23.0") } shouldBe List(4) { ValueType.NUMBER }
        }

        "a float is bound as the number it is" {
            // Of 17 digits, the smallest there is, and one beyond the digits of a decimal.
            for (float in listOf(0.1 + 0.2, 2.0 / 3, Double.MIN_VALUE, 1e300, -1.7976931348623157E308, 0.0)) {
                val journaled = JsonPrimitive(float.toBigDecimal().toPlainString().toBigDecimal())
                ValueType.FLOAT.bound(journaled) shouldBe float
                evaluate("CAST(:x AS DOUBLE PRECISION)", "x" to ValueType.FLOAT.bound(journaled)) shouldBe "$float"
            }
            shouldThrow<ValueException> { ValueType.FLOAT.bound(JsonPrimitive("1e309".toBigDecimal())) }
                .message shouldBe "it is beyond what a float holds"
            shouldThrow<ValueException> { ValueType.FLOAT.bound(JsonPrimitive("a")) }.message shouldBe "it is no number"
            ValueType.FLOAT.bound(JsonNull) shouldBe null
        }

        "a step of a called workflow does not take the run's request for its own" {
            val piece = piece("pass_values")
            val step = piece.steps.first { it.name == "amount" }
            ValuePerformers.of(step.kind).perform(piece, step, StepCall(UUID.randomUUID(), "fetch/amount", 1)) shouldBe
                StepAnswer.Failed(
                    "a step of a called workflow cannot read values yet",
                    FailureCode.OWN,
                    JsonObject(mapOf("inputs" to JsonObject(emptyMap()))),
                )
        }

        "an answer keeps its type, and a time is in UTC" {
            evaluate("CAST(:n AS DECIMAL(38,2))", "n" to ValueType.NUMBER.bound(JsonPrimitive(1))) shouldBe "1.00"
            evaluate("0.0000001::DECIMAL(20,10)") shouldBe "0.0000001000"
            evaluate(
                "CAST(:t AS TIMESTAMP)",
                "t" to ValueType.TIME.bound(JsonPrimitive("2026-07-01T01:00:00+02:00")),
            ) shouldBe
                "\"2026-06-30T23:00:00Z\""
            evaluate("CAST(:x AS BOOLEAN)", "x" to null) shouldBe "null"
            // No text has a time with a zone of its own.
            shouldThrow<ValueException> { evaluate("CAST('2026-07-01 01:00:00+02' AS TIMESTAMPTZ)") }
        }

        "a value that is not of its type is not bound" {
            ValueType.INTEGER.bound(Json.parseToJsonElement("1.0")) shouldBe 1L
            ValueType.INTEGER.bound(JsonNull) shouldBe null
            for ((type, text) in listOf(
                ValueType.INTEGER to "1.5",
                ValueType.INTEGER to "9223372036854775808",
                ValueType.BOOLEAN to "\"yes\"",
                ValueType.DATE to "\"2026-02-30\"",
                ValueType.TIME to "\"2026-02-03\"",
                ValueType.TEXT to "{}",
            )) {
                shouldThrow<ValueException> { type.bound(Json.parseToJsonElement(text)) }
            }
            val digits = shouldThrow<ValueException> { ValueType.NUMBER.bound(Json.parseToJsonElement("1".repeat(39))) }
            digits.message shouldBe "it has more than 38 digits"
        }
    })
