// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/** Whoever adds an entity to the package gives it a rule in the offered policies, or this spec fails. */
class OpsPoliciesCoverSpec :
    StringSpec({
        /** The entities of the archive that the service hands out, by the names that a rule uses. */
        fun entities(archive: ByteArray): Set<String> {
            val root = tempdir(prefix = "ops-cover-")
            TarArchiveInputStream(GZIPInputStream(ByteArrayInputStream(archive))).use { tar ->
                generateSequence { tar.nextEntry }.forEach { entry ->
                    val file = root.resolve(entry.name)
                    file.parentFile.mkdirs()
                    file.writeBytes(tar.readBytes())
                }
            }
            val snapshot = FileBasedSource("ops", 100, LocalFsStorage("ops", root.toPath())).load()
            val result = ModelReconciler(ModelDescriptor(id = "ops", name = "ops")).reconcile(listOf(snapshot))
            result.errors.map { it.message } shouldBe emptyList()
            return (result.model.schemas["er"] as ErSchema)
                .entities.values
                .map { "er.entity.${it.qname.name}" }
                .toSet()
        }

        fun ruled(policies: String): Set<String> =
            ConfigFactory
                .parseString(policies)
                .getConfigList("validate.policies")
                .map { it.getConfig("match") }
                .filter { it.getString("type") == "exact" }
                .map { it.getString("qname") }
                .toSet()

        "every entity of the package has its own rule in the offered policies" {
            val entities = entities(opsArchive(opsFiles()))
            entities.shouldNotBeEmpty()
            entities - ruled(opsPolicies(setOf("ops"), onlyByName = false)) shouldBe emptySet()
        }

        "an entity without a rule is found" {
            val unruled = "def entity unruled { attributes: [def attribute id { type: text, isKey: true }] }"
            val files = opsFiles()
            val more = files.getValue(OPS_ENTITIES).decodeToString() + "\n$unruled\n"
            val found = entities(opsArchive(files + (OPS_ENTITIES to more.encodeToByteArray())))
            found - ruled(opsPolicies(setOf("ops"), onlyByName = false)) shouldBe setOf("er.entity.unruled")
        }
    })
