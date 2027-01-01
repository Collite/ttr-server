// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import io.grpc.Context
import io.grpc.Status
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.snapshot.BindingNames
import org.tatrman.translate.snapshot.ModelName
import org.tatrman.validate.stages.PlanWalker
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.dotted
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/** The names of a model's relations, and the one of them that a plan's name means. Built by [of]. */
class ModelNames private constructor(
    private val byName: Map<String, List<Relation>>,
    /** The name of the model that these are the names of, for whoever writes SQL from a plan that was placed in it. */
    val checkedModel: String,
) {
    /** A relation by the model's own name, and the package it is declared in. */
    private data class Relation(
        val name: QualifiedName,
        val pack: String,
        /**
         * The schema of the database that the model binds the relation's own to: empty when it says none, null where it
         * has no place to say it, as for a view.
         */
        val dbSchema: String? = null,
    ) {
        /** The schema of the database it is written in: a schema that is bound to none by its own name. */
        fun written(): String = dbSchema?.takeIf { it.isNotBlank() } ?: name.namespace
    }

    val all: Set<QualifiedName> = byName.values.flatten().mapTo(LinkedHashSet()) { it.name }

    /** The relations of each schema of the model that stands for one in a database. */
    private val bySchema: Map<String, List<Relation>> =
        byName.values
            .flatten()
            .filter { it.name.schemaCode == SchemaCode.DB && !it.name.isPlaced() }
            .groupBy { it.name.namespace.schemaKey() }

    /** What such a schema is in the database: its own name, and each one that the model binds it to, in any package. */
    private val databaseSchemas: Map<String, Set<String>> =
        bySchema.mapValues { (schema, relations) -> relations.mapTo(hashSetOf(schema)) { it.written().schemaKey() } }

    /**
     * The model's own name of the one relation that [given] means, or null when it means none or several. Letter case
     * does not count. A schema code, a schema or a package that is left out is no wildcard: it is filled in only when
     * one relation fits. A relation that has no schema in the model gets none here, whatever [given] says. It
     * is the one meant by a table's name without a schema, also beside a table of that name: translate writes it so.
     */
    fun place(given: QualifiedName): QualifiedName? {
        val fits =
            byName[given.name.key()]
                .orEmpty()
                .filter {
                    given.schemaCode in setOf(it.name.schemaCode, SchemaCode.SCHEMA_CODE_UNSPECIFIED) &&
                        (given.`package`.isEmpty() || given.`package`.equals(it.pack, ignoreCase = true))
                }.map { it.name }
                .distinct()
        if (given.isPlaced()) fits.singleOrNull { it.isPlaced() }?.let { return it }
        if (given.namespace.isEmpty()) return fits.one(given)
        val inSchema = fits.filter { it.namespace.equals(given.namespace, ignoreCase = true) }
        return inSchema.ifEmpty { fits.filter { it.isPlaced() } }.one(given)
    }

    /** The other relations of the name of [relation], one of the model's own. */
    fun namesakes(relation: QualifiedName): List<QualifiedName> =
        byName[relation.name.key()].orEmpty().map { it.name }.filter {
            it.schemaCode == relation.schemaCode && it != relation
        }

    /** How a relation of another schema leads to a rule's: by its binding, or by the name of its own schema. */
    data class Lead(
        val dbSchema: String,
        val byBinding: Boolean,
    )

    /**
     * How [relation], one of the model's own, leads to the same schema of the database as the model's [schema], or null
     * when it does not or is of that schema itself. Where two packages declare it, or two schemas whose names differ in
     * letter case alone, one of them is enough: translate may write either.
     */
    fun leadInto(
        schema: String,
        relation: QualifiedName,
    ): Lead? {
        if (relation.schemaCode != SchemaCode.DB || relation.isPlaced()) return null
        if (relation.namespace.equals(schema, ignoreCase = true)) return null
        val meant = databaseSchemas[schema.schemaKey()] ?: setOf(schema.schemaKey())
        return byName[relation.name.key()]
            .orEmpty()
            .firstOrNull {
                it.name.schemaCode == SchemaCode.DB &&
                    it.name.namespace.equals(relation.namespace, ignoreCase = true) &&
                    it.written().schemaKey() in meant
            }?.let { Lead(it.written(), byBinding = !it.dbSchema.isNullOrBlank()) }
    }

    /**
     * Whether the model leaves open which schema of the database a table of its [schema] is in, while it says so for
     * another one.
     */
    fun leavesOpen(schema: String): Boolean =
        bySchema[schema.schemaKey()].orEmpty().any { it.dbSchema?.isBlank() == true } &&
            bySchema.any { (other, relations) ->
                other != schema.schemaKey() && relations.any { !it.dbSchema.isNullOrBlank() }
            }

    /** Names that differ in letter case alone are told apart by the exact one. */
    private fun List<QualifiedName>.one(given: QualifiedName): QualifiedName? =
        singleOrNull()
            ?: singleOrNull { it == given.toBuilder().clearPackage().build() }?.takeIf { exact ->
                all { it.schemaCode == exact.schemaCode && it.namespace.equals(exact.namespace, ignoreCase = true) }
            }

    companion object {
        fun of(snapshot: ModelSnapshot): ModelNames {
            val relations = LinkedHashSet<Relation>()
            // As translate resolves a binding: one that names no entity of the model binds none.
            val entities =
                BindingNames(
                    snapshot.objectsList
                        .filter { it.hasEntity() }
                        .map { it.objectDescriptor.qualifiedName to it.objectDescriptor.packageName },
                )
            val bound =
                snapshot.objectsList
                    .filter { it.hasEr2DbEntityMapping() }
                    .mapNotNullTo(HashSet()) { entities.resolve(it.er2DbEntityMapping.entity) }
            for (entry in snapshot.objectsList) {
                val declared = entry.objectDescriptor.qualifiedName
                val pack = entry.objectDescriptor.packageName.ifEmpty { declared.`package` }
                // A plan's names carry no package.
                val name = declared.toBuilder().clearPackage().build()
                when (entry.contentCase) {
                    ObjectEntry.ContentCase.TABLE -> relations += Relation(name, pack, entry.table.dbSchema)
                    // The model says no schema of the database for a view, and translate writes the view's own.
                    ObjectEntry.ContentCase.VIEW -> relations += Relation(name, pack)
                    ObjectEntry.ContentCase.ENTITY -> {
                        relations += Relation(name, pack)
                        // An entity without a binding owns a table of its own name; the model gives it no schema.
                        if (name.schemaCode == SchemaCode.ER && declared !in bound) {
                            relations += Relation(name.with(SchemaCode.DB, ""), pack)
                        }
                    }
                    ObjectEntry.ContentCase.QUERY -> {
                        relations += Relation(name, pack)
                        // The name by which a statement reads it.
                        relations += Relation(name.with(SchemaCode.OBJ, name.namespace), pack)
                    }
                    else -> Unit
                }
            }
            return ModelNames(relations.groupBy { it.name.name.key() }, ModelName.checked(snapshot))
        }

        private fun QualifiedName.with(
            schemaCode: SchemaCode,
            namespace: String,
        ): QualifiedName =
            toBuilder()
                .setSchemaCode(schemaCode)
                .setNamespace(namespace)
                .build()

        private fun String.key() = lowercase(Locale.ROOT)

        /** One key for all that `equals(ignoreCase = true)` holds for one schema; a blank at an end does not count. */
        private fun String.schemaKey() = trim().map { it.uppercaseChar().lowercaseChar() }.joinToString("")
    }
}

