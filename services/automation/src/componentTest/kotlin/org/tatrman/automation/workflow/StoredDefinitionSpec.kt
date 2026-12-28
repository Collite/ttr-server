// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.BundleInvalidException
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.WorkflowConfig
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** The engine asks for every definition it reads, a stored one too, what the loader asks for a workflow's file. */
class StoredDefinitionSpec :
    StringSpec({
        val calls = CopyOnWriteArrayList<String>()
        beforeEach {
            calls.clear()
            WorkflowRig.reset()
        }
        val step =
            read {
                calls += it.path
                StepAnswer.Done()
            }
        val served = StandIns(linkedMapOf("a" to step, "b" to step))
        val key = served.workflow.processKey

        /** The served file in another form, and in the compiler's form with a key that is not its own. */
        val others =
            mapOf(
                "$key.bpmn, line 4: " to served.workflow.bpmn.replace("\"P30D\"", "\"P31D\""),
                "the key of $key.bpmn does not belong" to
                    served.workflow.bpmn.replace(
                        "sourceRef=\"b__gate\" targetRef=\"ttr_end\"/>",
                        "sourceRef=\"b__gate\" targetRef=\"b__failed\"/>",
                    ),
            )

        /** The definition that is stored gets [file]. */
        fun WorkflowRig.store(file: String) =
            execute(
                "UPDATE engine.act_ge_bytearray SET bytes_ = ? WHERE name_ = ?",
                file.toByteArray(),
                "$key.bpmn",
            ) shouldBe 1

        /** A second version of the definition, with [file], as another replica stores it. */
        fun WorkflowRig.storeNext(file: String) {
            fun copied(
                table: String,
                changes: String,
                vararg args: Any?,
            ) = execute(
                "INSERT INTO engine.$table SELECT (jsonb_populate_record(t, jsonb_build_object($changes))).* FROM engine.$table t",
                *args,
            )
            copied("act_re_deployment", "'id_', 'next', 'deploy_time_', deploy_time_ + interval '1 second'")
            copied("act_ge_bytearray", "'id_', 'next', 'deployment_id_', 'next'")
            copied("act_re_procdef", "'id_', key_ || ':2:next', 'deployment_id_', 'next', 'version_', 2")
            execute("UPDATE engine.act_ge_bytearray SET bytes_ = ? WHERE id_ = 'next'", file.toByteArray()) shouldBe 1
        }

        fun WorkflowRig.refuses(
            id: String,
            finding: String,
        ) {
            val e = shouldThrowAny { request(id) }
            generateSequence(e) { it.cause }.joinToString { "${it.message}" } shouldContain finding
            rows("SELECT 1 FROM automation.runs") { it.getInt(1) }.shouldBeEmpty()
        }

        fun WorkflowRig.versions() = rows("SELECT version_ FROM engine.act_re_procdef ORDER BY 1") { it.getInt(1) }

        for ((finding, file) in others) {
            "no run is started with a stored definition that is refused: $finding" {
                WorkflowRig(served).use { it.engine.deploy(served.workflow) }
                WorkflowRig(served).use {
                    it.store(file)
                    it.refuses("r", finding)
                }
            }

            "a run that waits does not go on with it, and the next one gets the served file: $finding" {
                val waiting =
                    WorkflowRig(served).use {
                        it.engine.deploy(served.workflow)
                        it.request("waiting")
                    }
                WorkflowRig(served, WorkflowConfig("replica-1")).use {
                    it.store(file)
                    it.engine.start()
                    it.versions() shouldContainExactly listOf(1, 2)
                    it.sealed(it.request("next")).text("status") shouldBe "done"
                    Thread.sleep(3000)
                    calls shouldContainExactly listOf("a", "b")
                    // Its deadline does not end it either.
                    it.due(waiting)
                    Thread.sleep(3000)
                    it.result(waiting) shouldBe null
                    // With the file that belongs to its key it can go on, here to the end of its time.
                    it.execute(
                        "UPDATE engine.act_ge_bytearray SET bytes_ = ? WHERE name_ = ?",
                        served.workflow.bpmn.toByteArray(),
                        "$key.bpmn",
                    )
                    val ended = it.sealed(waiting, Duration.ofSeconds(60))
                    ended.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                }
            }

            "a file that another replica deployed is not used, until the served one is deployed again: $finding" {
                WorkflowRig(served).use {
                    it.engine.start()
                    it.storeNext(file)
                    it.versions() shouldContainExactly listOf(1, 2)
                    it.refuses("r", "the key $key is held with other content")
                    it.engine.deploy(served.workflow)
                    it.sealed(it.request("again")).text("status") shouldBe "done"
                }
            }

            "such a file is not deployed: $finding" {
                WorkflowRig(served).use {
                    val other = served.workflow.copy(bpmn = file)
                    shouldThrow<BundleInvalidException> { it.engine.deploy(other) }.diagnostics.single() shouldContain
                        finding
                    it.versions().shouldBeEmpty()
                }
            }
        }

        "every workflow of the bundles is deployed" {
            WorkflowRig(served).use { rig ->
                listOf(WorkflowBundles.compiled(), WorkflowBundles.compiledNow(), WorkflowBundles.copy())
                    .flatMap { WorkflowBundles.load(it).workflows() }
                    .forEach(rig.engine::deploy)
            }
        }
    })
