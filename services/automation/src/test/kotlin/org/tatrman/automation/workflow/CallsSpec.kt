// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonPrimitive
import java.time.Duration
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleInvalidException
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.journal.VerdictTable
import org.tatrman.automation.llm.LlmConfig
import org.tatrman.automation.llm.LlmGateway
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.staging.LocalStagingStore
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Whom a call acts as, and which calls the service does not take. */
class CallsSpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiled())
        val run = UUID.randomUUID()
        val deployment = "release_blocked_order"
        val client = Caller("client", "client", setOf("order_desk"), TokenKind.SERVICE, "")
        val user = Caller("ada", "ada", setOf("clerk"), TokenKind.SERVICE, "")

        fun scope(
            mode: String?,
            identity: String? = null,
            user: Caller? = null,
            of: String? = deployment,
        ) = RunScopes.of(run, { bundle }, RunScopes.StoredRun(of, mode, identity, client, user))

        "a run acts as the identity its deployment names, with that identity's credential" {
            val scope = scope("identity", "automation_decider", user)
            scope.world to scope.run shouldBe ("hero" to run)
            scope.identity shouldBe
                RunIdentity(
                    client,
                    RunAsRef.Named("automation_decider"),
                    "svc-hartland-automation",
                    "TTR_CONN_AUTOMATION_DECIDER",
                )
            scope("author", "automation_decider").identity.runAs shouldBe RunAsRef.Author
        }

        "on behalf of a user it acts as the user with the user's roles, and as the caller with the caller's" {
            scope("on_behalf_of", user = user).identity shouldBe RunIdentity(user, RunAsRef.Caller, "ada", null)
            scope("caller", user = user).identity shouldBe RunIdentity(client, RunAsRef.Caller, "client", null)
        }

        "a run whose row says where and as whom takes nothing of it from its bundle" {
            fun stored(
                mode: String,
                user: Caller? = null,
                gates: Boolean = false,
                acts: RunsAs = RunsAs("hero_two", "svc-other", "TTR_CONN_OTHER", gates),
            ) = RunScopes.of(
                run,
                { error("the bundle is not asked") },
                RunScopes.StoredRun("gone", mode, "nobody", client, user, acts = acts),
            )
            stored("identity").let {
                it.world shouldBe "hero_two"
                it.identity shouldBe RunIdentity(client, RunAsRef.Named("nobody"), "svc-other", "TTR_CONN_OTHER")
                it.gate shouldBe null
            }
            stored("author").identity.runAs shouldBe RunAsRef.Author
            stored("on_behalf_of", user).identity shouldBe RunIdentity(user, RunAsRef.Caller, "ada", null)
            stored("caller").identity.principal shouldBe "client"
            stored("identity", user, gates = true).gate?.principal shouldBe "ada"
            stored("identity", user, gates = false).gate shouldBe null
            shouldThrow<ValueException> { stored("identity", acts = RunsAs("hero_two", null, null, false)) }
                .message shouldBe "the run does not say whom it runs as"
        }

        "a run that does not say whom it acts as, or where, makes no call" {
            for ((call, message) in listOf<Pair<() -> CallScope, String>>(
                { scope("identity", "nobody") } to "the world hero has no identity nobody",
                { scope("identity") } to "the world hero has no identity null",
                { scope("on_behalf_of") } to "the run is on behalf of a user and has none",
                { scope(null) } to "the run does not say whom it runs as",
                { scope("other") } to "the run does not say whom it runs as",
                { scope("caller", of = "gone") } to
                    "no world of the run's bundle declares its deployment gone",
            )) {
                shouldThrow<ValueException> { call() }.message shouldBe message
            }
        }

        fun lacks(change: (String) -> String = { it }): String? {
            val dir = WorkflowBundles.compiled()
            dir.resolve(WorkflowBundles.manifest("trailing_names")).let {
                val before = it.readText()
                it.writeText(change(before))
            }
            val changed = WorkflowBundles.load(dir, compared = false)
            val piece: LoadedPiece = changed.pieces.getValue("trailing_names")
            val staging = LocalStagingStore(Files.createTempDirectory("calls"))
            return ServicePerformers(QueryCall(NoDoor, emptySet(), staging, 1), CallDefaults())
                .within(changed)
                .lacks(piece, piece.steps.first())
        }

        "a call of a query can be made, and one of a kind that is not known or that needs an approval cannot" {
            lacks() shouldBe null
            lacks { it.replace("\"approval\": \"none\"", "\"approval\": \"required\"") } shouldBe
                "a query is not approved by anybody"
            lacks { it.replace("\"operation\": \"read_blocks_of_order\"", "\"operation\": \"gone\"") } shouldBe
                "a call of the operation gone (unknown) cannot be made yet"
            lacks { it.replace("\"write\": false", "\"write\": true") } shouldBe "a query that writes cannot be made"
            lacks { it.replaceFirst("\"set\": false", "\"set\": true") } shouldBe
                "it hands on the set request.order as a whole, and none can be yet"
        }

        "a call of a procedure that writes can be made; each other call says what is missing" {
            fun lacks(
                workflow: String = "write_release",
                file: String = "operations.ttrm",
                change: (String) -> String = { it },
            ): String? {
                val dir = WorkflowBundles.compiledNow()
                dir.resolve("automation/$file").let { it.writeText(change(it.readText())) }
                val changed = WorkflowBundles.load(dir, compared = false)
                val piece = changed.pieces.getValue(workflow)
                val performers =
                    ServicePerformers(
                        QueryCall(NoDoor, emptySet(), NO_STAGING, 1),
                        CallDefaults(),
                        procedures = ProcedureCall(NoDoor, emptyMap()),
                    )
                return WorkflowPieces.unsupported(changed, piece, performers)?.message?.substringAfter(": ")
            }
            val manifest = "write_release/write_release.bundle/manifest.json"
            for (workflow in listOf("write_release", "write_note", "write_once", "write_settle")) {
                lacks(workflow) shouldBe null
            }
            lacks(file = manifest) { it.replace("\"write\": true", "\"write\": false") } shouldBe
                "a procedure that writes nothing cannot be called yet"
            lacks(file = manifest) { it.replace("\"approval\": \"none\"", "\"approval\": \"required\"") } shouldBe null
            lacks("write_note", "write_schemas.ttrm") {
                it.replace(
                    Regex("(?s)(def operation note_block \\{).*?returns: \\{ 0: done \\},"),
                    "$1 kind: http, method: post, url: \"https://erp.example/notes\", body: note_in, write: true, " +
                        "request: note_in, response: note_out, idempotency: none, returns: { 201: done }, ",
                )
            } shouldBe
                "the operation note_block calls a web service, and none can be called yet"
            lacks("ask_agent") shouldBe "the operation ask_words asks an agent, and none can be asked yet"
        }

        "a call that asks an LLM can be made where a gateway is set up; what it cannot answer is named" {
            val typist = Typist(LlmGateway(LlmConfig.of("http://127.0.0.1:1", "k", "c")!!), 1, 1, 1)

            fun lacks(
                workflow: String,
                typist: Typist? = null,
                file: String = "llm_schemas.ttrm",
                change: (String) -> String = { it },
            ): String? {
                val dir = WorkflowBundles.compiledNow()
                dir.resolve("automation/$file").let { it.writeText(change(it.readText())) }
                val changed = WorkflowBundles.load(dir, compared = false)
                val piece = changed.pieces.getValue(workflow)
                return ServicePerformers(QueryCall(NoDoor, emptySet(), NO_STAGING, 1), CallDefaults(), typist = typist)
                    .within(changed)
                    .lacks(piece, piece.steps.first())
            }
            lacks("ask_kind") shouldBe "the operation type_order_remark asks an LLM, and no LLM gateway is set up"
            lacks("ask_kind", typist) shouldBe null
            lacks("ask_parts", typist) shouldBe null
            val split = "returns: rows { part: free_text, remark_type: closed_list.order_remark_types }"
            lacks("ask_parts", typist) { it.replace(split, split.replace("part:", "piece:")) } shouldBe
                "the operation split_remark answers part, which is no field of its LLM call remark_split"
            lacks("ask_parts", typist) { it.replace(split, split.replace("rows ", "")) } shouldBe
                "the operation split_remark and its LLM call remark_split do not both answer a set"
            // A model without the list that a call names comes to no request: it is refused when it is loaded.
            shouldThrow<BundleInvalidException> {
                lacks("ask_parts", typist, "operations.ttrm") {
                    it.replace("def closed_list order_remark_types", "def closed_list other_types")
                }
            }.message shouldContain "llm_call 'remark_split': returns.remark_type names no closed_list"
            val call = "def llm_call remark_split {"
            // Nothing says which of two the operation means.
            val second =
                WorkflowBundles.compiledNow().let { dir ->
                    val text = dir.resolve("automation/llm_schemas.ttrm").readText()
                    dir.resolve("automation/second.ttrm").writeText(
                        "package hartland.other\nimport hartland.automation.*\nmodel automation\n\n" +
                            call + text.substringAfter(call).substringBefore("\n}") + "\n}\n",
                    )
                    WorkflowBundles.load(dir, compared = false)
                }
            second.pieces.getValue("ask_parts").let { piece ->
                ServicePerformers(QueryCall(NoDoor, emptySet(), NO_STAGING, 1), CallDefaults(), typist = typist)
                    .within(second)
                    .lacks(piece, piece.steps.first())
            } shouldBe
                "the operation split_remark cannot ask an LLM: the model has not one LLM call remark_split"
            val manifest = "ask_parts/ask_parts.bundle/manifest.json"
            lacks("ask_parts", typist, manifest) { it.replace("\"write\": false", "\"write\": true") } shouldBe
                "the operation split_remark asks an LLM, and such a call writes nothing"
            val text = Regex("(\"remark_type\": \\{\\s+\"type\"): \"string\"")
            lacks("ask_parts", typist, manifest) { it.replace(text, "$1: \"integer\"") } shouldBe
                "the operation split_remark answers remark_type, which is not declared as a text"
        }

        "the step and its LLM call can both say how often it is sent, and the smaller number holds" {
            val asking = WorkflowBundles.load(WorkflowBundles.compiledNow())
            val step =
                asking.pieces
                    .getValue("ask_kind")
                    .steps
                    .first()
            val operation = checkNotNull(asking.operation(checkNotNull(step.operation)))
            // The call itself says 2.
            val none = JsonPrimitive("none")
            for ((said, holds) in listOf(null to 2, none to 1, JsonPrimitive(1) to 1, JsonPrimitive(5) to 2)) {
                val ask = StepLlmCall.of(asking, operation, step.copy(retry = said)).about(emptyMap())
                withClue("the step says $said") { ask.text.sends shouldBe holds }
            }
        }

        "a name that two operations have is not one of them: the step is refused, and the load warns" {
            val dir = WorkflowBundles.compiled()
            val first = dir.resolve("automation/blocks_of_order.ttrm").readText()
            val second = first.replace("package hartland.automation", "package hartland.other")
            check(second != first) { "the package changed" }
            dir.resolve("automation/second.ttrm").writeText(second)
            val changed = WorkflowBundles.load(dir)
            changed.operation("read_blocks_of_order") shouldBe null
            val both =
                "operation read_blocks_of_order is ambiguous: " +
                    "[hartland.automation.read_blocks_of_order, hartland.other.read_blocks_of_order]"
            changed.model.operations("hartland.other.read_blocks_of_order").size shouldBe 1
            val piece = changed.pieces.getValue("trailing_names")
            ServicePerformers(QueryCall(NoDoor, emptySet(), NO_STAGING, 1), CallDefaults())
                .within(changed)
                .lacks(piece, piece.steps.first()) shouldBe both
            changed.warnings.filter { it.startsWith("workflow trailing_names") } shouldBe
                listOf("workflow trailing_names: the step a_ cannot be performed: $both")
        }

        "a query in another language than SQL cannot be sent, and is named" {
            val dir = WorkflowBundles.compiled()
            dir.resolve("model/queries/blocks_of_order.ttrm").let {
                it.writeText(it.readText().replace("language: SQL", "language: TRANSFORMATION_DSL"))
            }
            val changed = WorkflowBundles.load(dir, compared = false)
            val piece = changed.pieces.getValue("trailing_names")
            val lacks =
                ServicePerformers(QueryCall(NoDoor, emptySet(), NO_STAGING, 1), CallDefaults())
                    .within(changed)
                    .lacks(piece, piece.steps.first())
            lacks!!.substringAfter(" is ") shouldBe "TRANSFORMATION_DSL, not SQL over entities"
        }

        "a decision is performed for a recipe with a rule set and nothing else; what is lacking is named" {
            val served = WorkflowBundles.load(WorkflowBundles.compiledNow())

            fun lacks(
                workflow: String,
                decides: Boolean = true,
                bundle: Bundle = served,
                table: VerdictTable? = null,
                typist: Typist? = null,
            ): String? {
                val piece = bundle.pieces.getValue(workflow)
                val decide =
                    DecideStep(
                        Decisions(NoDoor, 1, 1, Long.MAX_VALUE, typist = typist),
                        NO_STAGING,
                        Duration.ofSeconds(1),
                        table,
                    ).takeIf { decides }
                return ServicePerformers(QueryCall(NoDoor, emptySet(), NO_STAGING, 1), CallDefaults(), decide)
                    .within(bundle)
                    .lacks(piece, piece.steps.first { it.kind == "decide" })
            }
            for (workflow in listOf(
                "decide_state",
                "decide_payment",
                "decide_line",
                "decide_blocks",
                "decide_notices",
            )) {
                lacks(workflow) shouldBe null
            }
            lacks("decide_by_switch") shouldBe
                "the recipe switch_block decides by a switch of its own, and only a rule set can be performed yet"
            lacks("decide_typed") shouldBe
                "the recipe release_comment_block asks an LLM, and no LLM gateway is set up"
            val typist = Typist(LlmGateway(LlmConfig.of("http://127.0.0.1:1", "k", "c")!!), 1, 1, 1)
            lacks("decide_typed", typist = typist) shouldBe null
            val templated = WorkflowBundles.compiledNow()
            templated.resolve(WorkflowBundles.manifest("release_comment_block")).let {
                it.writeText(it.readText().replace("\"class\": \"closed\"", "\"class\": \"templated\""))
            }
            lacks("decide_typed", bundle = WorkflowBundles.load(templated), typist = typist) shouldBe
                "the recipe release_comment_block asks an LLM for an answer of a form that is not known here"
            lacks("decide_given") shouldBe null

            fun given(
                name: String,
                from: String,
                to: String,
            ): Bundle {
                val dir = WorkflowBundles.compiledNow()
                dir.resolve(WorkflowBundles.manifest(name)).let {
                    val text = it.readText()
                    check(from in text) { "$from is not in the manifest of $name" }
                    it.writeText(text.replace(from, to))
                }
                return WorkflowBundles.load(dir)
            }
            val left = given("decide_given", "\"missing\": \"lines\"", "\"other\": \"lines\"")
            lacks("decide_given", bundle = left) shouldBe
                "the recipe missing_given decides over the set missing, and the step does not give it"
            for (source in listOf("request.order", "nobody")) {
                val single = given("decide_given", "\"missing\": \"lines\"", "\"missing\": \"$source\"")
                lacks("decide_given", bundle = single) shouldBe
                    "the recipe missing_given is given what the manifest does not declare as a set"
            }
            // The compiler lets an LLM be asked about a set. The commit is taken in, and the workflow alone refused.
            val typed =
                given(
                    "release_comment_block",
                    "\"llmCalls\": [",
                    """"given": [{"name": "remarks", "schema": "remarks", "columns": []}], "llmCalls": [""",
                )
            lacks("decide_typed", bundle = typed, typist = typist) shouldBe
                "the recipe release_comment_block asks an LLM about the rows of a set that it is given, " +
                "and no step can do that yet"
            lacks("decide_state", decides = false) shouldBe "nothing says where its verdicts go"
            val table = VerdictTable(NoDoor, { _, _ -> true }, emptySet(), 1)
            val older =
                WorkflowBundles.compiledNow().also { dir ->
                    dir.resolve(WorkflowBundles.manifest("still_blocked")).let {
                        it.writeText(it.readText().replace("\"name\": \"step\"", "\"name\": \"gone\""))
                    }
                }
            lacks("decide_state", bundle = WorkflowBundles.load(older), table = table) shouldBe
                "the recipe still_blocked has a verdict table without a place for each step's rows: " +
                "build it with a newer compiler"
            lacks("decide_state", bundle = WorkflowBundles.load(older)) shouldBe null
            val ofSet = WorkflowBundles.compiledNow()
            ofSet.resolve(WorkflowBundles.manifest("decide_state")).let {
                it.writeText(it.readText().replace("\"block_id\": \"request.block\"", "\"block_id\": \"request.gone\""))
            }
            lacks("decide_state", bundle = WorkflowBundles.load(ofSet)) shouldBe
                "it reads request.gone, which the manifest does not declare as a single value"
            val other = WorkflowBundles.compiledNow()
            other.resolve(WorkflowBundles.manifest("still_blocked")).let {
                val ruleSets = it.readText().substringAfter("\"decision\": {")
                it.writeText(it.readText().replace(ruleSets, ruleSets.replaceFirst("duckdb", "drools")))
            }
            lacks("decide_state", bundle = WorkflowBundles.load(other)) shouldBe
                "the recipe still_blocked decides by the engine drools, which is not there"
            val nowhere = WorkflowBundles.compiledNow()
            nowhere.resolve(WorkflowBundles.manifest("still_blocked")).let {
                it.writeText(it.readText().replace("\"candidates\": \"blocks\"", "\"candidates\": \"nowhere\""))
            }
            lacks("decide_state", bundle = WorkflowBundles.load(nowhere)) shouldBe
                "the recipe still_blocked does not say how its candidates are found in a way that can be performed"
        }

        "a call counts its sends itself, and a value step does not" {
            val queries = QueryCall(NoDoor, emptySet(), NO_STAGING, 1)
            val performers = ServicePerformers(queries, CallDefaults()).within(bundle)
            listOf("call", "let", "if").map(performers::counts) shouldBe listOf(true, false, false)
        }
    })

private val NO_STAGING by lazy { LocalStagingStore(Files.createTempDirectory("calls")) }

private object NoDoor : Door {
    override suspend fun read(read: DoorRead): ReadResult = error("not asked")
}
