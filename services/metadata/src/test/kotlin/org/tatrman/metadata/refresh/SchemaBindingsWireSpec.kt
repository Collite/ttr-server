// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.refresh

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.eclipse.jgit.api.Git
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.GetSnapshotRequest
import org.tatrman.metadata.buildSources
import org.tatrman.metadata.grpc.MetadataServiceImpl
import org.tatrman.metadata.grpc.PackageIndex
import org.tatrman.metadata.health.SourceLoadBoard
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.MetadataRegistry
import java.nio.file.Files
import java.nio.file.Path

/**
 * SB-ttr-server-P2 · S2.1 T1 (SB-C2, C3, C6, C8): a `.ttr` source's db tables take their physical address from the
 * `[schemas.<handle>]` of the `modeler.toml` at the source's checkout root — above its `subdirectory` — read at every
 * load, and the snapshot carries it as `DbTableDetail.database` / `.db_schema` (empty = unbound).
 */
class SchemaBindingsWireSpec :
    StringSpec({
        "(1) a git source whose root modeler.toml binds dbo to Virtualni_Univerzita, model in model/, serves it" {
            ModelRepo(UNIVERSITY, "db.ttrm" to STUDIUM, "stage.ttrm" to STAGED).use { repo ->
                val served = Served(listOf(repo.entry("uni")))
                served.refresh()
                served.table("Studium").let {
                    it.dbSchema shouldBe "Virtualni_Univerzita"
                    it.database shouldBe "Univerzita"
                }
                // A handle without a binding stays unbound: empty on the wire (SB-C6, C7).
                served.table("Vstup").let {
                    it.dbSchema shouldBe ""
                    it.database shouldBe ""
                }
            }
        }

        "(2) two sources bind one handle to two schemas, and each table carries its own source's" {
            ModelRepo(UNIVERSITY, "db.ttrm" to STUDIUM).use { uni ->
                val hartland = Files.createTempDirectory("sb-hartland")
                try {
                    Files.writeString(hartland.resolve("modeler.toml"), HARTLAND)
                    Files.createDirectories(hartland.resolve("model"))
                    Files.writeString(hartland.resolve("model/db.ttrm"), STORE_SALES)
                    val served =
                        Served(
                            listOf(
                                uni.entry("uni"),
                                mapOf(
                                    "id" to "hartland",
                                    "type" to "filesystem",
                                    "path" to hartland.toString(),
                                    "subdirectory" to "model",
                                ),
                            ),
                        )
                    served.refresh()
                    served.table("Studium").let {
                        it.dbSchema shouldBe "Virtualni_Univerzita"
                        it.database shouldBe "Univerzita"
                    }
                    served.table("store_sales").let {
                        it.dbSchema shouldBe "public"
                        it.database shouldBe "hartland"
                    }
                } finally {
                    hartland.toFile().deleteRecursively()
                }
            }
        }

        "(3) the manifest changes between two refreshes, and the second snapshot carries the new binding" {
            ModelRepo(UNIVERSITY, "db.ttrm" to STUDIUM).use { repo ->
                val served = Served(listOf(repo.entry("uni")))
                served.refresh()
                served.table("Studium").dbSchema shouldBe "Virtualni_Univerzita"

                // Only the root manifest changes: the model under model/ is the same file.
                repo.write("modeler.toml", UNIVERSITY.replace("Virtualni_Univerzita", "Studijni_Agenda"))
                repo.commit()
                served.refresh()
                served.table("Studium").let {
                    it.dbSchema shouldBe "Studijni_Agenda"
                    it.database shouldBe "Univerzita"
                }
            }
        }

        // T3: the manifest's issues join the source's load issues, as `ttr-metadata load` reports them.
        "a malformed binding is a load error the strict swap refuses, and dialect mssql is a warning" {
            val malformed = UNIVERSITY.replace("db-schema = \"Virtualni_Univerzita\"", "db-schema = 5")
            ModelRepo(malformed, "db.ttrm" to STUDIUM).use { repo ->
                val outcome = Served(listOf(repo.entry("uni"))).outcome()
                outcome.status shouldNotBe "ok"
                outcome.lastAttempt!!.errors.joinToString() shouldContain
                    "ttr/manifest-invalid: [schemas.dbo].db-schema is not a string"
            }
            ModelRepo(UNIVERSITY.replace("\"tsql\"", "\"mssql\""), "db.ttrm" to STUDIUM).use { repo ->
                val served = Served(listOf(repo.entry("uni")))
                val outcome = served.outcome()
                outcome.status shouldBe "ok"
                outcome.lastAttempt!!.warnings.joinToString() shouldContain "ttr/manifest-schema-dialect"
                served.table("Studium").dbSchema shouldBe "Virtualni_Univerzita"
            }
        }
    }) {
    private companion object {
        val UNIVERSITY =
            """
            [project]
            name = "university"

            [schemas.dbo]
            database  = "Univerzita"
            db-schema = "Virtualni_Univerzita"
            dialect   = "tsql"
            """.trimIndent() + "\n"

        val HARTLAND =
            """
            [schemas.dbo]
            database  = "hartland"
            db-schema = "public"
            dialect   = "postgres"
            """.trimIndent() + "\n"

        val STUDIUM =
            """
            model db schema dbo
            def table Studium { columns: [ def column id { type: int, isKey: true } ] }
            """.trimIndent() + "\n"

        val STAGED =
            """
            model db schema stage
            def table Vstup { columns: [ def column id { type: int, isKey: true } ] }
            """.trimIndent() + "\n"

        val STORE_SALES =
            """
            model db schema dbo
            def table store_sales { columns: [ def column id { type: int, isKey: true } ] }
            """.trimIndent() + "\n"
    }
}

