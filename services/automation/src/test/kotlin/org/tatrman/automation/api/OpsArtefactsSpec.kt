// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

class OpsArtefactsSpec :
    StringSpec({
        "Metadata can parse the stable HTTP archive and it contains only the new ops entities" {
            val bytes = opsModel()
            val archive = opsArchive(bytes)
            opsArchive(bytes).contentEquals(archive) shouldBe true
            val root = tempdir(prefix = "ops-source-")
            TarArchiveInputStream(GZIPInputStream(ByteArrayInputStream(archive))).use { tar ->
                val file = root.resolve(tar.nextEntry!!.name)
                file.parentFile.mkdirs()
                val entryBytes = tar.readBytes()
                entryBytes.contentEquals(bytes) shouldBe true
                file.writeBytes(entryBytes)
                tar.nextEntry shouldBe null
            }
            val snapshot = FileBasedSource("ops", 100, LocalFsStorage("ops", root.toPath())).load()
            val result = ModelReconciler(ModelDescriptor(id = "ops", name = "ops")).reconcile(listOf(snapshot))
            result.errors.map { it.message } shouldBe emptyList()
            val entities = (result.model.schemas["er"] as ErSchema).entities.values
            entities.map { it.qname.name }.toSet() shouldBe setOf("run", "deployment")
            val run = entities.single { it.qname.name == "run" }
            run.attributes.map { it.qname.name.substringAfterLast('.') }.toSet() shouldBe
                setOf(
                    "id",
                    "recipe",
                    "program",
                    "deployment",
                    "kind",
                    "status",
                    "governance",
                    "dry_run",
                    "as_of",
                    "started_at",
                    "ended_at",
                    "engine_instance_id",
                    "business_key",
                    "engine_task_id",
                    "engine_deployment_id",
                    "asserted_person",
                    "person_verified",
                )
            val deployment = entities.single { it.qname.name == "deployment" }
            deployment.attributes.map { it.qname.name.substringAfterLast('.') }.toSet() shouldBe
                setOf("name", "program", "executor_target", "run_as", "enabled", "world")
        }

        "the published policy artefact resolves roles and omits the exemption when none are configured" {
            val restrictive =
                ConfigFactory
                    .parseString(
                        opsPolicies(emptySet(), false),
                    ).getConfigList("validate.policies")
            restrictive.map { it.getString("id") } shouldBe
                listOf(
                    "automation_ops_run",
                    "automation_ops_deployment",
                    "automation_ops_ledger",
                    "automation_ops_engine",
                    "automation_ops_queues",
                )
            restrictive.all { !it.hasPath("exempt-roles") } shouldBe true
            val restricted =
                ConfigFactory
                    .parseString(
                        opsPolicies(setOf("z", "a"), false),
                    ).getConfigList("validate.policies")
            restricted.all { it.getStringList("exempt-roles") == listOf("a", "z") } shouldBe true
        }

        "the estate's word stands in the rules on the service's own schemas, and nowhere unless it is given" {
            for (roles in listOf(emptySet(), setOf("a"))) {
                fun matches(onlyByName: Boolean) =
                    ConfigFactory
                        .parseString(opsPolicies(roles, onlyByName))
                        .getConfigList("validate.policies")
                        .map { it.getConfig("match") }
                matches(false).none { it.hasPathOrNull("only-by-name") } shouldBe true
                val (said, others) = matches(true).partition { it.hasPathOrNull("only-by-name") }
                said.map { it.getString("namespace") to it.root().getValue("only-by-name").unwrapped() } shouldBe
                    listOf("automation" to true, "engine" to true, "pgmq" to true)
                others.map { it.getString("type") } shouldBe listOf("exact", "exact")
            }
        }
    })
