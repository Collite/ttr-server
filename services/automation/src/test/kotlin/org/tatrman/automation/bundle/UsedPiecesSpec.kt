// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.WorkflowBundles.declare
import org.tatrman.automation.bundle.WorkflowBundles.withNextAnswer
import org.tatrman.automation.config.PreviewsConfig
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What a manifest says of the pieces it uses is what the commit has: its model, and the manifests beside it. */
class UsedPiecesSpec :
    StringSpec({
        val operations = "automation/operations.ttrm"
        val writes = "automation/write_schemas.ttrm"

        fun Path.change(
            file: String,
            from: String,
            to: String,
        ) = resolve(file).let {
            val text = it.readText()
            withClue("$file has $from") { text.contains(from) shouldBe true }
            it.writeText(text.replace(from, to))
        }

        fun Path.manifest(
            name: String,
            change: (JsonObject) -> Map<String, JsonElement>,
        ) = resolve(WorkflowBundles.manifest(name)).let {
            it.writeText("${JsonObject(change(RecipeManifest.JSON.parseToJsonElement(it.readText()).jsonObject))}")
        }

        /** Changes the entries of `uses` for [used]; an empty list leaves it out. */
        fun Path.uses(
            name: String,
            used: String,
            change: (JsonObject) -> List<Map<String, JsonElement>>,
        ) = manifest(name) { m ->
            var found = false
            val uses =
                m.getValue("uses").jsonArray.flatMap { use ->
                    if (use.jsonObject
                            .getValue("name")
                            .jsonPrimitive.content != used
                    ) {
                        listOf(use)
                    } else {
                        found = true
                        change(use.jsonObject).map(::JsonObject)
                    }
                }
            withClue("$name uses $used") { found shouldBe true }
            m + ("uses" to JsonArray(uses))
        }

        val other = "fingerprint" to JsonPrimitive("sha256:" + "0".repeat(64))

        /** The findings of a commit with [change], each without what it says of the versions. */
        fun findings(change: (Path) -> Unit): List<String> {
            val dir = WorkflowBundles.compiledNow().also(change)
            return shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }
                .diagnostics
                .map { it.substringBefore("; compile ") }
        }

        fun notTheOne(
            piece: String,
            used: String,
        ) = "bundle $piece: its $used is not the one it was compiled with"

        val columns = "what its operations are asked with or answer is not what it was compiled with"

        /** Every manifest of the current sample, by the name of its piece. */
        fun Path.manifests(): Map<String, JsonObject> =
            toFile()
                .walk()
                .filter { it.name == "manifest.json" }
                .map { RecipeManifest.JSON.parseToJsonElement(it.readText()).jsonObject }
                .associateBy { it.getValue("name").jsonPrimitive.content }

        /** The pieces that name [used] in their `uses`, as the sample has it. */
        fun callers(used: String): List<String> =
            WorkflowBundles
                .compiledNow()
                .manifests()
                .filterValues { m ->
                    m.getValue("uses").jsonArray.any {
                        it.jsonObject
                            .getValue("name")
                            .jsonPrimitive.content == used
                    }
                }.keys
                .sorted()

        "every compiled bundle loads as it is" {
            for (dir in listOf(WorkflowBundles.compiledNow(), WorkflowBundles.compiled())) {
                val all = dir.manifests().keys
                all shouldContain "release_blocked_order"
                WorkflowBundles.load(dir).pieces.keys shouldBe all
            }
        }

        "an operation that changed refuses the commit, with every workflow that calls it" {
            val calling = callers("release_order_block")
            calling shouldBe
                listOf(
                    "ask_kind",
                    "change_inside",
                    "release_blocked_order",
                    "release_each",
                    "try_block",
                    "write_release",
                )
            for ((from, to) in listOf(
                "\"erp.release_order_block\"" to "\"erp.another\"",
                "2: refused \"no such block\"" to "2: done",
                "connection: hartland_erp" to "connection: another_erp",
            )) {
                withClue(to) {
                    findings { it.change(operations, from, to) } shouldBe
                        calling.map { notTheOne(it, "operation release_order_block") }
                }
            }
            val reading = callers("read_order_block")
            reading shouldContain "release_blocked_order"
            findings { it.change(operations, "query: order_block_type", "query: active_order_blocks") } shouldBe
                reading.map { notTheOne(it, "operation read_order_block") }
        }

        "an operation that the model does not have refuses the commit" {
            findings { it.change(writes, "def operation settle_invoice", "def operation settle_another") } shouldBe
                listOf("bundle write_settle: its operation settle_invoice is not in the model")
        }

        "a changed column of what an operation is asked with or answers refuses the commit" {
            for ((from, to) in listOf(
                "def column block_id { type: int }, def column action_id" to
                    "def column block_id { type: text }, def column action_id",
                "def column result_code { type: int }" to "def column result_code { type: int, optional: true }",
            )) {
                withClue(to) {
                    findings { it.change(operations, from, to) } shouldContainExactlyInAnyOrder
                        listOf("release_order_block", "release_block_once").flatMap { name ->
                            callers(name).map { notTheOne(it, "operation $name") }
                        }
                }
            }
        }

        "what the query of an operation reads belongs to the operation" {
            val binding = "model/er2db.ttrm"
            val column = "target: { column: db.dbo.order_block."
            val state = "state, $column"
            val type = "block_type, $column"
            val table = "order_block, target: { table: db.dbo."
            val byState = listOf("read_blocks_of_order", "read_missing_lines")

            fun refused(
                file: String,
                from: String,
                to: String,
                operations: List<String>,
            ) = withClue(to) {
                findings { it.change(file, from, to) } shouldContainExactlyInAnyOrder
                    operations.flatMap { name -> callers(name).map { notTheOne(it, "operation $name") } }
            }
            refused(
                "model/queries/order_block.ttrm",
                "select block_type, remark",
                "select remark, block_type",
                listOf("read_order_block"),
            )
            // The query of read_order_block does not name the state.
            refused(binding, "${state}ob_state", "${state}ob_block_type", byState)
            refused(binding, "${type}ob_block_type", "${type}ob_state", byState + "read_order_block")
            refused(binding, "${table}order_block", "${table}order_line", byState + "read_order_block")
        }

        "a target in quotes is the one without them, and one that is no name leads to nothing" {
            fun Path.target(
                from: String,
                to: String,
            ) = change("model/er2db.ttrm", "$from }", "$to }")
            // The manifests are of the model without quotes.
            listOf(
                "table: db.dbo.order_block" to "table: \"order_block\"",
                "column: db.dbo.order_block.ob_state" to "column: \"db.dbo.order_block.ob_state\"",
            ).filterNot { (from, to) ->
                val dir = WorkflowBundles.compiledNow().also { it.target(from, to) }
                runCatching { WorkflowBundles.load(dir).warnings.isEmpty() }.getOrDefault(false)
            }.shouldBeEmpty()

            findings {
                it.target("column: db.dbo.order_block.ob_state", "column: \"db.dbo.order_block.ob state\"")
            } shouldContainExactlyInAnyOrder
                listOf("read_blocks_of_order", "read_missing_lines").flatMap { name ->
                    callers(name).map { notTheOne(it, "operation $name") }
                }
            // No operation reads the stock, so there it is a warning.
            val unread = WorkflowBundles.compiledNow()
            unread.target("column: db.dbo.stock.st_item", "column: \"db.dbo.stock.st item\"")
            WorkflowBundles.load(unread).warnings.single() shouldContain
                "ttr/binding-target-name: 'db.dbo.stock.st item' is not the name of a column"
            // Under automation/ it refuses the commit, and a commit that was taken in before as well.
            unread.resolve("automation/own.ttrm").writeText(
                "package hartland.own\nmodel binding\n\ndef er2db_attribute verdict_route { " +
                    "attribute: er.entity.earlier_verdict.route, target: { column: \"db.dbo.verdict.the route\" } }\n",
            )
            for (stored in listOf(false, true)) {
                withClue("stored: $stored") {
                    shouldThrow<BundleInvalidException> {
                        WorkflowBundles.loader().load(WorkflowBundles.checkout(unread), BundleKind.SERVED, stored)
                    }.diagnostics.single() shouldStartWith "automation/own.ttrm:4: ttr/binding-target-name: "
                }
            }
        }

        "an operation whose query the commit does not have refuses it, and the finding says what is read" {
            findings {
                it.change("model/queries/order_block.ttrm", "def query order_block_type", "def query another")
            }.filter { "bundle" in it } shouldBe
                callers("read_order_block").map {
                    "bundle $it: its operation read_order_block cannot be compared: operation 'read_order_block' " +
                        "names no query 'order_block_type' " +
                        "(the service reads the model from `model/` and `automation/` alone)"
                }
        }

        "an entity with two bindings refuses the commit, with every workflow that reads it" {
            val found =
                findings {
                    it.resolve("model/second.ttrm").writeText(
                        "package hartland.other\nmodel binding\n\ndef er2db_entity order_block_second " +
                            "{ entity: er.entity.order_block, target: { table: db.dbo.order_line } }\n",
                    )
                }
            val reading = listOf("read_order_block", "read_blocks_of_order", "read_missing_lines")
            found.map { it.substringBefore(" cannot be compared: ") } shouldContainExactlyInAnyOrder
                reading.flatMap { name -> callers(name).map { "bundle $it: its operation $name" } }
        }

        "of two schemas with one name an operation is called by the one of its own package" {
            fun Path.second() =
                resolve("automation/second.ttrm").writeText(
                    "package hartland.other\nmodel automation\n\n" +
                        "def schema release_block_in { columns: [def column another { type: text }] }\n",
                )
            WorkflowBundles.load(WorkflowBundles.compiledNow().also { it.second() }).warnings.shouldBeEmpty()
            findings {
                it.second()
                it.change(operations, "def column action_id { type: text }]", "def column action_id { type: int }]")
            } shouldContain notTheOne("write_release", "operation release_order_block")
        }

        "the value of a parameter is compared as the compiler writes it" {
            // The line is `name, type, value`, with a tab between them and a backslash before these characters.
            val line = "invoice_tolerance\ttext\ta\\=b\\,c\\|d"
            val dir = WorkflowBundles.compiledNow()
            dir.change(
                operations,
                "invoice_tolerance { type: { type: decimal, length: 12, precision: 2 }, value: 50.00 }",
                "invoice_tolerance { type: text, value: \"a=b,c|d\" }",
            )
            dir.manifest("release_payment_block") { m ->
                val recipe = m.getValue("recipe").jsonObject
                val one =
                    JsonObject(
                        mapOf("name" to "invoice_tolerance", "type" to "text", "value" to "a=b,c|d")
                            .mapValues { JsonPrimitive(it.value) },
                    )
                val values = JsonPrimitive(Fingerprints.sha256("ttrp-recipe-values/1\n$line\n"))
                m +
                    ("recipe" to JsonObject(recipe + ("parameters" to JsonArray(listOf(one))))) +
                    ("fingerprints" to JsonObject(m.getValue("fingerprints").jsonObject + ("values" to values)))
            }
            WorkflowBundles.load(dir).pieces.keys shouldContain "release_payment_block"
        }

        "a list or an LLM call that changed refuses the commit" {
            val recipe = "release_comment_block"
            findings { it.change(operations, "asks to wait with the order", "asks to wait") } shouldBe
                listOf(
                    "ask_kind" to "order_remark_type",
                    "ask_parts" to "remark_split",
                    recipe to "order_remark_type",
                    "wish_block" to "block_wish",
                ).flatMap { (piece, call) ->
                    listOf(notTheOne(piece, "closed list order_remark_types"), notTheOne(piece, "LLM call $call"))
                }
            findings { it.change(operations, "typing-small", "typing-large") } shouldBe
                listOf("ask_kind", recipe).map { notTheOne(it, "LLM call order_remark_type") }
        }

        "a template of a list that changed refuses the commit too" {
            val asking = listOf("change_after", "change_each", "change_order")
            for ((from, to) in listOf(
                "quantity: int" to "quantity: decimal",
                "asks for another quantity" to "asks for more",
                "        change_quantity:" to "        change_number:",
            )) {
                withClue(to) {
                    val calls = asking.map { it to "order_change" } + ("wish_block" to "block_wish")
                    findings { it.change("automation/llm_schemas.ttrm", from, to) } shouldBe
                        calls.flatMap { (piece, call) ->
                            listOf(notTheOne(piece, "LLM call $call"), notTheOne(piece, "template list order_changes"))
                        }
                }
            }
        }

        "a template list is looked for as a closed one is" {
            val recipe = "release_comment_block"

            fun Path.templates() {
                change(operations, "def closed_list order_remark_types", "def template_list order_remark_types")
                change(operations, "closed_list.order_remark_types", "template_list.order_remark_types")
            }
            findings { it.templates() }.filter { "bundle $recipe:" in it } shouldBe
                listOf(
                    "bundle $recipe: its template list order_remark_types does not stand in its uses",
                    "bundle $recipe: its closed list order_remark_types is not in the model",
                    notTheOne(recipe, "LLM call order_remark_type"),
                )
            findings {
                it.templates()
                it.uses(recipe, "order_remark_types") { one ->
                    listOf(one + ("kind" to JsonPrimitive("template_list")))
                }
            } shouldContain notTheOne(recipe, "template list order_remark_types")
        }

        "a workflow whose operation asks an LLM uses the call and its lists too" {
            val found =
                findings {
                    it.change(
                        operations,
                        "    kind: query,\n    write: false,\n    request: block_key,",
                        "    kind: llm,\n    llm_call: order_remark_type,\n    write: false,\n    request: block_key,",
                    )
                    it.change(operations, "    query: order_block_type,\n", "")
                }
            for (used in listOf("LLM call order_remark_type", "closed list order_remark_types")) {
                found shouldContain "bundle release_blocked_order: its $used does not stand in its uses"
            }
        }

        "a parameter that changed refuses the commit, by its value, its type or its absence" {
            val recipe = "release_payment_block"
            for ((from, to) in listOf(
                "value: 50.00" to "value: 60.00",
                "invoice_tolerance { type: { type: decimal, length: 12, precision: 2 }" to
                    "invoice_tolerance { type: int",
            )) {
                withClue(to) {
                    findings { it.change(operations, from, to) } shouldBe
                        listOf(notTheOne(recipe, "parameter invoice_tolerance"))
                }
            }
            findings { it.change(operations, "def parameter invoice_tolerance", "def parameter another") } shouldBe
                listOf("bundle $recipe: its parameter invoice_tolerance is not in the model")
        }

        "a parameter whose value only the manifest has otherwise refuses the commit" {
            findings {
                it.change(WorkflowBundles.manifest("release_payment_block"), "\"50.00\"", "\"60.00\"")
            } shouldBe listOf(notTheOne("release_payment_block", "parameter invoice_tolerance"))
        }

        "another fingerprint of the values than those of the model refuses the commit" {
            fun Path.values(name: String) =
                manifest(name) { m ->
                    val own = m.getValue("fingerprints").jsonObject
                    m + ("fingerprints" to JsonObject(own + ("values" to other.second)))
                }
            findings { it.values("write_release") } shouldBe
                listOf("bundle write_release: $columns")
            findings { it.values("release_payment_block") } shouldBe
                listOf("bundle release_payment_block: its parameters are not the ones it was compiled with")
        }

        val named =
            listOf(
                Triple("write_release", "release_order_block", "operation"),
                Triple("release_blocked_order", "release_stock_block", "recipe"),
                Triple("release_blocked_order", "format_release", "workflow"),
                Triple("release_stock_block", "goods_not_in_stock", "rule set"),
                Triple("release_payment_block", "open_invoices", "shared context"),
                Triple("release_comment_block", "order_remark_type", "LLM call"),
                Triple("release_comment_block", "order_remark_types", "closed list"),
            )

        "a piece that is named and stands not in the list of the used ones refuses the commit, of every kind" {
            for ((piece, used, kind) in named) {
                withClue(kind) {
                    findings { it.uses(piece, used) { emptyList() } } shouldBe
                        listOf("bundle $piece: its $kind $used does not stand in its uses")
                }
            }
        }

        "a used piece under another fingerprint refuses the commit, of every kind" {
            for ((piece, used, kind) in named) {
                withClue(kind) {
                    findings { it.uses(piece, used) { one -> listOf(one + other) } } shouldContain
                        notTheOne(piece, "$kind $used")
                }
            }
        }

        "a used piece under two fingerprints refuses the commit, of every kind" {
            for ((piece, used, kind) in named) {
                withClue(kind) {
                    findings { it.uses(piece, used) { one -> listOf(one, one + other) } } shouldContain
                        "bundle $piece: its $kind $used stands in its uses with several fingerprints"
                }
            }
        }

        "a recipe or a workflow whose own manifest has another text refuses the commit, with every piece that uses it" {
            fun Path.text(name: String) =
                manifest(name) { m ->
                    val own = m.getValue("fingerprints").jsonObject
                    m + ("fingerprints" to JsonObject(own + ("text" to other.second)))
                }
            findings { it.text("release_payment_block") } shouldBe
                listOf("decide_payment", "release_blocked_order").map {
                    notTheOne(it, "recipe release_payment_block")
                }
            findings { it.text("format_release") } shouldBe
                listOf(notTheOne("release_blocked_order", "workflow format_release"))
        }

        "a workflow that was compiled again for the new version of the one it runs is taken in" {
            WorkflowBundles
                .load(WorkflowBundles.copy().also { it.withNextAnswer() })
                .pieces.keys shouldContain "settle_order"
        }

        "the finding says what to do, and names the two versions that may differ" {
            val dir = WorkflowBundles.compiledNow()
            dir.change(WorkflowBundles.manifest("write_release"), "org.tatrman:ttrp:0.23.7", "org.tatrman:ttrp:0.23.0")
            dir.change(operations, "erp.release_order_block", "erp.another")
            shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }
                .diagnostics
                .last() shouldEndWith
                "; compile the workflow again (compiled by org.tatrman:ttrp:0.23.0, read here with 0.23.7) " +
                "and approve it again"
        }

        "a finding for a used piece of the commit names its compiler too" {
            val dir = WorkflowBundles.compiledNow()
            dir.change(WorkflowBundles.manifest("format_release"), "org.tatrman:ttrp:0.23.7", "org.tatrman:ttrp:0.23.2")
            dir.manifest("format_release") { m ->
                val own = m.getValue("fingerprints").jsonObject
                m + ("fingerprints" to JsonObject(own + ("text" to other.second)))
            }
            shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics shouldBe
                listOf(
                    notTheOne("release_blocked_order", "workflow format_release") +
                        "; compile the workflow format_release (compiled by org.tatrman:ttrp:0.23.2) and the " +
                        "workflow again (compiled by org.tatrman:ttrp:0.23.7, read here with 0.23.7) " +
                        "and approve them again",
                )
        }

        "a refused commit leaves what is served as it is, and a service that starts serves the one before" {
            val good = WorkflowBundles.compiledNow()
            val bad =
                WorkflowBundles.compiledNow().also {
                    it.change(
                        operations,
                        "erp.release_order_block",
                        "erp.another",
                    )
                }
            var now = WorkflowBundles.checkout(good)
            val book = MemoryBook()

            fun replica() = Bundles("master", PreviewsConfig(emptyList(), 24), { now }, WorkflowBundles.loader(), book)
            val running = replica()
            val first = runBlocking { running.refresh() }.bundle
            now = WorkflowBundles.checkout(bad, commit = "b".repeat(40))
            val refused = shouldThrow<AutomationException> { runBlocking { running.refresh() } }
            refused.code shouldBe ErrorCode.BUNDLE_INVALID
            running.served.shouldNotBeNull().id shouldBe first.id
            running.refreshFailed shouldBe true

            val started = replica()
            runBlocking { started.start() }
            started.served.shouldNotBeNull().id shouldBe first.id
            shouldThrow<AutomationException> { runBlocking { started.refresh() } }.code shouldBe
                ErrorCode.BUNDLE_INVALID
            started.served.shouldNotBeNull().id shouldBe first.id

            // Nothing was served before: nothing is.
            val empty =
                Bundles("master", PreviewsConfig(emptyList(), 24), { now }, WorkflowBundles.loader(), MemoryBook())
            shouldThrow<AutomationException> { runBlocking { empty.start() } }.code shouldBe ErrorCode.BUNDLE_INVALID
            empty.served shouldBe null
        }

        "a preview is refused as the main branch is" {
            val dir =
                WorkflowBundles.compiledNow().also {
                    it.change(
                        operations,
                        "erp.release_order_block",
                        "erp.another",
                    )
                }
            shouldThrow<BundleInvalidException> {
                WorkflowBundles.loader().load(WorkflowBundles.checkout(dir), BundleKind.PREVIEW)
            }.diagnostics.size shouldBe callers("release_order_block").size
        }

        "of two LLM calls with one name a recipe has its own, and none when neither is, in a stored bundle too" {
            fun Path.second() {
                val text = resolve(operations).readText()
                val call = text.substring(text.indexOf("def llm_call"), text.indexOf("def closed_list"))
                resolve("automation/second.ttrm").writeText(
                    "package hartland.other\nimport hartland.automation.*\nmodel automation\n\n" +
                        call.replace("typing-small", "typing-large"),
                )
            }
            val recipe = "release_comment_block"

            fun load(
                compared: Boolean,
                change: (Path) -> Unit = {},
            ) = WorkflowBundles.load(
                WorkflowBundles.compiledNow().also {
                    it.second()
                    change(it)
                },
                compared = compared,
            )
            load(compared = true)
                .pieces
                .getValue(recipe)
                .recipe!!
                .llmTexts
                .getValue("typing")
                .model shouldBe "typing-small"
            findings {
                it.second()
                it.uses(recipe, "order_remark_types") { emptyList() }
            } shouldBe listOf("bundle $recipe: its closed list order_remark_types does not stand in its uses")
            shouldThrow<BundleInvalidException> {
                load(compared = false) { it.change(operations, "typing-small", "typing-medium") }
            }.diagnostics shouldBe
                listOf("bundle $recipe: the model has several LLM calls order_remark_type, and none is its own")
        }

        "a bundle that was taken in is not compared again" {
            val dir = WorkflowBundles.compiledNow()
            dir.change(operations, "erp.release_order_block", "erp.another")
            dir.change(operations, "asks to wait with the order", "asks to wait")
            val stored = WorkflowBundles.loader().load(WorkflowBundles.checkout(dir), BundleKind.SERVED, stored = true)
            stored.warnings.shouldBeEmpty()
            stored.pieces
                .getValue("release_comment_block")
                .recipe!!
                .llmTexts
                .getValue("typing")
                .model shouldBe "typing-small"
        }

        "a set that a step gives a recipe has the columns that the recipe declares, each of a type that fits" {
            val columns =
                mapOf(
                    "integer" to """{"type": "integer"}""",
                    "whole" to """{"type": ["number", "null"], "precision": 12, "scale": 0}""",
                    "decimal" to """{"type": "number", "precision": 12, "scale": 2}""",
                    "float" to """{"type": "number"}""",
                    "text" to TEXT,
                    "date" to """{"type": "string", "format": "date"}""",
                    "time" to """{"type": "string", "format": "date-time"}""",
                    "bool" to """{"type": "boolean"}""",
                    "list" to """{"type": "array"}""",
                )
            val declared = Regex("""\{\s*"name": "short_quantity",\s*"type": "int"\s*}""")

            /** What is said of a commit whose set has every one of them, and whose recipe declares each as a [type]. */
            fun refused(type: String): List<String> {
                val dir = oneCaller()
                val all = columns.entries.joinToString(prefix = "{", postfix = "}") { "\"${it.key}\": ${it.value}" }
                dir.declare("decide_given", "steps.0.out.schema.properties", all)
                val recipe = dir.resolve(WorkflowBundles.manifest("missing_given"))
                val text = recipe.readText()
                withClue("the recipe declares the column once") { declared.findAll(text).count() shouldBe 1 }
                recipe.writeText(
                    declared.replace(text) { columns.keys.joinToString { """{"name": "$it", "type": "$type"}""" } },
                )
                return shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }
                    .diagnostics
                    .filter { "gives the recipe" in it }
                    .map { it.substringBefore("; compile ") }
            }
            for ((type, fitting) in mapOf(
                "int" to setOf("integer", "whole"),
                "decimal" to setOf("integer", "whole", "decimal", "float"),
                // It stands there also for a type that the compiler has no word for.
                "text" to columns.keys - "list",
                "date" to setOf("date"),
                "timestamp" to setOf("date", "time"),
                "bool" to setOf("bool"),
            )) {
                val said = refused(type).map { it.substringAfter("with the column ").substringBefore(" as ") }
                withClue(type) { said shouldBe (columns.keys - fitting).toList() }
            }
            val asked = "bundle decide_given: its step verdicts gives the recipe missing_given the set lines"
            refused("int").let {
                it shouldContain "$asked with the column text as text, and the recipe has it as int"
                it shouldContain "$asked with the column list as a type that is not known, and the recipe has it as int"
            }
        }

        "a column that nobody reads may have any type of a database, for the recipe has it as text" {
            // Each as the compiler writes it for the step; for the recipe it writes `text`.
            val columns =
                mapOf(
                    "bigint" to """{"type": "integer"}""",
                    "smallint" to """{"type": "integer"}""",
                    "long" to """{"type": "integer"}""",
                    "money" to """{"type": "number", "precision": 19, "scale": 4}""",
                    "numeric" to """{"type": "number", "precision": 19, "scale": 2}""",
                    "real" to """{"type": "number"}""",
                    "bit" to """{"type": "boolean"}""",
                    "datetime2" to """{"type": "string", "format": "date-time"}""",
                )
            val last = Regex("""\{\s*"name": "short_quantity",\s*"type": "int"\s*}""")

            fun load(given: Map<String, String>): Bundle {
                val dir = oneCaller()
                val more = given.entries.joinToString(prefix = "{", postfix = "}") { "\"${it.key}\": ${it.value}" }
                dir.declare("decide_given", "steps.0.out.schema.properties", more)
                val recipe = dir.resolve(WorkflowBundles.manifest("missing_given"))
                val text = recipe.readText()
                recipe.writeText(
                    last.replace(text) { found ->
                        found.value + columns.keys.joinToString("") { """, {"name": "$it", "type": "text"}""" }
                    },
                )
                return WorkflowBundles.load(dir)
            }
            load(columns).let {
                it.warnings.shouldBeEmpty()
                val given =
                    it.pieces
                        .getValue("missing_given")
                        .recipe!!
                        .recipe.given
                given.single().columns.map { c -> c.name } shouldBe
                    listOf("block_id", "short_quantity") + columns.keys
            }
            // One that is not there is missing, whatever the recipe says of its type.
            shouldThrow<BundleInvalidException> { load(columns - "money") }.diagnostics.single() shouldStartWith
                "bundle decide_given: its step verdicts gives the recipe missing_given the set lines, " +
                "which has no column money"
        }

        "a set without a column that the recipe declares refuses the commit, and both are named" {
            findings { dir ->
                dir.resolve(WorkflowBundles.manifest("decide_given")).let {
                    it.writeText(it.readText().replace("short_quantity", "quantity"))
                }
            } shouldContain
                "bundle decide_given: its step verdicts gives the recipe missing_given the set lines, " +
                "which has no column short_quantity"
            // More columns than the recipe reads are no fault, and neither is a commit that was taken in before.
            val dir = WorkflowBundles.compiledNow()
            dir.declare("decide_given", "steps.0.out.schema.properties", """{"remark": {"type": "string"}}""")
            WorkflowBundles.load(dir).warnings.isEmpty() shouldBe true
            dir.declare("decide_given", "steps.0.out.schema.properties", """{"short_quantity": $TEXT}""")
            WorkflowBundles.load(dir, compared = false).pieces.containsKey("decide_given") shouldBe true
        }
    })

private const val TEXT = """{"type": "string"}"""

/** `missing_given` with one caller, `decide_given`: a case that gives the recipe other columns changes that one with it. */
private fun oneCaller(): Path =
    WorkflowBundles.compiledNow().also {
        it.resolve("automation/given_each").toFile().deleteRecursively() shouldBe true
    }