/** Whether the model gives this relation no schema. */
internal fun QualifiedName.isPlaced(): Boolean = schemaCode == SchemaCode.DB && namespace.isEmpty()

/**
 * Places every relation of a plan in the model and names it as the model does, so that the rules are compared with
 * the names that dispatch and the worker get. Needed only where a rule on tables is loaded; [rules] are read to say
 * at each new model which of them fits nothing in it.
 *
 * [snapshot] is metadata's `GetSnapshot` for an ETag; an unchanged model is not sent again.
 */
class RelationPlacer(
    private val rules: PolicyRegistry,
    private val snapshot: suspend (String) -> GetSnapshotResponse,
) {
    private data class Held(
        val etag: String,
        val version: String,
        val names: ModelNames,
    )

    sealed interface Result

    /** [plan] in the names of the model [checkedModel]. */
    data class Placed(
        val plan: PlanNode,
        val checkedModel: String,
    ) : Result

    data class Refused(
        val messages: List<ResponseMessage>,
    ) : Result

    private val held = AtomicReference<Held?>(null)

    /** What the request with this number got; requests are numbered as they start. */
    private class Answered(
        val request: Long,
        val names: kotlin.Result<ModelNames>,
    )

    private val asking = Mutex()

    @Volatile
    private var started = 0L
    private var last: Answered? = null

    /**
     * [plan] for [caller]. One with a part that this build cannot read is refused where a rule applies to the caller:
     * which tables are read there, nobody can say. Fails with gRPC `UNAVAILABLE` when metadata does not give the model:
     * nothing goes on unchecked.
     */
    suspend fun place(
        plan: PlanNode,
        caller: Caller,
    ): Result {
        if (rules.hasTableRulesFor(caller) && holdsUnknown(plan)) return Refused(listOf(UNKNOWN_PART))
        val names = names()
        val missing = LinkedHashSet<QualifiedName>()
        val placed =
            renamed(plan) { given ->
                names.place(given) ?: given.also { missing += it }
            } as PlanNode
        if (missing.isNotEmpty()) return Refused(missing.map { error(UNKNOWN_TABLE, unknown(it)) })
        // Which schema a relation is read in is not always decided here. Where a rule that applies to the caller hangs
        // on it, the request is refused, with a code of its own: it is no missing right.
        val undecided =
            (PlanWalker.scannedTables(placed) + PlanWalker.writeTargets(placed)).mapNotNull { relation ->
                rules.undecidedFor(relation, names, caller)?.let {
                    error(RELATION_UNDECIDED, undecided(relation, it, names))
                }
            }
        return if (undecided.isEmpty()) Placed(placed, names.checkedModel) else Refused(undecided)
    }

    /**
     * One request at a time, so that a new model is not fetched once for every call that is under way. A call that
     * waited takes the answer of a request that started after it came, also when that request failed. A request that
     * ended because its own caller ran out of time is no answer for the others: the next of them asks.
     */
    private suspend fun names(): ModelNames {
        val before = started
        return asking.withLock {
            last?.takeIf { it.request > before }?.names?.getOrThrow() ?: run {
                val request = ++started
                try {
                    fetched().also { last = Answered(request, kotlin.Result.success(it)) }
                } catch (e: StatusRuntimeException) {
                    if (!Context.current().isCancelled) last = Answered(request, kotlin.Result.failure(e))
                    throw e
                }
            }
        }
    }

    private suspend fun fetched(): ModelNames {
        val before = held.get()
        val answer =
            try {
                snapshot(before?.etag.orEmpty())
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                throw unavailable(e.message.orEmpty(), e)
            }
        if (answer.notModified && before != null) return before.names
        if (!answer.hasSnapshot()) throw unavailable("its answer holds no model")
        return ModelNames.of(answer.snapshot).also { took(Held(answer.etag, answer.snapshot.model.version, it)) }
    }

    private fun took(new: Held) {
        // The ETag also moves while metadata parses its stored queries; the rules are said once for each model.
        if (held.getAndSet(new)?.version == new.version) return
        for (rule in rules.rulesWithoutRelation(new.names.all)) {
            log.warn("Rule '{}' fits no relation of the model {}", rule.id, new.version)
        }
        for ((rule, relations) in rules.rulesWithNamesakes(new.names)) {
            val (led, namesakes) = relations.partition { rule.leadOf(it, new.names) != null }
            for ((what, those) in listOf("schema of the database" to led, "name" to namesakes)) {
                if (those.isEmpty()) continue
                log.warn(
                    "Rule '{}' covers the {} of {}, but not that relation (model {}): it is refused to a caller " +
                        "under it",
                    rule.id,
                    what,
                    those.joinToString { "'${it.dotted()}'" },
                    new.version,
                )
            }
        }
        for (rule in rules.rulesOnUnboundSchema(new.names)) {
            log.warn(
                "Rule '{}' is on a schema that the model {} binds to none of the database, though it binds others: a " +
                    "table that another schema leads to the same one is seen only when that one has the rule's name",
                rule.id,
                new.version,
            )
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(RelationPlacer::class.java)

        const val UNKNOWN_TABLE = "unknown_table"

        /** Whether a rule that applies to the caller covers a relation of the plan hangs on a schema not known yet. */
        const val RELATION_UNDECIDED = "relation_undecided"

        private fun unavailable(
            why: String,
            cause: Throwable? = null,
        ): StatusRuntimeException {
            log.warn("metadata did not give the model, so no rule on tables can be checked: {}", why)
            return Status.UNAVAILABLE
                .withDescription(
                    "metadata service unavailable: it did not give the model ($why), so the rules on tables " +
                        "cannot be checked. This says nothing about the caller's rights.",
                ).withCause(cause)
                .asRuntimeException()
        }

        private fun undecided(
            relation: QualifiedName,
            rule: Policy,
            names: ModelNames,
        ): String {
            val lead = rule.leadOf(relation, names)
            val why =
                when {
                    lead?.byBinding == true ->
                        "Rule '${rule.id}' covers a schema, and the model binds the schema of '${relation.name}' to " +
                            "it: '${lead.dbSchema}' in the database."
                    lead != null ->
                        "Rule '${rule.id}' covers a schema that the model binds to '${lead.dbSchema}' in the " +
                            "database, and '${relation.name}' is in a schema of that name."
                    rule.onlyByName() ->
                        "Rule '${rule.id}' covers a schema to which another '${relation.name}' of the model leads, " +
                            "and this one has no schema in the model."
                    relation.isPlaced() ->
                        "Rule '${rule.id}' names a schema, and '${relation.name}' has none in the model."
                    else -> "Rule '${rule.id}' covers the name '${relation.name}' in another schema."
                }
            return "$why Whether the rule covers this relation cannot be decided, so a caller under this rule cannot " +
                "use it. It is not a missing right on '${relation.dotted()}'."
        }

        private fun Policy.onlyByName() = (tableMatch as? TableMatcher.Namespace)?.onlyByName == true

        private fun Policy.leadOf(
            relation: QualifiedName,
            names: ModelNames,
        ): ModelNames.Lead? =
            (tableMatch as? TableMatcher.Namespace)
                ?.takeIf { it.schemaCode == SchemaCode.DB }
                ?.let { names.leadInto(it.namespace, relation) }

        private fun unknown(name: QualifiedName) =
            "'${name.dotted()}' is not the name of exactly one relation of the model"

        private fun error(
            code: String,
            human: String,
        ): ResponseMessage =
            ResponseMessage
                .newBuilder()
                .setSeverity(Severity.ERROR)
                .setCode(code)
                .setHumanMessage(human)
                .build()

        private val UNKNOWN_PART =
            error(
                RuleEnforcer.PLAN_PART_UNKNOWN,
                "The plan has a part that this validate does not know, and a rule applies to the caller. " +
                    "Roll validate to the release of translate.",
            )

        /** Whether a field stands in [message], at any depth, that this build has no name for: a newer sender's. */
        private fun holdsUnknown(message: Message): Boolean =
            message.unknownFields.serializedSize > 0 ||
                message.allFields.any { (field, value) ->
                    when {
                        field.javaType != FieldDescriptor.JavaType.MESSAGE -> false
                        field.isRepeated -> (value as List<*>).any { holdsUnknown(it as Message) }
                        else -> holdsUnknown(value as Message)
                    }
                }

        /** Every field of every message is read, not a list of node kinds: a new kind needs nothing here. */
        private fun renamed(
            message: Message,
            rename: (QualifiedName) -> QualifiedName,
        ): Message {
            if (message is QualifiedName) return rename(message)
            var changed: Message.Builder? = null
            for ((field, value) in message.allFields) {
                if (field.javaType != FieldDescriptor.JavaType.MESSAGE || field.isMapField) continue
                if (field.isRepeated) {
                    (value as List<*>).forEachIndexed { index, item ->
                        val now = renamed(item as Message, rename)
                        if (now !== item) {
                            (changed ?: message.toBuilder().also { changed = it }).setRepeatedField(field, index, now)
                        }
                    }
                } else {
                    val now = renamed(inDatabase(message, value as Message), rename)
                    if (now != value) (changed ?: message.toBuilder().also { changed = it }).setField(field, now)
                }
            }
            return changed?.build() ?: message
        }

        /** A table scan reads the database, also where its sender left the schema code out. */
        private fun inDatabase(
            parent: Message,
            value: Message,
        ): Message =
            if (parent is TableScanNode &&
                value is QualifiedName &&
                value.schemaCode == SchemaCode.SCHEMA_CODE_UNSPECIFIED
            ) {
                value.toBuilder().setSchemaCode(SchemaCode.DB).build()
            } else {
                value
            }
    }
}