/** A git remote whose `modeler.toml` sits at the repository root and whose model sits in `model/`. */
private class ModelRepo(
    manifest: String,
    vararg files: Pair<String, String>,
) : AutoCloseable {
    val root: Path = Files.createTempDirectory("sb-remote")
    val checkout: Path = Files.createTempDirectory("sb-checkout")
    private val git =
        Git
            .init()
            .setDirectory(root.toFile())
            .setInitialBranch("main")
            .call()

    init {
        write("modeler.toml", manifest)
        files.forEach { (name, text) -> write("model/$name", text) }
        commit()
    }

    fun entry(id: String): Map<String, Any> =
        mapOf(
            "id" to id,
            "type" to "git",
            "remote-uri" to root.toUri().toString(),
            "branch" to "main",
            "subdirectory" to "model",
            "local-checkout-dir" to checkout.toString(),
        )

    fun write(
        path: String,
        text: String,
    ) {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    fun commit(): String {
        git.add().addFilepattern(".").call()
        return git
            .commit()
            .setMessage("fixture")
            .setAuthor("Test", "test@example.com")
            .setCommitter("Test", "test@example.com")
            .call()
            .name
    }

    override fun close() {
        git.close()
        root.toFile().deleteRecursively()
        checkout.toFile().deleteRecursively()
    }
}

/** The service's own source building, refresher and snapshot over the given `metadata.sources` entries. */
private class Served(
    entries: List<Map<String, Any>>,
) {
    private val registry = MetadataRegistry()
    private val board = SourceLoadBoard()
    private val index = PackageIndex().commitOnSwap(registry)
    private val slots = buildSources(ConfigFactory.parseMap(mapOf("metadata.sources" to entries)), board)
    private val refresher =
        GuardedRefresher(
            slots.map { it.source },
            slots.map { it.id },
            ModelReconciler(ModelDescriptor("sb", "sb")),
            registry,
            true,
            board.states().map { it.id }.toSet(),
            board,
            index,
        )
    private val service = MetadataServiceImpl(registry, packageIndex = index)

    suspend fun outcome() = refresher.refreshOutcome("", true)

    suspend fun refresh() {
        outcome().status shouldBe "ok"
    }

    suspend fun table(name: String): DbTableDetail =
        service
            .getSnapshot(GetSnapshotRequest.getDefaultInstance())
            .snapshot
            .objectsList
            .single { it.hasTable() && it.objectDescriptor.qualifiedName.name == name }
            .table
}
