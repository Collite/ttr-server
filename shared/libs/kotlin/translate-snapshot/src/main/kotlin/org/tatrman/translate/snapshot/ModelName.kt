// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectEntry
import java.security.MessageDigest

/**
 * The name of a model: two models with one name send every table to the same place. The model's version alone does not
 * say that, for it names the sources and not how they were read: another setting or another release of the metadata
 * service makes another model of the same sources.
 *
 * One thing the name does not say: where two packages declare one table and bind it to two schemas, their order in the
 * model decides ([SnapshotModelHandle.leadsOf]). It follows from the sources, so from the version.
 *
 * It is written as `<version>;<tables>;<settings>` and compared as a whole. The first two parts follow from the
 * snapshot alone, so whoever has the snapshot can make them. [settings] is what the translate service adds by its own.
 */
data class ModelName(
    val version: String,
    val tables: String,
    val settings: String,
) {
    override fun toString(): String = "$version;$tables;$settings"

    /** [checked] of the same model. */
    val checked: String get() = checked(version, tables)

    companion object {
        /**
         * The form of [checked]. **Raise it with every change of what [tablesOf] sums or of how a sum is made:** the
         * two services build the name each with its own copy of this file, and without another form they would never
         * agree and every question would be refused, for as long as they are of two releases.
         */
        const val CHECKED_FORM = "1"

        /**
         * The name by which the validate service says which model it checked a plan with, and by which the translate
         * service knows that model again: `<form>;<version>;<tables>`, compared as a whole.
         */
        fun checked(
            version: String,
            tables: String,
        ): String = "$CHECKED_FORM;$version;$tables"

        /** [checked] of the model of [snapshot]. */
        fun checked(snapshot: ModelSnapshot): String = checked(snapshot.model.version, tablesOf(snapshot))

        /** The form that [name] was made in, or null when it is this one. */
        fun otherForm(name: String): String? = name.substringBefore(';').takeIf { it != CHECKED_FORM }

        /** Every table and view of [snapshot], and the database and the schema that the model binds it to. */
        fun tablesOf(snapshot: ModelSnapshot): String =
            sum(
                snapshot.objectsList.mapNotNull { entry ->
                    val place =
                        when (entry.contentCase) {
                            ObjectEntry.ContentCase.TABLE ->
                                listOf("table", entry.table.database, entry.table.dbSchema)
                            // The model binds no view to a schema of the database.
                            ObjectEntry.ContentCase.VIEW -> listOf("view", "", "")
                            else -> return@mapNotNull null
                        }
                    val name = entry.objectDescriptor.qualifiedName
                    val pack = entry.objectDescriptor.packageName.ifEmpty { name.`package` }
                    place + listOf(pack, name.schemaCode.name, name.namespace, name.name)
                },
            )

        /** The packages and entities that may be placed, and the tables which that gives. */
        fun settingsOf(
            placedPackages: Set<String>,
            placedEntities: Set<String>,
            placedTables: Set<String>,
        ): String =
            sum(
                placedPackages.map { listOf("package", it) } +
                    placedEntities.map { listOf("entity", it) } +
                    placedTables.map { listOf("table", it) },
            )

        /**
         * One sum for one set of [records], in whatever order they come. Each field has its length before it: no name
         * can look like the end of its field and the beginning of another.
         */
        private fun sum(records: List<List<String>>): String {
            val text =
                records
                    .map { fields -> fields.joinToString("") { "${it.length}:$it" } }
                    .sorted()
                    .joinToString("\n")
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            return digest.take(SUM_BYTES).joinToString("") { "%02x".format(it) }
        }

        private const val SUM_BYTES = 8
    }
}
