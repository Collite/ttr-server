// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.identity.CallerVerifier
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.BundleSource
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.HeldFiles
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.bundle.WorkflowBundles.rewrite
import org.tatrman.automation.bundle.WorkflowBundles.withNextAnswer
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.ledger.LedgerBundles
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Workflows from bundles, on the ledger and the engine: the loader, the shared slot and the performers' seam. */
class ServedWorkflowsSpec :
    StringSpec({
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.copy()
        }
        afterEach { dir.toFile().deleteRecursively() }

        "a workflow runs to its end from the file and the steps of its bundle, on the replica that did not refresh" {
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }).use { a ->
                BundleReplica("r1").use { b ->
                    a.refresh()
                    b.bundles.follow()
                    b.bundles.served?.id shouldBe a.bundles.served?.id
                    // Only its job executor works; the other replica takes the request.
                    b.rig.engine.start()
                    val run = a.rig.request("one", workflow = "release_order")
                    b.rig.sealed(run).text("status") shouldBe "done"
                    b.steps(run) shouldContainExactly
                        listOf(
                            "read_type r1 call read_order",
                            "release r1 call release_order",
                            "read_tail r1 call read_order",
                        )
                    b.pinned(run) shouldBe a.bundles.served?.id
                }
            }
        }

        "two replicas that load one bundle at once give the engine each file once, under its process key" {
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }).use { a ->
                a.refresh()
                a.rig.execute("DELETE FROM engine.act_ge_bytearray")
                a.rig.execute("DELETE FROM engine.act_re_procdef")
                a.rig.execute("DELETE FROM engine.act_re_deployment")
                BundleReplica("r1").use { b ->
                    BundleReplica("r2").use { c ->
                        val go = CountDownLatch(1)
                        val both =
                            listOf(b, c).map {
                                thread {
                                    go.await()
                                    it.bundles.follow()
                                }
                            }
                        go.countDown()
                        both.forEach { it.join() }
                        listOf(b, c).map { it.bundles.refreshFailed } shouldBe listOf(false, false)
                        val keys =
                            listOf(
                                WorkflowBundles.FORMAT_ANSWER,
                                WorkflowBundles.RELEASE_ALL,
                                WorkflowBundles.RELEASE_ORDER,
                                WorkflowBundles.ROUTE_ORDER,
                                WorkflowBundles.SETTLE_ORDER,
                            )
                        b.rig.rows(
                            "SELECT name_ FROM engine.act_re_deployment ORDER BY name_",
                        ) { it.getString(1) } shouldBe
                            keys.sorted()
                        b.rig.rows("SELECT key_, version_ FROM engine.act_re_procdef ORDER BY key_") {
                            it.getString(1) to it.getInt(2)
                        } shouldContainExactlyInAnyOrder
                            (keys + "${WorkflowBundles.RELEASE_ALL}__per_order").map { it to 1 }
                    }
                }
            }
        }

        "of two versions of a workflow each run calls the one of the bundle it is pinned to" {
            val gate = CountDownLatch(1)
            val held = BundleReplica.answering { if (it.path == "read_type") gate.await() }
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, held).use { a ->
                a.refresh()
                a.rig.engine.start()
                val first = a.rig.request("first", workflow = "settle_order")
                dir.withNextAnswer()
                a.commit = "f".repeat(40)
                a.refresh()
                val second = a.rig.request("second", workflow = "settle_order")
                gate.countDown()
                a.rig.sealed(first).text("status") shouldBe "done"
                a.rig.sealed(second).text("status") shouldBe "done"
                a.steps(first).map { it.substringBefore(' ') } shouldContainExactly
                    listOf("read_type", "answer", "answer/read_a")
                a.steps(second).map { it.substringBefore(' ') } shouldContainExactly
                    listOf("read_type", "answer", "answer/read_a", "answer/read_b")
                a.pinned(second) shouldBe a.bundles.served?.id
            }
        }

        "a file the engine refuses refuses the commit, and what is served stays" {
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }).use { a ->
                a.refresh()
                val served = a.bundles.served
                dir.rewrite("route_order") { it.replaceFirst("targetRef=\"if_1\"", "targetRef=\"if_1__gate_in\"") }
                a.commit = "f".repeat(40)
                val e = shouldThrow<AutomationException> { a.refresh() }
                e.code shouldBe ErrorCode.BUNDLE_INVALID
                e.detail
                    ?.jsonObject
                    ?.get("diagnostics")
                    .toString() shouldContain
                    "bundle route_order: the engine refuses its BPMN"
                a.bundles.served shouldBe served
                a.bundles.refreshFailed shouldBe true
            }
        }

        "the files of a bundle go a day after it was last served, and not while a run is pinned to it" {
            val gate = CountDownLatch(1)
            val held = BundleReplica.answering { gate.await() }
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, held).use { a ->
                fun next(commit: Char): String {
                    a.commit = "$commit".repeat(40)
                    return a.refresh().id
                }

                fun stored() =
                    a.rig.rows("SELECT DISTINCT bundle_id FROM automation.bundle_files") { it.getString(1) }.toSet()
                val book = LedgerBundles()
                val dayAgo = { Instant.now().minus(Duration.ofDays(1)) }
                val later = { Instant.now().plusSeconds(60) }

                val pinned = next('1')
                a.rig.engine.start()
                val run = a.rig.request("pinned", workflow = "release_order")
                val ofRecipe = next('2')
                a.rig.execute(
                    "INSERT INTO automation.runs (id, recipe, status, bundle) VALUES (?, 'old', 'open', ?)",
                    UUID.randomUUID(),
                    ofRecipe,
                )
                val unused = next('3')
                // Served for three days, until now.
                a.rig.execute(
                    "UPDATE automation.bundles SET loaded_at = now() - interval '3 days', " +
                        "last_used_at = now() - interval '3 days' WHERE id = ?",
                    unused,
                )
                val served = next('4')

                book.deleteUnusedFiles(dayAgo()) shouldBe emptyList()
                book.deleteUnusedFiles(later()) shouldBe listOf(unused)
                stored() shouldBe setOf(pinned, ofRecipe, served)

                gate.countDown()
                a.rig.sealed(run).text("status") shouldBe "done"
                a.rig.execute(
                    "UPDATE automation.runs SET status = 'closed', ended_at = now() WHERE bundle = ?",
                    ofRecipe,
                )
                book.deleteUnusedFiles(later()).toSet() shouldBe setOf(pinned, ofRecipe)
                stored() shouldBe setOf(served)
                a.pinned(run) shouldBe pinned
            }
        }

        "a step that nothing performs fails its run and says so" {
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, NotBuilt).use { b ->
                b.refresh()
                b.rig.engine.start()
                val result = b.rig.sealed(b.rig.request("one", workflow = "release_order"))
                result.text("status") shouldBe "failed"
                result.getValue("failure").jsonObject.text("step") shouldBe "read_type"
                b.rig.rows("SELECT error FROM automation.effects") { it.getString(1) } shouldBe
                    listOf("a step of the kind call cannot be performed yet")
            }
        }
    })

