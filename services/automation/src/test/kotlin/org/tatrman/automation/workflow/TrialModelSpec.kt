// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ChangePreviewProof
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.NamedFingerprint
import org.tatrman.automation.bundle.PreviewAccess
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.Typings
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.llm.StandInGateway
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.ttr.metadata.model.AutomationSchema
import java.nio.file.Files
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A trial sends live texts: to a model that the served bundle asks already, by a call that is approved. */
class TrialModelSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val chat = checkNotNull(Caller.of(realm.service("chat", listOf(ROLE))))
        val maya = realm.person("maya", listOf(ROLE))

        val all =
            WorkflowBundles.compiledNow().let { dir ->
                dir.resolve("model/worlds/hero.ttrm").let {
                    it.writeText(it.readText().trimEnd().removeSuffix("}") + WORLD + "\n}\n")
                }
                WorkflowBundles.load(dir).also { dir.toFile().deleteRecursively() }
            }

        /** With one recipe alone that asks an LLM. */
        val main =
            all.copy(
                pieces =
                    all.pieces.filterValues { piece ->
                        piece.name == RECIPE || piece.manifest.uses.none { it.kind == "llm_call" }
                    } - setOf("decide_wish", "change_inside"),
            )
        val served =
            main.pieces
                .getValue(RECIPE)
                .manifest.uses
                .single { it.kind == "llm_call" }

        /** This recipe with another call: of the name [call], with the [fingerprint], to the [model]. */
        fun LoadedPiece.asking(
            model: String,
            fingerprint: String,
            call: String = served.name,
            name: String = RECIPE,
        ): LoadedPiece {
            val piece = checkNotNull(recipe)
            val texts = piece.llmTexts.mapValues { it.value.copy(model = model) }
            val calls = piece.recipe.llmCalls.map { it.copy(llmCall = NamedFingerprint(call, fingerprint)) }
            val body = piece.body.copy(recipe = piece.recipe.copy(llmCalls = calls))
            val files = RecipePiece.files(body).associate { (file, _) -> file to piece.statement(file) }
            val uses =
                manifest.uses.map {
                    if (it.kind == "llm_call") it.copy(name = call, fingerprint = fingerprint) else it
                }
            return LoadedPiece(manifest.copy(name = name, uses = uses), bpmn, RecipePiece(body, files, texts))
        }

        fun Bundle.with(piece: LoadedPiece) = copy(pieces = pieces + (piece.name to piece))

        fun changed(
            model: String,
            of: Bundle = main,
        ) = of.with(main.pieces.getValue(RECIPE).asking(model, CHANGED))

        /** What is served without anything that asks an LLM. */
        val silent =
            main.copy(
                pieces =
                    main.pieces.filterValues { piece ->
                        piece.name !in setOf(RECIPE, "decide_typed", "release_blocked_order")
                    },
            )

        val staging = LocalStagingStore(Files.createTempDirectory("trial-model"))
        val door = PartsDoor()
        val gateway = StandInGateway()
        afterSpec { gateway.close() }
        val typist = Typist(gateway.client, 1, 1, 1)
        val performers =
            ServicePerformers(
                QueryCall(door, emptySet(), staging, 100),
                CallDefaults(),
                DecideStep(
                    Decisions(door, 1000, 1_000_000, Long.MAX_VALUE, typist = typist),
                    staging,
                    Duration.ofSeconds(20),
                ),
                typist = typist,
            )

        /** Everything is approved but the calls with one of the [unapproved] fingerprints. */
        fun admit(
            preview: Bundle,
            serving: Bundle = main,
            unapproved: Set<String> = setOf(CHANGED),
            of: String = """"recipe": "$RECIPE", "key": {}""",
            on: String = """"slot": "$SLOT", """,
        ): Admitted {
            fun approvals(read: Collection<String>?): ApprovalReader =
                object : ApprovalReader {
                    override fun approved(
                        kind: String,
                        obj: String,
                        fp: String,
                    ) = (read == null || obj in read) && (kind != "llm_call" || fp !in unapproved)

                    // As the ledger does: of what was not asked for nothing is known.
                    override fun snapshot(objects: Collection<String>) = approvals(objects)
                }
            val request =
                RunRequest.parse("""{$of, "requestId": "r", $on"dryRun": true}""")
            val client =
                ServedAdmission({ serving }, performers, approvals(null), verifier) { _, _ ->
                    PreviewAccess(preview.copy(id = PREVIEW, branch = SLOT), PROOF) {}
                }.client(chat)
            return client.admit(request, client.user(maya))
        }

        fun refused(
            preview: Bundle,
            serving: Bundle = main,
            unapproved: Set<String> = setOf(CHANGED),
            of: String = """"recipe": "$RECIPE", "key": {}""",
            on: String = """"slot": "$SLOT", """,
        ): List<String?> {
            val refused = shouldThrow<RequestRefused> { admit(preview, serving, unapproved, of, on) }
            // Nothing is read and nobody is asked before it.
            door.asked.shouldBeEmpty()
            gateway.asked.shouldBeEmpty()
            val detail = checkNotNull(refused.detail)
            return listOf(refused.code.code, refused.message) +
                listOf("kind", "name", "fingerprint").map { detail.getValue(it).jsonPrimitive.content }
        }

        fun notApproved(
            fingerprint: String = CHANGED,
            call: String = served.name,
        ) = listOf(
            "not_approved",
            "the llm_call $call asks a model that no approved call of the served bundle asks",
            "llm_call",
            call,
            fingerprint,
        )

        "another prompt to the model that is asked already needs no approval" {
            admit(changed(SMALL)).workflow.bundle shouldBe PREVIEW
        }

        "a call that is changed to another model needs its approval, and is named" {
            refused(changed(LARGE)) shouldBe notApproved()
        }

        "a call to another model that is approved is tried" {
            admit(changed(LARGE), unapproved = emptySet()).workflow.bundle shouldBe PREVIEW
        }

        "a model that is asked by a call without an approval is not one that may be asked" {
            refused(changed(SMALL), unapproved = setOf(CHANGED, served.fingerprint)) shouldBe notApproved()
        }

        "a call that the served bundle does not have needs its approval" {
            refused(changed(SMALL, of = silent), serving = silent) shouldBe notApproved()
        }

        "a call that the served bundle has and nothing there uses needs its approval" {
            refused(main, silent, setOf(served.fingerprint)) shouldBe notApproved(served.fingerprint)
            admit(main, silent).workflow.bundle shouldBe PREVIEW
        }

        "a new call may go to the model of the one that is served, and to no other" {
            fun new(model: String) = main.with(main.pieces.getValue(RECIPE).asking(model, CHANGED, call = "a_new_call"))
            admit(new(SMALL)).workflow.bundle shouldBe PREVIEW
            refused(new(LARGE)) shouldBe notApproved(call = "a_new_call")
        }

        "a call whose model nothing names needs its approval" {
            val piece = main.pieces.getValue(RECIPE).asking(SMALL, CHANGED)
            val unnamed = main.with(LoadedPiece(piece.manifest, piece.bpmn, piece.recipe!!.with(emptyMap())))
            refused(unnamed) shouldBe notApproved()
            admit(unnamed, unapproved = emptySet()).workflow.bundle shouldBe PREVIEW
        }

        "every call that a recipe makes needs its approval, on a preview and as it is served" {
            val compiled = main.pieces.getValue(RECIPE)
            val made = compiled.asking(LARGE, CHANGED)
            for (uses in listOf(compiled.manifest.uses, compiled.manifest.uses - served)) {
                val piece = main.with(LoadedPiece(compiled.manifest.copy(uses = uses), made.bpmn, made.recipe))
                withClue("it names ${uses.size}") {
                    refused(piece) shouldBe notApproved()
                    refused(piece, of = """"workflow": "decide_typed", "key": {"block": 1}""") shouldBe notApproved()
                    val onMain =
                        listOf(
                            "not_approved",
                            "the llm_call ${served.name} is not approved as it is served",
                            "llm_call",
                            served.name,
                            CHANGED,
                        )
                    refused(main, piece, on = "") shouldBe onMain
                    refused(main, piece, of = """"workflow": "decide_typed", "key": {"block": 1}""", on = "") shouldBe
                        onMain
                    // Nor is a model in use because such a call asks it.
                    val another = main.with(made.asking(LARGE, OTHER))
                    refused(another, piece, setOf(CHANGED, OTHER)) shouldBe notApproved(OTHER)
                }
            }
        }

        "a dry run of what is served asks for the approval of its call, as before" {
            admit(changed(LARGE), on = "").workflow.bundle shouldBe main.id
            refused(changed(LARGE), unapproved = setOf(served.fingerprint), on = "") shouldBe
                listOf(
                    "not_approved",
                    "the llm_call ${served.name} is not approved as it is served",
                    "llm_call",
                    served.name,
                    served.fingerprint,
                )
        }

        "a call may go to the model of another call that is served and approved" {
            val other = main.pieces.getValue(RECIPE).asking(LARGE, OTHER, call = "another_call", name = "another")
            val serving = main.with(other)
            admit(changed(LARGE, of = serving), serving).workflow.bundle shouldBe PREVIEW
            refused(changed(LARGE, of = serving), serving, setOf(CHANGED, OTHER)) shouldBe notApproved()
        }

        "a call as it is served needs its approval, also when an approved one asks the same model" {
            val other = main.pieces.getValue(RECIPE).asking(SMALL, OTHER, call = "another_call", name = "another")
            val serving = main.with(other)
            refused(serving, serving, setOf(served.fingerprint)) shouldBe
                listOf(
                    "not_approved",
                    "the llm_call ${served.name} is not approved as it is served",
                    "llm_call",
                    served.name,
                    served.fingerprint,
                )
        }

        "a model that only the preview asks elsewhere, in a call with an approval, does not count" {
            val other = main.pieces.getValue(RECIPE).asking(LARGE, OTHER, call = "another_call", name = "another")
            refused(changed(LARGE).with(other)) shouldBe notApproved()
        }

        "the call of a recipe that a workflow runs is asked for too" {
            refused(changed(LARGE), of = """"workflow": "decide_typed", "key": {"block": 1}""") shouldBe notApproved()
            admit(changed(SMALL), of = """"workflow": "decide_typed", "key": {"block": 1}""").workflow.bundle shouldBe
                PREVIEW
        }

        "the call of a workflow's own step is asked for as a recipe's is" {
            /** The workflow with its own call changed in the model, as the compiler would name it. */
            fun changed(change: (String) -> String): Bundle {
                val dir = WorkflowBundles.compiledNow()
                try {
                    dir.resolve("automation/llm_schemas.ttrm").let { file ->
                        val before = file.readText()
                        file.writeText(change(before).also { check(it != before) { "nothing is changed" } })
                    }
                    val bundle = WorkflowBundles.load(dir, compared = false)
                    val automation = bundle.model.schemas.getValue("automation") as AutomationSchema
                    val call = automation.llmCalls.single { it.qname.name == STEPS_CALL }
                    val fingerprint = checkNotNull(Typings.fingerprint(automation, call))
                    val piece = all.pieces.getValue(ASKS)
                    val uses =
                        piece.manifest.uses.map {
                            if (it.kind ==
                                "llm_call"
                            ) {
                                it.copy(fingerprint = fingerprint)
                            } else {
                                it
                            }
                        }
                    val own = LoadedPiece(piece.manifest.copy(uses = uses), piece.bpmn, null)
                    return bundle.copy(pieces = main.pieces + (ASKS to own), worlds = all.worlds)
                } finally {
                    dir.toFile().deleteRecursively()
                }
            }

            fun fingerprint(of: Bundle) =
                of.pieces
                    .getValue(ASKS)
                    .manifest.uses
                    .single { it.kind == "llm_call" }
                    .fingerprint
            val asks = """"workflow": "$ASKS", "key": {"block": 1}"""
            val prompt = changed { it.replace("Split this remark", "Cut this remark") }
            val serving = main.with(all.pieces.getValue(ASKS))
            admit(prompt, serving, setOf(fingerprint(prompt)), asks).workflow.bundle shouldBe PREVIEW
            val model =
                changed { text ->
                    val call = text.substringAfter("def llm_call $STEPS_CALL")
                    text.replace(call, call.replaceFirst(SMALL, LARGE))
                }
            refused(model, serving, setOf(fingerprint(model)), asks) shouldBe
                notApproved(fingerprint(model), STEPS_CALL)
            admit(model, serving, emptySet(), asks).workflow.bundle shouldBe PREVIEW
            val served = fingerprint(serving)
            refused(serving, serving, setOf(served), asks, "") shouldBe
                listOf(
                    "not_approved",
                    "the llm_call $STEPS_CALL is not approved as it is served",
                    "llm_call",
                    STEPS_CALL,
                    served,
                )
        }
    })

private const val RECIPE = "release_comment_block"

/** A workflow whose own step asks an LLM, and the call it makes. */
private const val ASKS = "ask_parts"
private const val STEPS_CALL = "remark_split"
private const val SMALL = "typing-small"
private const val LARGE = "typing-large"
private const val ROLE = "hartland-order-desk"
private const val SLOT = "model/maya/1"
private const val PREVIEW = "preview:model/maya/1@aaaaaaaaaaaa"
private val CHANGED = "sha256:" + "0".repeat(64)
private val OTHER = "sha256:" + "1".repeat(64)
private val PROOF =
    ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", "refs/heads/$SLOT", "a".repeat(40), 1)

private val WORLD =
    """
    def client chat { keycloak_client: "chat", delivery: poll, may_impersonate: true, user_roles: [role.order_desk] }
    def grant { who: role.order_desk, recipe: *, as: identity.automation_decider }
    def grant { who: role.order_desk, workflow: *, as: identity.automation_decider }
    def deployment try_comments { recipe: $RECIPE, run_as: identity.automation_decider }
    def deployment try_parts { workflow: ask_parts, run_as: identity.automation_decider }
    def deployment try_typed { workflow: decide_typed, run_as: identity.automation_decider }
    """
