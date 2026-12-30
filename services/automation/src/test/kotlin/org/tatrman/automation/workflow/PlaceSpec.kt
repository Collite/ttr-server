// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBranch
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.HeldRows
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.TooMuchHeld
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import java.nio.file.Files
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What a name of a workflow's text means where the workflow stands, and one value of a set. */
class PlaceSpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
        val block = bundle.pieces.getValue("words_passed").let { Reference(it, "block.block_type") }

        fun place(
            root: String,
            path: String,
        ) = Place.of(bundle, root, path, null)

        "a step of the run's own workflow stands where the manifest has it" {
            val place = place("two_blocks", "one")
            place.piece.name shouldBe "two_blocks"
            place.caller shouldBe null
            place.at("one") shouldBe "one"
        }

        "a step of a called workflow stands under each step that runs one, and the workflow is the called one" {
            for ((path, name) in listOf(
                "one/if_1" to "checked_block",
                "other/said/block" to "block_words",
                "other/said/ttr_return_1" to "block_words",
            )) {
                val place = place("two_blocks", path)
                place.piece.name shouldBe name
                place.at(path.substringAfterLast('/')) shouldBe path
            }
            place("two_blocks", "other/said/block").caller!!.let {
                it.step.name shouldBe "said"
                it.place.caller!!
                    .step.name shouldBe "other"
            }
        }

        "a step in a round stands under the loop with the round's number, and one outside it where the loop stands" {
            val round = place("release_order", "per_block[2]/released")
            round.piece.name shouldBe "release_order"
            round.round!!.number shouldBe 2
            round.at("per_block/released") shouldBe "per_block[2]/released"
            round.at("blocks") shouldBe "blocks"
            round.roundOf("block") shouldBe round.round
            round.roundOf("line") shouldBe null
            // A workflow that a round runs has steps of its own, and nothing of the round.
            val called = place("release_order", "per_block[2]/released/release")
            called.at("release") shouldBe "per_block[2]/released/release"
            called.round shouldBe null
            called.roundOf("block") shouldBe null
        }

        "in a loop inside a loop each item is the one of its own round" {
            val inner = place("lines_of_each", "for_each_1[3]/per_line[0]/said")
            inner.at("for_each_1/per_line/said") shouldBe "for_each_1[3]/per_line[0]/said"
            inner.at("for_each_1/lines") shouldBe "for_each_1[3]/lines"
            inner.at("blocks") shouldBe "blocks"
            inner.roundOf("line")!!.number shouldBe 0
            inner.roundOf("block")!!.number shouldBe 3
        }

        "the path of a round is a loop's name and a number, and the rounds around a path are the outermost first" {
            RoundPath.of("per_block") shouldBe null
            RoundPath.of("a[1]/per_line[12]")!!.let { it.loop to it.number } shouldBe ("a[1]/per_line" to 12)
            RoundPath.around("a/b") shouldBe emptyList()
            RoundPath.around("a[1]/x/b[2]/c") shouldBe listOf("a[1]", "a[1]/x/b[2]")
            RoundPath.around("a[1]/x/b[2]") shouldBe listOf("a[1]")
        }

        "the columns of a row that a loop names are those of its steps, also of a loop inside it and of a branch" {
            fun named(
                workflow: String,
                loop: String,
            ) = Loops.named(
                bundle.pieces
                    .getValue(workflow)
                    .steps
                    .first { it.name == loop },
            )
            named("release_order", "per_block") shouldBe setOf("block_id")
            named("lines_of_each", "for_each_1") shouldBe setOf("block_id", "block_type")
            named("release_each", "per_block") shouldBe setOf("block_id", "block_type")
            named("nothing_each", "per_block") shouldBe emptySet()

            // In a branch alone.
            val loop =
                bundle.pieces
                    .getValue("lines_of_each")
                    .steps
                    .first { it.name == "for_each_1" }
            val inBranch = WorkflowBranch(JsonPrimitive(true), "then", loop.steps.orEmpty())
            Loops.named(loop.copy(steps = listOf(WorkflowStep("if", branches = listOf(inBranch))))) shouldBe
                setOf("block_id", "block_type")
        }

        "a loop goes over a set of which the manifest declares every column" {
            val piece = bundle.pieces.getValue("lines_of_each")
            val loop = piece.steps.first { it.name == "for_each_1" }
            ValuePerformers.lacks(piece, loop) shouldBe null
            ValuePerformers.lacks(piece, loop.copy(over = "nothing")) shouldBe
                "it goes over nothing, which the manifest does not declare as a set"
            ValuePerformers.lacks(piece, loop.copy(over = "request")) shouldBe
                "it goes over request, which the manifest does not declare as a set"
        }

        "an expression reads as a whole only what the manifest declares as a set" {
            val piece = bundle.pieces.getValue("count_lines")
            val step = piece.steps.first { it.name == "number" }
            ValuePerformers.lacks(piece, step) shouldBe null
            for (ref in listOf("nothing", "largest", "request.order")) {
                val other = step.copy(input = step.input!!.mapValues { it.value.copy(ref = ref) })
                ValuePerformers.lacks(piece, other) shouldBe
                    "it reads the set $ref as a whole, which the manifest does not declare as a set"
            }
        }

        fun staged(
            type: String,
            vararg values: Any?,
            column: String = "block_type",
        ): Pair<StagingStore, JsonObject> {
            val store = LocalStagingStore(Files.createTempDirectory("place"))
            val table =
                Table(
                    listOf(ManifestColumn("remark", "text"), ManifestColumn(column, type)),
                    values.map { listOf("r", it) },
                )
            val bytes = ArrowTables.encode(table)
            store.putIfAbsent("runs/a.arrow", bytes)
            val sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            return store to
                JsonObject(
                    mapOf(
                        "ref" to JsonPrimitive("runs/a.arrow"),
                        "rows" to JsonPrimitive(values.size),
                        "sha256" to JsonPrimitive(sum),
                    ),
                )
        }

        fun one(
            set: Pair<StagingStore, JsonObject?>,
            released: Boolean = false,
        ) = StagedSets.one(set.first, set.second, block, "said.block", "a/block") { released }

        "a record that has a column ref, or one of each name that a set's reference has, is none" {
            StagedSets.isReference(StagedSets.reference("runs/a.arrow", 0, ByteArray(0))) shouldBe true
            for (record in listOf(
                """{"kind": "hold"}""",
                """{"ref": "A-17"}""",
                """{"ref": null, "bytes": null}""",
                """{"ref": "A-17", "rows": "1", "bytes": "12", "sha256": "x"}""",
            )) {
                withClue(record) {
                    StagedSets.isReference(Json.parseToJsonElement(record).jsonObject) shouldBe false
                }
            }
        }

        "the one value of a set comes as its type is written in JSON" {
            for ((type, value, json) in listOf(
                Triple("text", "stock", "\"stock\""),
                Triple("int", 9007199254740993L, "9007199254740993"),
                Triple("decimal", "12.50".toBigDecimal(), "12.50"),
                Triple("float", 0.1, "0.1"),
                Triple("bool", true, "true"),
                Triple("date", LocalDate.parse("2026-02-28"), "\"2026-02-28\""),
                Triple(
                    "timestamp",
                    LocalDateTime.parse("2026-02-28T22:30:00.123456"),
                    "\"2026-02-28T22:30:00.123456Z\"",
                ),
                Triple("timestamptz", OffsetDateTime.parse("2026-02-28T22:30:00Z"), "\"2026-02-28T22:30:00Z\""),
                Triple("text", null, "null"),
            )) {
                one(staged(type, value)).toString() shouldBe json
            }
        }

        "no row is null, as is a step that did not run; several are a failure that names the reference and the number" {
            one(staged("text")) shouldBe JsonNull
            one(staged("text").first to null) shouldBe JsonNull
            val (_, three) = staged("text", "a", "b", "c")
            // By the number that the step has answered: nothing is fetched.
            val unasked = LocalStagingStore(Files.createTempDirectory("place"))
            shouldThrow<ValueException> { one(unasked to three) }.message shouldBe
                "said.block is to be one value, and the step a/block answered 3 rows"
        }

        "a set that is no longer kept is a failure, and a store that does not answer is none of the step's" {
            shouldThrow<ValueException> { one(staged("text", "a"), released = true) }.message shouldBe
                "said.block cannot be read: the rows of the step a/block are no longer kept"
            val (store, set) = staged("text", "a")
            // The store itself says that it is not there: released a moment ago, or expired.
            store.delete("runs/a.arrow")
            shouldThrow<ValueException> { one(store to set) }.message shouldBe
                "said.block cannot be read: the rows of the step a/block are no longer kept"
            val away =
                object : StagingStore by store {
                    override fun get(path: String): ByteArray = error("away")
                }
            shouldThrow<StagingFailed> { one(away to set) }
        }

        "what became of a write is a value of its own, also of a write that answers a set" {
            val dir = WorkflowBundles.compiledNow()
            dir.resolve(WorkflowBundles.manifest("words_passed")).let {
                it.writeText(it.readText().replaceFirst("\"write\": false", "\"write\": true"))
            }
            val piece = WorkflowBundles.load(dir).pieces.getValue("words_passed")
            for (own in listOf("effect", "refusedBy", "reason")) Reference(piece, "block.$own").ofSet shouldBe false
            Reference(piece, "block.block_type").ofSet shouldBe true
            // A step may be named as one of them. Its name alone is its set.
            for (own in listOf("effect", "refusedBy", "reason")) {
                val workflow = piece.manifest.workflow!!
                val steps = workflow.steps.map { if (it.name == "block") it.copy(name = own, path = own) else it }
                val named = LoadedPiece(piece.manifest.copy(workflow = workflow.copy(steps = steps)))
                withClue(own) {
                    Reference(named, own).let { it.ofSet to it.path } shouldBe (true to own)
                    Reference(named, "$own.$own").ofSet shouldBe false
                }
            }
        }

        "a column of a set that is read may have any name, also one that the service itself uses" {
            val manifest = WorkflowBundles.manifest("words_passed")
            val names =
                listOf(
                    "effect",
                    "refusedBy",
                    "reason",
                    "ref",
                    "rows",
                    "bytes",
                    "sha256",
                    "set",
                    "key",
                    "state",
                    "output",
                    "request",
                )
            for (name in names) {
                val dir = WorkflowBundles.compiledNow()
                dir.resolve(manifest).let { it.writeText(it.readText().replace("block_type", name)) }
                val of = Reference(WorkflowBundles.load(dir).pieces.getValue("words_passed"), "block.$name")
                withClue(name) {
                    Triple(of.ofSet, of.type, of.path) shouldBe Triple(true, ValueType.TEXT, "block")
                    val (store, set) = staged("text", "stock", column = name)
                    StagedSets.one(store, set, of, of.text, "block") { false } shouldBe JsonPrimitive("stock")
                }
            }
        }

        "a stored set that cannot be read as one is a failure at once: another try reads the same" {
            val (store, set) = staged("text", "a")
            // The last one is a set as well, with one other value: it is not the one that the step has written.
            val another = staged("text", "b").first.get("runs/a.arrow")
            for (broken in listOf(
                "no set".toByteArray(),
                store.get("runs/a.arrow").copyOf(40),
                ByteArray(0),
                another,
            )) {
                val other =
                    object : StagingStore by store {
                        override fun get(path: String) = broken
                    }
                shouldThrow<ValueException> { one(other to set) }.message shouldBe
                    "said.block cannot be read: what is stored of the step a/block is broken"
            }
        }

        "a round reads the row at its own place, by the names of the columns" {
            val three = staged("text", "a", null, "c ")

            fun row(
                number: Int,
                released: Boolean = false,
            ) = StagedSets.row(three.first, three.second, number, "block.block_type", "a/block") { released }
            row(0) shouldBe mapOf("remark" to "r", "block_type" to "a")
            row(1) shouldBe mapOf("remark" to "r", "block_type" to null)
            row(2) shouldBe mapOf("remark" to "r", "block_type" to "c ")
            shouldThrow<ValueException> { row(0, released = true) }.message shouldBe
                "block.block_type cannot be read: the rows of the step a/block are no longer kept"
        }

        "a set as a whole has every row and its columns, also without a row, and counts what it holds" {
            fun whole(
                set: Pair<StagingStore, JsonObject>,
                released: Boolean = false,
                held: HeldRows? = null,
            ) = StagedSets.whole(set.first, SetAt("a/block", set.second, released), "the set block", held)
            val held = HeldRows(1_000)
            val three = staged("text", "a", null, "c ")
            whole(three, held = held).rows shouldBe listOf(listOf("r", "a"), listOf("r", null), listOf("r", "c "))
            held.bytes shouldBe three.let { whole(it).rows.sumOf { row -> row.sumOf(HeldRows::weight) } }
            whole(staged("int")).let { it.columns.map { c -> c.name to c.type } to it.rows.size } shouldBe
                (listOf("remark" to "text", "block_type" to "int") to 0)
            shouldThrow<TooMuchHeld> { whole(three, held = HeldRows(10)) }

            val gone = "the set block cannot be read: the rows of the step a/block are no longer kept"
            shouldThrow<ValueException> { whole(three, released = true) }.message shouldBe gone

            fun kept(get: () -> ByteArray) =
                object : StagingStore by three.first {
                    override fun get(path: String) = get()
                } to three.second
            shouldThrow<ValueException> { whole(kept { ByteArray(0) }) }.message shouldBe
                "the set block cannot be read: what is stored of the step a/block is broken"
            shouldThrow<StagingFailed> { whole(kept { error("away") }) }
            three.first.delete("runs/a.arrow")
            shouldThrow<ValueException> { whole(three) }.message shouldBe gone
        }

        "a set is named by the step's path in the run" {
            val (store, _) = staged("text")
            val step =
                bundle.pieces
                    .getValue("block_words")
                    .steps
                    .first()
            val run = UUID.randomUUID()
            val columns = listOf(ManifestColumn("block_type", "text"), ManifestColumn("remark", "text"))
            val refs =
                listOf("one" to "payment", "other" to "stock").map { (at, type) ->
                    StagedSets
                        .stage(store, step, run, "$at/said/block", 1, Table(columns, listOf(listOf(type, null))))
                        .text("ref")
                }
            refs shouldBe listOf("runs/$run/steps/one/said/block.1.arrow", "runs/$run/steps/other/said/block.1.arrow")
        }

        "a step that runs another workflow lacks nothing, unless it hands on a set as a whole" {
            val piece = bundle.pieces.getValue("words_passed")
            val step = piece.steps.first { it.kind == "do" }
            ValuePerformers.lacks(piece, step) shouldBe null
            val whole = step.copy(input = step.input!!.mapValues { it.value.copy(ref = "block", set = true) })
            ValuePerformers.lacks(piece, whole) shouldBe
                "it hands on the set block as a whole, and none can be yet"
        }
    })

private fun JsonObject.text(name: String) = (getValue(name) as JsonPrimitive).content