/** A replica that serves bundles: the registry over the ledger, and the engine with the bundles' workflows. */
class BundleReplica(
    val name: String,
    source: BundleSource = BundleSource { error("$name reads no git") },
    performers: Performers = answering(),
    /** The Changes there are; without them this replica has no previews. */
    changes: Changes? = null,
    callers: CallerVerifier = NO_REALM,
    smallBytes: Long = WorkflowConfig(name).smallBytes,
    /** False to serve a commit that is not taken in, as one that was stored before. */
    compared: Boolean = true,
    configured: (WorkflowConfig) -> WorkflowConfig = { it },
    /** Who carries out the runs of a check. */
    checking: Performers = NotBuilt,
    admissionOf: (Bundles) -> Admission = { EveryClient(ServedWorkflows(it, performers)) },
) : AutoCloseable {
    /** The commit the next refresh finds. */
    var commit = "0".repeat(40)

    // The registry gives the engine its workflows, and the engine asks the registry for the steps.
    private lateinit var engine: WorkflowEngine
    val bundles =
        Bundles(
            "master",
            PreviewsConfig(if (changes == null) emptyList() else listOf("model/*"), 24),
            { branch -> source.checkout(branch).copy(commit = commit) },
            WorkflowBundles.loader(
                held = listOf(LedgerBundles(), HeldFiles { _, key -> engine.held(key) }),
                compared = compared,
            ),
            LedgerBundles(),
            deploy = { bundle -> bundle.workflows().forEach(engine::deploy) },
            previewAuthority = changes,
            previewSource = changes,
            refreshRoles = setOf(Changes.REFRESHER),
        )
    val rig =
        WorkflowRig(
            ServedWorkflows(bundles, performers, checking),
            configured(WorkflowConfig(name, smallBytes = smallBytes)),
            admission = admissionOf(bundles),
            callers = callers,
        ).also { engine = it.engine }

    fun refresh() = runBlocking { bundles.refresh() }.bundle

    /** `path replica kind operation` per journal row, in the order of the steps. */
    fun steps(run: UUID): List<String> =
        rig.rows(
            "SELECT concat_ws(' ', step_path, replica, kind, coalesce(operation, '-')) FROM automation.effects " +
                "WHERE run_id = ? ORDER BY started_at",
            run,
        ) { it.getString(1) }

    fun pinned(run: UUID): String? =
        rig.rows("SELECT bundle_id FROM automation.runs WHERE id = ?", run) { it.getString(1) }.single()

    override fun close() = rig.close()

    companion object {
        /** Stand-ins for the performers: every step answers at once, after [before], with values of the types it declares. */
        fun answering(before: (StepCall) -> Unit = {}) =
            object : Performers {
                override fun of(kind: String) =
                    Performer { _, step, call ->
                        before(call)
                        StepAnswer.Done(declared(step))
                    }

                override fun lacks(
                    piece: LoadedPiece,
                    step: WorkflowStep,
                ): String? = null
            }

        private fun declared(step: WorkflowStep): JsonObject? {
            val out = step.out ?: return null
            if (step.kind == WorkflowStep.LET) return JsonObject(mapOf(step.name!! to sample(out)))
            val fields = (out["schema"] ?: out).jsonObject["properties"]?.jsonObject.orEmpty()
            return JsonObject(fields.mapValues { sample(it.value.jsonObject) })
        }

        private fun sample(schema: JsonObject): JsonElement =
            if ("string" in schema.getValue("type").toString()) JsonPrimitive("a") else JsonPrimitive(1)
    }
}
