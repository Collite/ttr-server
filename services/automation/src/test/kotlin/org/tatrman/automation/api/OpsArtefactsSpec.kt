// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.query.MetadataQuery
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.RegistrySnapshot
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.io.ByteArrayInputStream
import java.time.Instant.EPOCH
import java.util.zip.GZIPInputStream

class OpsArtefactsSpec :
    StringSpec({
        "Metadata can parse the stable HTTP archive, and finds each entity, its table and the operator's lists" {
            val files = opsFiles()
            val archive = opsArchive(files)
            opsArchive(files).contentEquals(archive) shouldBe true
            val root = tempdir(prefix = "ops-source-")
            val read = mutableMapOf<String, ByteArray>()
            TarArchiveInputStream(GZIPInputStream(ByteArrayInputStream(archive))).use { tar ->
                generateSequence { tar.nextEntry }.forEach { entry ->
                    val file = root.resolve(entry.name)
                    file.parentFile.mkdirs()
                    val bytes = tar.readBytes()
                    read[file.name] = bytes
                    file.writeBytes(bytes)
                }
            }
            read.mapValues { it.value.decodeToString() } shouldBe files.mapValues { it.value.decodeToString() }

            val snapshot = FileBasedSource("ops", 100, LocalFsStorage("ops", root.toPath())).load()
            val result = ModelReconciler(ModelDescriptor(id = "ops", name = "ops")).reconcile(listOf(snapshot))
            result.errors.map { it.message } shouldBe emptyList()
            val graph = ModelGraph.build(result.model)
            val model = MetadataQuery(RegistrySnapshot(result.model, graph, EPOCH, emptyList()))
            val tables =
                mapOf(
                    "run" to "ops_runs",
                    "step" to "ops_steps",
                    "effect" to "ops_effects",
                    "decision" to "ops_decisions",
                    "review_item" to "ops_review_items",
                    "callback" to "ops_callbacks",
                    "admission_refusal" to "ops_admission_refusals",
                )
            val entities = (result.model.schemas["er"] as ErSchema).entities.values
            // The service has no table of the deployments.
            entities.map { it.qname.name }.toSet() shouldBe tables.keys + "deployment"
            for (entity in entities.filter { it.qname.name != "deployment" }) {
                val table = "db.automation.${tables[entity.qname.name]}"
                for (name in listOf(entity.qname) + entity.attributes.map { it.qname }) {
                    val found = model.erToDb(name)
                    withClue(name.dotted()) {
                        found.missing shouldBe null
                        found.dbQname?.dotted().orEmpty() shouldStartWith table
                    }
                }
            }
            Regex("def query (\\w+)")
                .findAll(files.getValue("automation-ops-tables.ttrm").decodeToString())
                .map { it.groupValues[1] }
                .toSet() shouldBe
                setOf(
                    "writes_not_confirmed",
                    "runs_failed",
                    "runs_partial",
                    "approvals_needed",
                    "callbacks_undelivered",
                    "runs_unsealed_old",
                    "runs_by_origin",
                    "runs_by_key",
                    "counts_by_route_and_effect",
                    "admission_refused",
                    "review_open",
                    "review_done",
                )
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
                    "automation_ops_step",
                    "automation_ops_effect",
                    "automation_ops_decision",
                    "automation_ops_review_item",
                    "automation_ops_callback",
                    "automation_ops_admission_refusal",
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
                others.map { it.getString("type") } shouldBe List(8) { "exact" }
            }
        }
    })
