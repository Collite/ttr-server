// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ApprovalDependencies
import org.tatrman.automation.bundle.ApprovalFixture
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.ApprovalRecord
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleKind
import org.tatrman.automation.bundle.RecipeLoader
import org.tatrman.automation.bundle.Checkout
import org.tatrman.automation.bundle.Staleness
import org.tatrman.automation.bundle.completeWriterCatalogs
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.writer.Ddl
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import org.tatrman.ttr.metadata.model.RunAsRef as ModelRunAs

/**
 * S2.3 T1 — the approvals writes on a real ledger (D-60, D-13, D-89). No bypass: a fingerprint without an `approved`
 * row makes the deployment stale, and the `approvals` view in each world
 * schema of `automation_pg` shows them.
 */
class ApprovalsSpec :
    StringSpec({
        LedgerTestDb.ready()
        val ds = LedgerTestDb.db.getDataSource()
        val recipe = "release_order"
        val program = "release_on_placement"
        val deployment = "release_native_event"
        val now = Instant.parse("2026-11-12T09:00:00Z")
        val book = LedgerBundles()
        lateinit var bare: Bundle
        lateinit var golden: Bundle

        fun sql(text: String) =
            ds.connection.use { c ->
                c.autoCommit = true
                c.createStatement().use { it.execute(text) }
            }

        fun strings(query: String): List<String> =
            ds.connection.use { c ->
                c.createStatement().use { s ->
                    s.executeQuery(query).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                }
            }

        fun refresh(
            schema: String,
            door: String? = null,
        ) = Ddl(ds, { listOf(schema) }, door)
            .refresh(golden.copy(recipes = golden.recipes.filterKeys { it == recipe }))

        beforeSpec {
            val root = ApprovalFixture.copyTo(tempdir().toPath().resolve("approvals"))
            completeWriterCatalogs(root)
            val loaded =
                ApprovalDependencies.prepare(
                    RecipeLoader(AuthorMap(emptyMap())).load(
                        Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"),
                        BundleKind.SERVED,
                    ),
                )
            bare =
                loaded.copy(
                    deployments =
                        loaded.deployments +
                            (deployment to loaded.deployments.getValue(deployment).copy(runAs = ModelRunAs.Caller)),
                )
            val r = bare.recipes.getValue(recipe)
            val withTests = r.recipe.copy(tests = listOf("tests/hold_sales.yaml"))
            golden =
                bare.copy(
                    recipes =
                        bare.recipes +
                            (recipe to r.copy(recipe = withTests, manifest = r.manifest.copy(recipe = withTests))),
                )
            refresh("appr_fixture")
        }
        afterSpec {
            sql("DROP SCHEMA IF EXISTS appr_fixture CASCADE")
            sql("DROP SCHEMA IF EXISTS appr_door CASCADE")
            sql("DROP SCHEMA IF EXISTS appr_before CASCADE")
        }
        beforeEach { LedgerTestDb.reset() }

        fun approver(bundle: () -> Bundle) = Approver(bundle, book, { now })

        fun fps() =
            golden.recipes
                .getValue(recipe)
                .recipe.fingerprints

        "an LLM call is approved on its own fingerprint, and the one of another stays" {
            fun approve(fp: String) =
                book.approve(
                    ApprovalRecord(
                        UUID.randomUUID().toString(),
                        "llm_call",
                        "order_remark_type",
                        "llm_call",
                        ApprovalFps(fp = fp),
                        "po",
                        now.toString(),
                    ),
                )
            approve("sha256:a").created shouldBe true
            approve("sha256:a").created shouldBe false
            approve("sha256:b").created shouldBe true
            strings("SELECT fp || ' ' || status FROM automation.approvals ORDER BY fp") shouldContainExactly
                listOf("sha256:a approved", "sha256:b approved")
        }

        fun approveAll(
            except: String? = null,
            bundle: Bundle = golden,
        ) {
            val a = approver { bundle }
            val f =
                bundle.recipes
                    .getValue(recipe)
                    .recipe.fingerprints
            if (except != "recipe") a.approve("recipe", recipe, ApprovalFps(f.text, f.values), "recipe", "po")
            if (except != "values") a.approve("recipe", recipe, ApprovalFps(f.text, f.values), "values", "po")
            if (except != "program") {
                // No route writes this kind any more; the rows that are there still count.
                book.approve(
                    ApprovalRecord(
                        UUID.randomUUID().toString(),
                        "program",
                        program,
                        "program",
                        ApprovalFps(fp = bundle.programFps.getValue(program)),
                        "po",
                        now.toString(),
                        toolchain =
                            bundle.recipes
                                .getValue(recipe)
                                .manifest.toolchain,
                    ),
                )
            }
            if (except != "deployment") {
                a.approve(
                    "deployment",
                    deployment,
                    ApprovalFps(fp = bundle.deploymentFps.getValue(deployment)),
                    "deployment",
                    "po",
                )
            }
        }

        "no approved row for the text fp: the deployment is stale until it is there" {
            approveAll(except = "recipe")
            val stale = Staleness.of(golden, deployment, book)
            stale.stale shouldBe true
            stale.unapproved shouldContainExactly listOf("recipe $recipe")
            approver { golden }.approve("recipe", recipe, ApprovalFps(fps().text, fps().values), "recipe", "po")
            Staleness.of(golden, deployment, book).stale shouldBe false
        }

        "the same for values: no approved values row" {
            approveAll(except = "values")
            Staleness.of(golden, deployment, book).unapproved shouldContainExactly listOf("values $recipe")
        }

        "a recipe approval without tests/ is 409 golden-required and writes nothing; values needs no golden" {
            val f =
                bare.recipes
                    .getValue(recipe)
                    .recipe.fingerprints
            val e =
                shouldThrow<AutomationException> {
                    approver { bare }.approve("recipe", recipe, ApprovalFps(f.text, f.values), "recipe", "po")
                }
            e.code shouldBe ErrorCode.GOLDEN_REQUIRED
            e.code.status.value shouldBe 409
            strings("SELECT count(*) FROM automation.approvals") shouldBe listOf("0")
            approver { bare }.approve("recipe", recipe, ApprovalFps(f.text, f.values), "values", "po").created shouldBe
                true
            strings("SELECT kind || ':' || status FROM automation.approvals") shouldBe listOf("values:approved")
        }

        "a supplied fp that is not the served one is refused and writes nothing" {
            val e =
                shouldThrow<AutomationException> {
                    approver { golden }.approve(
                        "recipe",
                        recipe,
                        ApprovalFps("sha256:old", fps().values),
                        "recipe",
                        "po",
                    )
                }
            e.code shouldBe ErrorCode.RECIPE_STALE
            strings("SELECT count(*) FROM automation.approvals") shouldBe listOf("0")
        }

        "re-approving is idempotent; a new text supersedes the old row of that kind" {
            val first =
                approver { golden }.approve(
                    "recipe",
                    recipe,
                    ApprovalFps(fps().text, fps().values),
                    "recipe",
                    "po",
                )
            approver { golden }
                .approve("recipe", recipe, ApprovalFps(fps().text, fps().values), "recipe", "bora")
                .let {
                    it.created shouldBe false
                    it.id shouldBe first.id
                    it.approver shouldBe "po"
                }
            val r = golden.recipes.getValue(recipe)
            val moved = r.recipe.copy(fingerprints = r.recipe.fingerprints.copy(text = "sha256:moved"))
            val next = golden.copy(recipes = golden.recipes + (recipe to r.copy(recipe = moved)))
            approver { next }.approve("recipe", recipe, ApprovalFps("sha256:moved", fps().values), "recipe", "po")
            strings(
                "SELECT fp_text || ':' || status FROM automation.approvals ORDER BY fp_text = 'sha256:moved'",
            ) shouldContainExactly
                listOf("${fps().text}:approved", "sha256:moved:approved")
            book.approved("recipe", recipe, fps().text) shouldBe true
            book.approved("recipe", recipe, "sha256:moved") shouldBe true
        }

        "an approval records the toolchain the object was compiled with (D-185)" {
            val r = golden.recipes.getValue(recipe)
            val under = r.copy(manifest = r.manifest.copy(toolchain = "ttrp-0.22.3"))
            approveAll(bundle = golden.copy(recipes = golden.recipes + (recipe to under)))
            strings("SELECT DISTINCT toolchain FROM automation.approvals") shouldBe listOf("ttrp-0.22.3")
        }

        "the approvals view in automation_pg shows the row in the stdlib entity's shape" {
            approveAll()
            strings(
                "SELECT object_kind || '|' || object_name || '|' || kind || '|' || fp_text || '|' || " +
                    "approver || '|' || status || '|' || pg_typeof(at)::text FROM appr_fixture.approvals ORDER BY kind",
            ) shouldContainExactly
                listOf(
                    "deployment|$deployment|deployment|${golden.deploymentFps.getValue(deployment)}|po|approved|" +
                        "timestamp without time zone",
                    "program|$program|program|${golden.programFps.getValue(program)}|po|approved|" +
                        "timestamp without time zone",
                    "recipe|$recipe|recipe|${fps().text}|po|approved|timestamp without time zone",
                    "recipe|$recipe|values|${fps().text}|po|approved|timestamp without time zone",
                )
            strings("SELECT fp_values FROM appr_fixture.approvals WHERE kind = 'values'") shouldBe listOf(fps().values)
        }

        fun ledger() = strings("SELECT to_jsonb(a)::text FROM automation.approvals a ORDER BY id")

        fun writes(schema: String) =
            mapOf(
                "update" to "UPDATE $schema.approvals SET status = 'rejected'",
                "delete" to "DELETE FROM $schema.approvals",
                "insert" to
                    "INSERT INTO $schema.approvals " +
                    "(id, object_kind, object_name, fp_text, kind, approver, at, status) VALUES " +
                    "('${UUID.randomUUID()}', 'recipe', 'other', 'sha256:x', 'recipe', 'other', now(), 'approved')",
            )

        for (write in listOf("update", "delete", "insert")) {
            "the approvals view takes no $write" {
                approveAll()
                val before = ledger()
                before.size shouldBe 4

                val refused = shouldThrow<SQLException> { sql(writes("appr_fixture").getValue(write)) }

                refused.message!! shouldContain READ_ONLY
                ledger() shouldBe before
            }
        }

        "a door's own user reads the approvals view and does not write it" {
            LedgerTestDb.asSuperuser {
                it.execute(
                    "DO $$ BEGIN CREATE ROLE au_approvals_door; " +
                        "EXCEPTION WHEN duplicate_object THEN NULL; END $$",
                )
            }
            refresh("appr_door", door = "au_approvals_door")
            approveAll()
            val before = ledger()

            fun asDoor(text: String) =
                ds.connection.use { c ->
                    c.autoCommit = true
                    c.createStatement().use { s ->
                        s.execute("SET ROLE au_approvals_door")
                        try {
                            s.execute(text)
                            s.resultSet?.use { rs -> if (rs.next()) rs.getString(1) else null }
                        } finally {
                            s.execute("RESET ROLE")
                        }
                    }
                }

            asDoor("SELECT count(*) FROM appr_door.approvals") shouldBe "4"
            for ((write, text) in writes("appr_door")) {
                withClue(write) { shouldThrow<SQLException> { asDoor(text) }.sqlState shouldBe "42501" }
            }
            ledger() shouldBe before
        }

        "a refresh makes the view of an earlier version read-only, and a second refresh changes nothing" {
            sql("DROP SCHEMA IF EXISTS appr_before CASCADE")
            sql("CREATE SCHEMA appr_before")
            sql("CREATE VIEW appr_before.approvals AS ${Ddl.APPROVALS_VIEW}")
            val update = writes("appr_before").getValue("update")
            approveAll()
            val before = ledger()

            fun triggers() =
                strings(
                    "SELECT oid || ' ' || tgname FROM pg_trigger WHERE tgrelid = 'appr_before.approvals'::regclass",
                )

            refresh("appr_before")
            val first = triggers()
            first.size shouldBe 1
            refresh("appr_before")

            triggers() shouldBe first
            shouldThrow<SQLException> { sql(update) }.message!! shouldContain READ_ONLY
            ledger() shouldBe before
        }

        "an approval that the service writes is shown in the view, with the one of another fingerprint" {
            fun approve(fp: String) =
                book.approve(
                    ApprovalRecord(
                        UUID.randomUUID().toString(),
                        "llm_call",
                        "order_remark_type",
                        "llm_call",
                        ApprovalFps(fp = fp),
                        "po",
                        now.toString(),
                    ),
                )
            approve("sha256:a")
            approve("sha256:b")
            strings("SELECT fp_text || ' ' || status FROM appr_fixture.approvals ORDER BY 1") shouldContainExactly
                listOf("sha256:a approved", "sha256:b approved")
        }
    }) {
    private companion object {
        /** What the database says to a write through the view. */
        const val READ_ONLY = "the view approvals is read-only"
    }
}
