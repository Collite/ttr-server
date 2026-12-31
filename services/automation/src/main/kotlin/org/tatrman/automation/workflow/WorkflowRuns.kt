// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.identity.CallerVerifier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.BundleInvalidException
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.lockRun
import org.tatrman.automation.journal.protocol
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.REQUESTED_RUN_KINDS_SQL
import org.tatrman.automation.ledger.RUN_KIND_WORKFLOW
import org.tatrman.ttr.metadata.model.WorkflowDeployment
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** A run as its caller reads it: the envelope while it runs, `result/v1` once it is sealed. */
data class RunView(
    val id: UUID,
    val result: JsonObject?,
    /** Its cancel was answered, and it has not ended yet. */
    val cancelled: Boolean = false,
) {
    val sealed: Boolean get() = result != null
    val body: JsonObject
        get() =
            result ?: buildJsonObject {
                put("runId", id.toString())
                put("status", "running")
                if (cancelled) put("cancelled", true)
            }
}

/** How a client names one of its runs. */
sealed interface RunRef {
    /** By the id the service gave it. */
    data class ByRun(
        val id: String,
    ) : RunRef

    /** By the client's own request id. */
    data class ByRequest(
        val id: String,
    ) : RunRef
}

/** Admission, reading and cancelling of workflow runs. */
class WorkflowRuns(
    private val admission: Admission,
    private val engine: WorkflowEngine,
    private val db: DataSource,
    private val defaultDeadline: Duration,
    private val callers: CallerVerifier,
    /** The release of this service. */
    private val version: String = "dev",
) {
    private val refusals = AdmissionRefusals(db)

    /**
     * Starts the run, or answers the one this client made with the same id. The id is never freed. [body] is the request
     * as it was sent, [onBehalfOf] the user's own token. A refusal makes no run and is recorded.
     */
    fun request(
        caller: Caller,
        body: String,
        onBehalfOf: String? = null,
    ): RunView =
        try {
            requested(caller, body, onBehalfOf)
        } catch (e: RequestRefused) {
            refusals.record(caller, asked(body), e.code.code)
            throw e
        } catch (e: AutomationException) {
            if (e.code != ErrorCode.UNAUTHENTICATED) refusals.record(caller, asked(body), e.code.code)
            throw e
        }

    private fun requested(
        caller: Caller,
        body: String,
        onBehalfOf: String?,
    ): RunView {
        val client = admission.client(caller)
        val request = RunRequest.parse(body)
        val user = client.user(onBehalfOf)
        val hash = request.contentHash(user?.principal, request.triedBy(user))
        // A repetition starts nothing, so nothing is checked again for it.
        known(db, client.client, request.requestId, hash)?.let { return it }
        val admitted = client.admit(request, user)
        admitted.trial?.let(::give)
        val run = NewRun(UUID.randomUUID(), client.client, caller, request, hash, admitted)
        val started = engine.start(admitted.workflow, run.id, run.deadline) { c -> insert(c, run) }
        if (started) return RunView(run.id, null)
        return checkNotNull(known(db, client.client, request.requestId, hash)) { "the request id is taken by no run" }
    }

    /**
     * The engine gets the workflows of a preview when the first trial of it is admitted, each under its own key; those it
     * has already make no second version. What it refuses makes no run.
     */
    private fun give(trial: Trial) {
        trial.confirm()
        val bundle = trial.access.bundle
        try {
            bundle.workflows().forEach(engine::deploy)
        } catch (e: BundleInvalidException) {
            throw e.refusal(bundle.commit)
        }
    }

    private inner class NewRun(
        val id: UUID,
        val client: String,
        val caller: Caller,
        val request: RunRequest,
        val hash: String,
        val admitted: Admitted,
    ) {
        val deadline: Duration = admitted.workflow.deadline ?: defaultDeadline
    }

    /** For the record of a refusal: the body may be anything. */
    private fun asked(body: String): AdmissionRefusals.Asked {
        val json =
            runCatching { Json.parseToJsonElement(body) as? JsonObject }
                .onFailure(EndOfMemory::tell)
                .getOrNull()
                .orEmpty()

        fun text(name: String) = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val (kind, name) =
            text("workflow")?.let { PieceManifest.WORKFLOW to it } ?: (PieceManifest.RECIPE to text("recipe"))
        val key =
            runCatching {
                val key = json["key"] as? JsonObject
                // What a preview declares can be another key; nothing says here that the caller may read it.
                if (key == null || name == null || (text("slot") ?: RunRequest.MAIN) != RunRequest.MAIN) {
                    null
                } else {
                    RefusedKey.of(key, admission.declaredKey(kind, name, key))
                }
            }.onFailure(EndOfMemory::tell).getOrNull()
        return AdmissionRefusals.Asked(text("requestId"), name, key)
    }

    /** [onBehalfOf] is the token of the person who asks through [caller]; only a trial's reader needs one. */
    fun read(
        caller: Caller,
        ref: RunRef,
        onBehalfOf: String? = null,
    ): RunView {
        val client = caller.requireClient()
        val reader = TrialReader(onBehalfOf, callers)
        return db.readCommitted { c -> view(c, find(c, caller, client, ref, reader)) }
    }

    /**
     * Asks for the run's end. Once this has returned no write of the run starts: the mark is set under the lock that the gate
     * takes before each. The engine is not called; the run ends at its next step, or at its seal. A run that has ended stays
     * as it is, and that somebody asked is kept beside its result. Who may cancel a run is who may [read] it.
     */
    fun cancel(
        caller: Caller,
        ref: RunRef,
        onBehalfOf: String? = null,
    ): RunView {
        val client = caller.requireClient()
        val reader = TrialReader(onBehalfOf, callers)
        return db.readCommitted { c ->
            val run = find(c, caller, client, ref, reader)
            val state = lockRun(c, run)
            when {
                state.sealed -> note(c, run, "addendum", "clock_timestamp()", caller) { put("what", "cancel") }
                !state.cancelled -> {
                    c.exec(
                        "UPDATE automation.runs SET cancel_requested_at = clock_timestamp(), cancel_by = ? WHERE id = ?",
                        caller.principal,
                        run,
                    )
                    note(c, run, "cancel", "cancel_requested_at", caller)
                }
            }
            view(c, run)
        }
    }

    /**
     * Keeps in the protocol that [caller] asked for the cancel, unless it was deleted already. [at] is a time read with
     * the run's lock: the section's default is when this transaction began, before it waited for the lock.
     */
    private fun note(
        c: Connection,
        run: UUID,
        section: String,
        at: String,
        caller: Caller,
        more: JsonObjectBuilder.() -> Unit = {},
    ) {
        c.exec(
            "INSERT INTO automation.run_protocol (run, section, seq, payload, at) SELECT id, ?, " +
                "(SELECT coalesce(max(seq), 0) + 1 FROM automation.run_protocol WHERE run = ? AND section = ?), " +
                "?::jsonb, $at FROM automation.runs WHERE id = ? AND protocol_deleted_at IS NULL",
            section,
            run,
            section,
            buildJsonObject {
                more()
                put("principal", caller.principal)
            }.toString(),
            run,
        )
    }

    /**
     * The run of this client, of every other kind than a workflow's the run of this caller, and a trial only with its person
     * as the [reader]; to anybody else it is as unknown as one that nobody made.
     */
    private fun find(
        c: Connection,
        caller: Caller,
        client: String,
        ref: RunRef,
        reader: TrialReader,
    ): UUID {
        val (column, id) =
            when (ref) {
                // fromString also takes shortened forms; only the id as it was given out names a run.
                is RunRef.ByRun ->
                    "id" to
                        runCatching { UUID.fromString(ref.id) }
                            .getOrNull()
                            ?.takeIf { it.toString() == ref.id.lowercase() }
                // The ledger cannot be asked for a text it cannot hold.
                is RunRef.ByRequest -> "request_id" to ref.id.takeUnless { NUL in it }
            }
        return id?.let {
            c
                .query(
                    "SELECT id FROM automation.runs WHERE $column = ? AND client = ? " +
                        "AND kind IN $REQUESTED_RUN_KINDS_SQL " +
                        "AND (kind = '$RUN_KIND_WORKFLOW' OR caller_principal = ?) " +
                        "AND (slot IS NULL OR (slot_issuer = ? AND slot_subject = ?))",
                    it,
                    client,
                    caller.principal,
                    reader.person?.issuer,
                    reader.person?.subject,
                ) { row -> row.getObject(1, UUID::class.java) }
                .singleOrNull()
        } ?: reader.refuse()
    }

    private fun view(
        c: Connection,
        run: UUID,
    ): RunView =
        c
            .query(
                "SELECT id, result::text, cancel_requested_at IS NOT NULL FROM automation.runs WHERE id = ?",
                run,
                read = { view(it) },
            ).single()

    /**
     * On the engine's connection. False when the client's id is taken; a claim racing this one waits here until the
     * first has committed. `caller_subject` stays empty: to the recipe-run routes, which look for the caller's own runs,
     * this kind is no run at all. The protocol's route looks for no subject.
     */
    private fun insert(
        c: Connection,
        run: NewRun,
    ): Boolean {
        val admitted = run.admitted
        val workflow = admitted.workflow
        workflow.bundle?.let { holdFiles(c, it) }
        val inserted =
            c.exec(
                "INSERT INTO automation.runs (id, kind, recipe, workflow, workflow_fp, bundle_id, status, client, " +
                    "request_id, content_hash, key, deployment, mode, identity, dry_run, origin, callback_address, " +
                    "callback_correlation, caller_principal, caller_roles, user_principal, user_roles, user_groups, " +
                    "service_version, slot, slot_issuer, slot_subject, world, acts_as, credential, " +
                    "user_gates_writes, review, started_at, deadline) " +
                    "SELECT ?, 'workflow', ?, ?, ?, ?, 'running', ?, " +
                    "?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, " +
                    "?, ?, ?::jsonb, ?, ?::jsonb, ?::jsonb, ?, " +
                    "?, ?, ?, ?, ?, ?, ?::boolean, ?::jsonb, " +
                    " t.at, t.at + ? * interval '1 millisecond' " +
                    "FROM (SELECT clock_timestamp() AS at) t ON CONFLICT (client, request_id) DO NOTHING",
                run.id,
                run.request.recipe ?: workflow.name,
                workflow.name,
                admitted.fingerprint,
                workflow.bundle,
                run.client,
                run.request.requestId,
                run.hash,
                run.request.key.toString(),
                admitted.deployment,
                admitted.mode,
                admitted.identity,
                admitted.dryRun,
                run.request.origin,
                run.request.callback?.address,
                run.request.callback?.correlation,
                run.caller.principal,
                roles(run.caller),
                admitted.user?.principal,
                admitted.user?.let(::roles),
                admitted.user?.let { names(it.groups) },
                version,
                admitted.trial?.slot,
                admitted.trial?.person?.issuer,
                admitted.trial?.person?.subject,
                admitted.acts?.world,
                admitted.acts?.principal,
                admitted.acts?.credential,
                admitted.acts?.userGatesWrites,
                rates(admitted.review),
                run.deadline.toMillis(),
            ) == 1
        if (inserted) {
            protocol(c, run.id, "request", received(run))
            protocol(c, run.id, "admission", admission(run))
            protocol(c, run.id, "pins", pins(admitted))
        }
        return inserted
    }

    /** What the run's end draws by: the rates of now, whatever is served then. The database reads each as a decimal. */
    private fun rates(review: Map<String, String>): String? =
        review
            .mapValues { (_, rate) -> JsonPrimitive(rate.toBigDecimal().stripTrailingZeros().toPlainString()) }
            .takeIf { it.isNotEmpty() }
            ?.let { JsonObject(it).toString() }

    private fun roles(person: Caller) = names(person.roles)

    private fun names(all: Collection<String>) = JsonArray(all.sorted().map(::JsonPrimitive)).toString()

    /** What the run is performed from, so that it can be judged later by what was in force. */
    private fun pins(admitted: Admitted): JsonObject =
        buildJsonObject {
            admitted.workflow.bundle?.let { put("bundle", it) }
            put("service", version)
            put("pieces", admitted.pieces)
        }

    /** Who was admitted, by what, and to a run of which settings; no token and no other claim of one is a part of it. */
    private fun admission(run: NewRun): JsonObject =
        buildJsonObject {
            val admitted = run.admitted
            put("caller", person(run.caller))
            admitted.user?.let { put("user", person(it)) }
            admitted.mode?.let { put("mode", it) }
            admitted.identity?.let { put("identity", it) }
            admitted.grant?.let { grant ->
                putJsonObject("grant") {
                    put("who", grant.who.wire)
                    put(grant.kind, grant.name ?: "*")
                    put("as", grant.runAs.wire)
                }
            }
            admitted.settings?.let { put("deployment", settings(it)) }
            put("deadline", run.deadline.toString())
            put("dryRun", admitted.dryRun)
        }

    private fun person(who: Caller): JsonObject =
        buildJsonObject {
            put("principal", who.principal)
            put("roles", JsonArray(who.roles.sorted().map(::JsonPrimitive)))
        }

    /** The deployment as the model declares it; what it leaves out is not there. */
    private fun settings(deployment: WorkflowDeployment): JsonObject =
        buildJsonObject {
            put("name", deployment.qname.name)
            put("runAs", BundleLoader.runAs(deployment.runAs).wire)
            put("userGatesWrites", deployment.userGatesWrites)
            put("dryRun", deployment.dryRun)
            deployment.deadline?.let { put("deadline", BundleLoader.duration(it).toString()) }
            deployment.target?.let { put("target", it) }
            if (deployment.review.isNotEmpty()) {
                putJsonObject("review") { deployment.review.forEach { (route, share) -> put(route, share) } }
            }
        }

    /** The request as it was received; no token is a part of it. */
    private fun received(run: NewRun): JsonObject =
        buildJsonObject {
            val request = run.request
            put("client", run.client)
            put("requestId", request.requestId)
            if (request.recipe == null) put("workflow", run.admitted.workflow.name) else put("recipe", request.recipe)
            put("key", request.key)
            request.deployment?.let { put("deployment", it) }
            request.slot?.takeIf { request.trial }?.let { put("slot", it) }
            request.bundleId?.let { put("bundleId", it) }
            // Whose trial it is, also where that user takes no part in the run.
            (run.admitted.trial?.user ?: run.admitted.user)?.let { put("user", it.principal) }
            request.origin?.let { put("origin", it) }
            request.callback?.let { put("callback", Json.encodeToJsonElement(RunRequest.Callback.serializer(), it)) }
        }
}

