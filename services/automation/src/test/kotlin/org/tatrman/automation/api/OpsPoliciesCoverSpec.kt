// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.model.schemaCodeToToken
import org.tatrman.ttr.metadata.query.MetadataQuery
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.RegistrySnapshot
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.io.ByteArrayInputStream
import java.time.Instant.EPOCH
import java.util.zip.GZIPInputStream

/**
 * Whoever adds an entity to the package gives it a rule in the offered policies and puts its view into the schema
 * `automation`, or this spec fails. An estate keeps the policies of an earlier version until it loads them again: they
 * do not name the new entity, and what closes it there is their rule on that schema. A stored query has only that rule.
 */
class OpsPoliciesCoverSpec :
    StringSpec({
        /** What a rule can hold on to: the schemas of the tables behind each entity, and behind each stored query. */
        class Read(
            val entities: Map<String, Set<String>>,
            val queries: Map<String, Set<String>>,
        )

        /** Of whatever stands after a FROM or a JOIN, and of each table that is written in full; "" for a bare name. */
        fun schemas(sql: String): Set<String> {
            val named = Regex("""(?i)\b(?:FROM|JOIN)\s+([^\s(),]+)""").findAll(sql).map { it.groupValues[1] }
            val inFull = Regex("""\bdb\.\w+\.\w+""").findAll(sql).map { it.value }
            return (named + inFull).map { it.substringBeforeLast('.', "") }.toSet()
        }

        /** The package as an estate reads it from the archive that the service hands out. */
        fun read(files: Map<String, ByteArray>): Read {
            val root = tempdir(prefix = "ops-cover-")
            TarArchiveInputStream(GZIPInputStream(ByteArrayInputStream(opsArchive(files)))).use { tar ->
                generateSequence { tar.nextEntry }.forEach { entry ->
                    val file = root.resolve(entry.name)
                    file.parentFile.mkdirs()
                    file.writeBytes(tar.readBytes())
                }
            }
            val snapshot = FileBasedSource("ops", 100, LocalFsStorage("ops", root.toPath())).load()
            val result = ModelReconciler(ModelDescriptor(id = "ops", name = "ops")).reconcile(listOf(snapshot))
            result.errors.map { it.message } shouldBe emptyList()
            val graph = ModelGraph.build(result.model)
            val model = MetadataQuery(RegistrySnapshot(result.model, graph, EPOCH, emptyList()))
            return Read(
                (result.model.schemas["er"] as ErSchema).entities.values.associate { entity ->
                    val names = listOf(entity.qname) + entity.attributes.map { it.qname }
                    "er.entity.${entity.qname.name}" to
                        names
                            .mapNotNull { model.erToDb(it).dbQname }
                            .map { "${schemaCodeToToken(it.schemaCode)}.${it.namespace}" }
                            .toSet()
                },
                result.model.queries.values
                    .associate { it.qname.name to schemas(it.sourceText) },
            )
        }

        fun ruled(policies: String): Set<String> =
            ConfigFactory
                .parseString(policies)
                .getConfigList("validate.policies")
                .map { it.getConfig("match") }
                .filter { it.getString("type") == "exact" }
                .map { it.getString("qname") }
                .toSet()

        val offered = ruled(opsPolicies(setOf("ops"), onlyByName = false))

        /**
         * What the policies of an earlier version would leave open. An entity with a table needs the schema, whatever
         * rule it has; one without a table has nothing but its rule.
         */
        fun open(
            read: Read,
            rules: Set<String> = offered,
        ): Set<String> {
            val closed = setOf("db.automation")
            val entities =
                read.entities.filter { (name, schemas) -> if (schemas.isEmpty()) name !in rules else schemas != closed }
            return entities.keys + read.queries.filterValues { it != closed }.keys
        }

        /** The package with more in its files, and with more files. */
        fun packageWith(vararg more: Pair<String, String>): Map<String, ByteArray> {
            val files = opsFiles()
            return files +
                more.map { (name, text) -> name to (files[name] ?: ByteArray(0)) + "\n$text\n".encodeToByteArray() }
        }

        val added = "def entity added { attributes: [def attribute id { type: text, isKey: true }] }"

        fun tableIn(schema: String): String =
            """
            package automation.ops
            model db schema $schema

            def table ops_added { primaryKey: ["id"], columns: [def column id { type: text, isKey: true }] }
            """.trimIndent()

        fun query(from: String): String {
            val quotes = "\"".repeat(3)
            return "def query added_list { language: SQL, sourceText: ${quotes}sql\nSELECT id FROM $from\n$quotes }"
        }

        "every entity of the package has its own rule in the offered policies" {
            val entities = read(opsFiles()).entities.keys
            entities.shouldNotBeEmpty()
            entities - offered shouldBe emptySet()
        }

        "every entity and every stored query leads to the schema `automation`, or has no table and a rule of its own" {
            val read = read(opsFiles())
            read.queries.keys.shouldNotBeEmpty()
            withClue(
                "Put the view into the schema `automation`, and name it in full in a query. " +
                    "An entity without a table needs a rule of its own in ops/policies.conf.",
            ) { open(read) shouldBe emptySet() }
        }

        "an entity without a table and without a rule is found" {
            val read = read(packageWith(OPS_ENTITIES to added))
            read.entities.keys - offered shouldBe setOf("er.entity.added")
            open(read) shouldBe setOf("er.entity.added")
            open(read, offered + "er.entity.added") shouldBe emptySet()
        }

        "an entity with its table in another schema is found, also when it has a rule" {
            fun boundTo(schema: String) =
                read(
                    packageWith(
                        OPS_ENTITIES to added,
                        "added-tables.ttrm" to tableIn(schema),
                        "automation-ops-binding.ttrm" to
                            "def er2db_entity added_map { entity: er.entity.added, " +
                            "target: { table: db.$schema.ops_added } }",
                    ),
                )
            open(boundTo("reporting"), offered + "er.entity.added") shouldBe setOf("er.entity.added")
            open(boundTo("automation")) shouldBe emptySet()
        }

        // By the text alone. Not found: a second table after a comma, when it is written without its schema. Found
        // without need: the name of a WITH, and what follows the FROM of an EXTRACT or of an IS DISTINCT FROM.
        "a stored query that reads a table of another schema, or one without its schema, is found" {
            fun reading(from: String) =
                read(
                    packageWith(
                        "added-tables.ttrm" to tableIn("reporting"),
                        "automation-ops-tables.ttrm" to query(from),
                    ),
                )
            val joined = "db.automation.ops_runs r JOIN db.reporting.ops_added a ON a.id = r.id"
            for (from in listOf("db.reporting.ops_added", joined, "ops_runs")) {
                withClue(from) { open(reading(from)) shouldBe setOf("added_list") }
            }
            open(reading("db.automation.ops_runs")) shouldBe emptySet()
        }
    })
