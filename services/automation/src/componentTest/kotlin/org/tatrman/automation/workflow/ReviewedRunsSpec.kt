// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.VerdictTable
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.writer.Ddl
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** From the `review` of a deployment to the items of its runs, over a real admission and real decisions. */
class ReviewedRunsSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val chat = checkNotNull(Caller.of(realm.service("chat", listOf(DESK))))
        val ds = LedgerTestDb.ready().getDataSource()

        fun sql(text: String) = ds.readCommitted { it.exec(text) }
        lateinit var dir: Path

        /** What the parameter of the deployments says. */
        fun rate(value: String) =
            dir.resolve("automation/share.ttrm").writeText(
                "package hartland.automation\nmodel automation\n\n" +
                    "def parameter share { type: decimal, value: $value }\n",
            )
        beforeEach {
            WorkflowRig.reset()
            sql("DROP SCHEMA IF EXISTS ${VerdictRuns.SCHEMA} CASCADE")
            dir = WorkflowBundles.compiledNow()
            dir.resolve("model/worlds/hero.ttrm").let {
                it.writeText(it.readText().trimEnd().removeSuffix("}") + WORLD + "\n}\n")
            }
            rate("1")
        }
        afterEach { dir.toFile().deleteRecursively() }
        afterSpec { sql("DROP SCHEMA IF EXISTS ${VerdictRuns.SCHEMA} CASCADE") }

        fun replica(
            door: Door,
            table: VerdictTable? = null,
        ): BundleReplica {
            val staging = LocalStagingStore(Files.createTempDirectory("reviewed-runs"))
            val decisions = Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE)
            val performers =
                ServicePerformers(
                    QueryCall(door, setOf("hero/erp"), staging, 5_000),
                    CallDefaults(),
                    DecideStep(decisions, staging, Duration.ofSeconds(60), table),
                    ProcedureCall(door, mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))),
                    1_000,
                    Long.MAX_VALUE,
                )
            val kept = { shipped: WorkflowConfig -> shipped.copy(protocolKept = Duration.ofDays(3)) }
            return BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers, configured = kept) { bundles ->
                ServedAdmission(
                    { bundles.served },
                    performers,
                    ApprovalReader { _, _, _ -> true },
                    verifier,
                    bundles::previewAt,
                )
            }
        }

        fun BundleReplica.ask(
            of: String,
            key: String,
            more: String = "",
        ): UUID = rig.runs.request(chat, """{$of, "requestId": "${UUID.randomUUID()}", "key": $key$more}""").id

        fun BundleReplica.end(run: UUID): JsonObject? = rig.runs.read(chat, RunRef.ByRun("$run")).result

        fun BundleReplica.ended(run: UUID): JsonObject =
            await("run $run is sealed", Duration.ofSeconds(60)) { end(run) }

        /** `step route rate` per item of [run]. */
        fun BundleReplica.items(run: UUID): List<String> =
            rig.rows(
                "SELECT concat_ws(' ', step_path, route, rate) FROM automation.review_items WHERE run_id = ? " +
                    "ORDER BY step_path, candidate_hash",
                run,
            ) { it.getString(1) }

        fun BundleReplica.review(run: UUID): String? =
            rig.rows("SELECT review::text FROM automation.runs WHERE id = ?", run) { it.getString(1) }.single()

        "with the verdicts in the model's own table the draw finds them, and the item is one of the review's list" {
            val blocks = listOf(listOf(1L, 10L, "active", null), listOf(2L, 20L, "active", true))
            val parts = PartsDoor(STOCK_BLOCKS to blocks, MISSING to listOf(listOf(1L, 7L, 3L), listOf(2L, 8L, 1L)))
            lateinit var serving: BundleReplica
            val door = VerdictRuns(parts) { checkNotNull(serving.bundles.served) }
            replica(door, VerdictTable(door, ds, VerdictRuns.ROUTES, 5_000)).use { r ->
                serving = r
                Ddl(ds, { listOf(VerdictRuns.SCHEMA) }).refresh(r.refresh())
                r.rig.engine.start()
                val run = r.ask(""""workflow": "decide_blocks"""", """{"order": 10}""")
                val result = r.ended(run)
                withClue("$result") { result.text("status") shouldBe "done" }
                r.review(run) shouldBe """{"release": "1"}"""
                // The values are in the model's table, so nothing but the ledger's own rows can be drawn from.
                r.rig
                    .rows("SELECT count(*), count(\"values\") FROM automation.verdict_rows") {
                        it.getInt(1) to it.getInt(2)
                    }.single() shouldBe (2 to 0)
                // The customer of the first block has agreed to nothing, so a person has it anyway.
                r.items(run) shouldContainExactly listOf("verdicts release 1.0000")

                val reviews = Reviews(r.rig.db)
                val open = Reviews.Filter(Reviews.State.OPEN, workflow = "decide_blocks", route = "release")
                val item =
                    reviews
                        .page(open, null, 50)
                        .getValue("items")
                        .jsonArray
                        .single()
                        .jsonObject
                item.getValue("candidate") shouldBe json("""{"block_id": 2}""")
                item.text("because") shouldBe "the customer agreed to a substitute"
                val rita = Reviews.Reviewer("rita", TestRealm.ISSUER, "sub-rita")
                val id = UUID.fromString(item.text("itemId"))
                reviews.judge(id, Reviews.Verdict.CONFIRMED, null, rita).text("verdict") shouldBe "confirmed"
                withClue("nothing of the run changes") { r.end(run) shouldBe result }
            }
        }

        fun parts() =
            PartsDoor(
                BLOCKS to listOf(listOf(1L, 3L, "active"), listOf(2L, 3L, "removed")),
                LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                LIMITS to listOf(listOf(1L, 6L, 9L)),
            )

        fun served(
            start: Boolean = true,
            block: (BundleReplica) -> Unit,
        ) = replica(RoundsDoor(parts()) { listOf(listOf(1L, "stock"), listOf(2L, "stock")) }).use {
            it.refresh()
            val rig = it.rig
            // Without a start a run is admitted, and no step of it is entered.
            if (start) rig.engine.start() else rig.workflows.all().forEach(rig.engine::deploy)
            block(it)
        }

        "each decision of the run is drawn, in every round and in the workflows that it runs, a refused one never" {
            served { r ->
                val run = r.ask(""""workflow": "judge_each"""", """{"order": 3}""")
                r.ended(run).text("status") shouldBe "partial"
                r.review(run) shouldBe """{"short": "1", "active": "1"}"""
                r.items(run) shouldContainExactly
                    listOf(
                        "per_block[0]/lines/seen/verdicts short 1.0000",
                        "per_block[0]/verdict active 1.0000",
                        "per_block[1]/lines/seen/verdicts short 1.0000",
                    )
            }
        }

        "a recipe that is asked for by itself is reviewed by its own deployment" {
            served { r ->
                val run = r.ask(""""recipe": "still_blocked"""", """{"block_id": 1}""")
                r.ended(run).text("status") shouldBe "done"
                r.items(run) shouldContainExactly listOf("decide active 1.0000")
                withClue("days, as the service keeps the run's protocol") {
                    r.rig.rows(
                        "SELECT extract(epoch FROM i.kept_until - r.sealed_at)::bigint / 86400 " +
                            "FROM automation.review_items i JOIN automation.runs r ON r.id = i.run_id",
                    ) { it.getInt(1) } shouldBe listOf(3)
                }
            }
        }

        "a dry run is not reviewed, whether the request says so or the deployment" {
            served { r ->
                val asked = r.ask(""""recipe": "still_blocked"""", """{"block_id": 1}""", """, "dryRun": true""")
                val declared = r.ask(""""workflow": "decide_state"""", """{"block": 1}""")
                for (run in listOf(asked, declared)) {
                    val result = r.ended(run)
                    result.text("dryRun") shouldBe "true"
                    result.text("status") shouldBe "done"
                    r.items(run).shouldBeEmpty()
                }
            }
        }

        "a route that no decision of the run took gives no item, and without a review the run has no rates" {
            served { r ->
                val run = r.ask(""""workflow": "decide_twice"""", """{"block": 1}""")
                r.ended(run).text("status") shouldBe "done"
                r.review(run) shouldBe """{"hand_over": "1"}"""
                r.items(run).shouldBeEmpty()
                val bare = r.ask(""""workflow": "decide_lines"""", """{"order": 3}""")
                r.ended(bare).text("status") shouldBe "partial"
                r.review(bare) shouldBe null
                r.items(bare).shouldBeEmpty()
            }
        }

        "the rate is the one of the admission, also when another one is served at the end of the run" {
            // No step is entered before the second commit is served.
            served(start = false) { r ->
                val key = """{"block_id": 1}"""
                val before = r.ask(""""recipe": "still_blocked"""", key)
                rate("0")
                r.commit = "f".repeat(40)
                r.refresh()
                val after = r.ask(""""recipe": "still_blocked"""", key)
                r.rig.engine.start()
                for (run in listOf(before, after)) r.ended(run).text("status") shouldBe "done"
                r.review(before) shouldBe """{"active": "1"}"""
                r.items(before) shouldContainExactly listOf("decide active 1.0000")
                r.review(after) shouldBe """{"active": "0"}"""
                r.items(after).shouldBeEmpty()
            }
        }

        "the rate is kept as a plain number, however the model writes it" {
            rate("5e-1")
            served(start = false) { r ->
                r.review(r.ask(""""recipe": "still_blocked"""", """{"block_id": 1}""")) shouldBe """{"active": "0.5"}"""
            }
        }
    })

private const val DESK = "hartland-order-desk"
private val STOCK_BLOCKS = listOf("block_id", "order_number", "state", "substitute_agreed")
private val MISSING = listOf("block_id", "line_id", "short_quantity")
private val BLOCKS = listOf("block_id", "order_number", "state")
private val LINES = listOf("line_id", "quantity", "item")
private val LIMITS = listOf("line_id", "low", "high")

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private val WORLD =
    """
    def client chat { keycloak_client: "chat", delivery: poll, may_impersonate: false }
    def grant { who: role.order_desk, recipe: *, as: caller }
    def grant { who: role.order_desk, workflow: *, as: caller }
    def deployment blocks { workflow: decide_blocks, run_as: caller, review: { release: share } }
    def deployment each { workflow: judge_each, run_as: caller, review: { active: share, short: share } }
    def deployment state { recipe: still_blocked, run_as: caller, review: { active: share } }
    def deployment dry { workflow: decide_state, run_as: caller, dry_run: true, review: { active: share } }
    def deployment twice { workflow: decide_twice, run_as: caller, review: { hand_over: share } }
    def deployment lines { workflow: decide_lines, run_as: caller }
    """