/** The run this client made with this id; null when there is none. */
internal fun known(
    db: DataSource,
    client: String,
    requestId: String,
    hash: String,
): RunView? =
    db.readCommitted { c ->
        c
            .query(
                // Asked again it is answered as it was at first; that it was cancelled is what the reads say.
                "SELECT id, result::text, false, content_hash FROM automation.runs " +
                    "WHERE client = ? AND request_id = ?",
                client,
                requestId,
            ) {
                if (it.getString(4) != hash) {
                    throw RequestRefused(
                        RequestErrorCode.REQUEST_ID_CONFLICT,
                        "this request id was used with another content",
                    )
                }
                view(it)
            }.singleOrNull()
    }

/** A row of the run's id, its result, and whether it was cancelled. */
private fun view(row: ResultSet): RunView {
    val result = row.getString(2)?.let { Json.parseToJsonElement(it).jsonObject }
    return RunView(row.getObject(1, UUID::class.java), result, cancelled = result == null && row.getBoolean(3))
}

/**
 * The files the run will be performed from are there, and nobody deletes them before the run's row is: whoever does
 * takes the bundle's row for himself first.
 */
internal fun holdFiles(
    c: Connection,
    bundle: String,
) {
    c.query("SELECT id FROM automation.bundles WHERE id = ? FOR KEY SHARE", bundle) { it.getString(1) }
    val there =
        c
            .query("SELECT EXISTS (SELECT 1 FROM automation.bundle_files WHERE bundle_id = ?)", bundle) {
                it.getBoolean(1)
            }.single()
    if (!there) {
        throw RequestRefused(
            RequestErrorCode.BUNDLE_NOT_LOADED,
            "the files of the bundle this replica serves are not there; send the request again",
        )
    }
}
