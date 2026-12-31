// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.query

import org.tatrman.automation.EndOfMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.DeploymentIdentity
import org.tatrman.automation.identity.GrantMap
import org.tatrman.automation.identity.RunAs
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.ledger.Claim
import org.tatrman.automation.ledger.IllegalRunTransition
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.obs.AdHocAttempt
import org.tatrman.automation.obs.AdHocLane
import org.tatrman.automation.obs.AdHocOutcome
import org.tatrman.automation.obs.AdHocTelemetry
import org.tatrman.automation.ledger.ProtocolSection
import org.tatrman.automation.ledger.RUN_KIND_QUERY
import org.tatrman.automation.ledger.RunOpen
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.duration
import org.tatrman.automation.sqlState
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.automation.identity.RunAsRef
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID

@Serializable
data class GolemRequest(
    val agent: String,
    val question: String,
)

/**
 * `POST /automation/query` (D-146, D-128; n8n-nodes contracts §2.4 + the `variables` block of the 2026-11-01
 * amendment). Exactly one lane: [query] (a `def query`, by name or qname), [statement] (SQL over ER entities,
 * `{name}` parameters) or [golem] (a question to an agent). [deployment] only chooses who it runs as (its `run_as`,
 * with a grant) and its world; without it the caller runs it in [world].
 */
@Serializable
data class QueryRequest(
    val query: String? = null,
    val statement: String? = null,
    val golem: GolemRequest? = null,
    val parameters: JsonObject = JsonObject(emptyMap()),
    val variables: JsonObject? = null,
    val world: String? = null,
    val storage: String? = null,
    val deployment: String? = null,
    val asOf: String? = null,
    val limit: Int? = null,
    val idempotencyKey: String? = null,
    val origin: String? = null,
)

@Serializable
data class QueryColumn(
    val name: String,
    val type: String,
)

@Serializable
data class QueryRunRef(
    val id: String,
    val protocolRef: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class QueryResponse(
    val columns: List<QueryColumn>,
    val rows: List<JsonObject>,
    val rowCount: Int,
    val truncated: Boolean,
    val variables: JsonObject,
    val verdict: String,
    val run: QueryRunRef,
    val warnings: List<String> = emptyList(),
    @EncodeDefault val replayed: Boolean = false,
    val text: String? = null,
)

/** 200 = answered or replayed, 202 = the key's run is still live (§1.2). */
data class QueryOutcome(
    val status: Int,
    val response: QueryResponse,
)

data class QueryLimits(
    val defaultLimit: Int = 1000,
    val maxLimit: Int = 10_000,
    val maxTableRows: Int = Variables.DEFAULT_MAX_TABLE_ROWS,
    val budget: Duration = Duration.ofSeconds(60),
)

/**
 * The governed query step (S3.1 T2). Every lane runs under the caller (or the deployment's granted `run_as`), is a
 * `query` run in the ledger with a one-shot protocol record — `automation` (who, where), `islands` (the lane, the
 * statement as executed, row count, timing, the variables with exact decimals), `turns` for a Golem lane — and is
 * idempotent per caller-supplied key: a closed key replays its recorded answer without its rows.
 */
class QueryStep(
    private val served: () -> Bundle?,
    private val door: Door,
    private val golem: Golem,
    private val ledger: Ledger,
    private val tokens: ServiceTokens,
    private val doorRoutes: Set<String>,
    private val limits: QueryLimits = QueryLimits(),
    private val clock: Clock = Clock.systemUTC(),
    private val attempts: AdHocTelemetry? = null,
) {
    private val log = LoggerFactory.getLogger(QueryStep::class.java)

    suspend fun run(
        request: QueryRequest,
        caller: Caller,
    ): QueryOutcome {
        val lanes = listOfNotNull(request.query, request.statement, request.golem)
        if (lanes.size != 1) statement("name exactly one of query, statement or golem")
        if (request.asOf != null && request.asOf != "now") {
            throw AutomationException(ErrorCode.AS_OF, "a query reads the current data; asOf is not supported")
        }
        val limit = request.limit ?: limits.defaultLimit
        if (limit !in 1..limits.maxLimit) bad("limit must be in 1..${limits.maxLimit}")
        if (request.idempotencyKey != null && request.idempotencyKey.isBlank()) bad("idempotencyKey cannot be blank")
        val specs = Variables.parse(request.variables)
        val bundle = served() ?: throw AutomationException(ErrorCode.QUERY, "no bundle is served")
        val deployment =
            request.deployment?.let { name ->
                bundle.deployments[name]
                    ?: throw AutomationException(ErrorCode.DEPLOYMENT, "no deployment $name is served")
            }
        if (deployment != null && !deployment.enabled) {
            throw AutomationException(ErrorCode.DISABLED, "deployment ${request.deployment} is disabled")
        }
        val world =
            deployment?.let { bundle.worldOf(it)?.name ?: error("loaded deployment has no world") }
                ?: request.world?.also { if (it !in bundle.worlds) bad("no world $it is served") }
                ?: bundle.worlds.keys.singleOrNull()
                ?: bad("name a world: the bundle serves ${bundle.worlds.keys.sorted()}")
        if (deployment != null && request.world != null && request.world != world) {
            bad("deployment ${request.deployment} belongs to world $world")
        }
        val identity = identity(bundle, deployment?.let { request.deployment!! }, caller)
        val lane = lane(bundle, request)
        val storage = if (lane is Lane.Golem) null else storage(world, request.storage)
        val budget =
            deployment
                ?.let { bundle.programs[it.program]?.budgetSync }
                ?.duration()
                ?: limits.budget
        val opening =
            buildJsonObject {
                put("kind", RUN_KIND_QUERY)
                put("lane", lane.name)
                put("world", world)
                storage?.let { put("storage", it) }
                request.deployment?.let { put("deployment", it) }
                put("caller", caller.principal)
                put("runAs", identity.principal)
                put("bundle", bundle.id)
                put("modelFp", bundle.modelFp)
            }
        val claim =
            withContext(Dispatchers.IO) {
                ledger.claimRun(
                    RunOpen(
                        recipe = lane.subject,
                        program = deployment?.program,
                        deployment = request.deployment,
                        bundle = bundle.id,
                        modelFp = bundle.modelFp,
                        port = buildJsonObject { put("parameters", request.parameters) },
                        author = bundle.author,
                        runAs = identity.principal,
                        caller = caller.principal,
                        callerSubject = caller.sub,
                        origin = request.origin ?: "query",
                        idempotencyKey = request.idempotencyKey?.let { key(caller, request.deployment, it) },
                        budgetSync = budget,
                        kind = RUN_KIND_QUERY,
                        openingProtocol = opening,
                    ),
                )
            }
        val run = claim.runId
        val ref = QueryRunRef(run.toString(), "/automation/runs/$run/protocol")
        when (claim) {
            is Claim.Replay -> return QueryOutcome(200, replay(run, caller, ref))
            is Claim.Running ->
                return QueryOutcome(
                    202,
                    QueryResponse(emptyList(), emptyList(), 0, false, JsonObject(emptyMap()), "running", ref),
                )
            is Claim.Claimed -> Unit
        }

        suspend fun executeClaimed(): QueryOutcome {
            val started = clock.millis()
            try {
                val answer = execute(lane, run, world, storage, bundle, identity, caller, limit, budget)
                val derived =
                    Variables.derive(
                        specs,
                        answer.table,
                        answer.truncated,
                        answer.verdict,
                        limits.maxTableRows,
                    )
                val table = answer.table
                val rows = table?.let(::rows).orEmpty()
                val islands =
                    buildJsonObject {
                        put("lane", lane.name)
                        lane.describe(this)
                        put("parameters", request.parameters)
                        answer.executed?.let { put("statement", it) }
                        answer.route?.let { put("route", it) }
                        put("verdict", answer.verdict.wire)
                        put("rowCount", rows.size)
                        put("truncated", answer.truncated)
                        put("ms", clock.millis() - started)
                        putJsonArray("warnings") { answer.warnings.sorted().forEach { add(JsonPrimitive(it)) } }
                        put("variables", derived.exact)
                        put("answer", derived.values)
                        table?.let { t ->
                            putJsonArray("columns") { t.columns.forEach { add(column(it.name, it.type)) } }
                        }
                    }
                val entries =
                    buildList {
                        add(ProtocolSection.ISLANDS to islands)
                        answer.turn?.let { add(ProtocolSection.TURNS to it) }
                    }
                try {
                    withContext(Dispatchers.IO) { ledger.finishAdHocRun(run, entries) }
                } catch (_: IllegalRunTransition) {
                    // review-273 F7: the sweep abandoned the run while the lane was still answering — its budget ran out.
                    throw AutomationException(ErrorCode.BUDGET, "the query outlived its budget; its run was abandoned")
                }
                return QueryOutcome(
                    200,
                    QueryResponse(
                        table?.columns?.map { QueryColumn(it.name, it.type) }.orEmpty(),
                        rows,
                        rows.size,
                        answer.truncated,
                        derived.values,
                        answer.verdict.wire,
                        ref,
                        answer.warnings.sorted(),
                        text = answer.text,
                    ),
                )
            } catch (e: AutomationException) {
                fail(run, lane, e.code.code, clock.millis() - started)
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                fail(run, lane, "cancelled", clock.millis() - started)
                throw e
            } catch (e: Exception) {
                fail(run, lane, ErrorCode.INTERNAL.code, clock.millis() - started)
                throw e
            }
        }

        val observer = attempts ?: return executeClaimed()
        return observer.observe(
            run,
            lane.observation,
            AdHocAttempt.CLAIMED,
            classify = { answer ->
                when (answer.response.verdict) {
                    QueryVerdict.ANSWERED.wire -> AdHocOutcome.SUCCEEDED
                    QueryVerdict.CLARIFY.wire -> AdHocOutcome.CLARIFY
                    QueryVerdict.REFUSED.wire -> AdHocOutcome.REFUSED
                    else -> AdHocOutcome.FAILED
                }
            },
            execute = ::executeClaimed,
        )
    }

    private suspend fun fail(
        run: UUID,
        lane: Lane,
        code: String,
        ms: Long,
    ) {
        val entry =
            buildJsonObject {
                put("lane", lane.name)
                lane.describe(this)
                put("error", code)
                put("ms", ms)
            }
        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            runCatching {
                ledger.finishAdHocRun(
                    run,
                    listOf(ProtocolSection.ISLANDS to entry),
                    JsonObject(
                        mapOf(
                            "code" to JsonPrimitive(code),
                        ),
                    ),
                )
            }.onFailure {
                EndOfMemory.tell(it)
                // The caller is told why the query failed. That the sweep was faster is no failure of the ledger.
                if (it !is IllegalRunTransition) {
                    log.warn(
                        "the end of the failed query run {} could not be written: {} sqlstate={}",
                        run,
                        it.javaClass.name,
                        it.sqlState() ?: "(none)",
                    )
                }
            }
        }
    }

    private suspend fun replay(
        run: UUID,
        caller: Caller,
        ref: QueryRunRef,
    ): QueryResponse {
        val document = withContext(Dispatchers.IO) { ledger.readProtocol(run, caller.sub) }
        val islands =
            document.sections["islands"]
                ?.lastOrNull()
                ?.payload as? JsonObject
                ?: throw AutomationException(ErrorCode.CLOSE_NOT_READY, "the key's run recorded no answer")
        val columns =
            (islands["columns"] as? JsonArray)
                ?.mapNotNull { c ->
                    (c as? JsonObject)?.let { QueryColumn(it.text("name") ?: "", it.text("type") ?: "text") }
                }.orEmpty()
        return QueryResponse(
            columns,
            emptyList(),
            (islands["rowCount"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0,
            (islands["truncated"] as? JsonPrimitive)?.booleanOrNull ?: false,
            islands["answer"] as? JsonObject ?: JsonObject(emptyMap()),
            islands.text("verdict") ?: QueryVerdict.ANSWERED.wire,
            ref,
            (islands["warnings"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
            replayed = true,
        )
    }

    private data class Answer(
        val table: Table?,
        val truncated: Boolean,
        val verdict: QueryVerdict,
        val warnings: Set<String> = emptySet(),
        val executed: String? = null,
        val route: String? = null,
        val turn: JsonObject? = null,
        val text: String? = null,
    )

    private suspend fun execute(
        lane: Lane,
        run: UUID,
        world: String,
        storage: String?,
        bundle: Bundle,
        identity: RunIdentity,
        caller: Caller,
        limit: Int,
        budget: Duration,
    ): Answer =
        when (lane) {
            is Lane.Golem -> {
                val question = lane.question
                val answer = golem.ask(caller.token, lane.agent, question, run.toString(), budget)
                Answer(
                    table = answer.table,
                    truncated = answer.truncated,
                    verdict = answer.verdict,
                    executed = question,
                    turn =
                        buildJsonObject {
                            put("agent", lane.agent)
                            put("origin", "automation")
                            put("originRef", run.toString())
                            answer.turnId?.let { put("turnId", it) }
                            answer.protocolRef?.let { put("protocolRef", it) }
                            put("verdict", answer.verdict.wire)
                            answer.code?.let { put("code", it) }
                        },
                    text = answer.text,
                )
            }
            is Lane.Sql -> {
                val asked =
                    DoorQuery(
                        run,
                        lane.name,
                        world,
                        requireNotNull(storage),
                        lane.sql,
                        lane.bindings,
                        identity,
                        bundle.modelFp,
                        limit,
                        budget,
                    )
                val result =
                    try {
                        door.query(asked)
                    } catch (e: AutomationException) {
                        throw told(run, lane, e)
                    }
                Answer(result.table, result.truncated, QueryVerdict.ANSWERED, result.warnings, lane.sql, result.world)
            }
        }

    /**
     * The door's [failure] as the caller reads it. Its text can come from the query service or a database and name a host or
     * a schema, so it goes to the log. The caller has the code, this service's sentence for it and the [line]; nothing else
     * of the detail is passed on.
     */
    private fun told(
        run: UUID,
        lane: Lane.Sql,
        failure: AutomationException,
    ): AutomationException {
        val detail = failure.detail as? JsonObject
        val code = FailureCode.of(detail?.text("code")).value
        // One line, whatever came: a parser's text has several and repeats the statement.
        val text = failure.message.orEmpty().replace(BREAKS, " ")
        log.warn("query refused runId={} code={}: {}", run, code, text)
        return AutomationException(
            failure.code,
            FailureTexts.of(code),
            buildJsonObject {
                put("code", code)
                line(lane, detail)?.let { put("line", it) }
            },
        )
    }

    /**
     * The line of the mistake, from 1, in a statement that the caller wrote; the text of a named query is the model's. None
     * where the translator's line can be another than the caller's ([lineMoves]). The column is not given: the translator
     * counts it in a text in which it has already rewritten the parameters.
     */
    private fun line(
        lane: Lane.Sql,
        detail: JsonObject?,
    ): Int? =
        (detail?.get("line") as? JsonPrimitive)
            ?.intOrNull
            ?.takeIf { it > 0 && lane.qname == null && !lineMoves(lane.sql) }

    /**
     * Whether the translator can tell another line than the caller's for a mistake in [sql]. May only err towards true, and
     * looks at each character once per part. True for what holds a line end where the translator takes it out ([LINE_MOVES]),
     * and for a `TOP` with a second limit: its number is moved to the end of its query and refused there, behind the limit
     * that the caller wrote. In any order, since that can only leave out more.
     *
     * `StatementLineSpec` of services/translate measures the translator's lines, and the cases of its
     * `statement-lines.json` are run through this function in QueryRouteTextsSpec: change the three together.
     */
    private fun lineMoves(sql: String): Boolean {
        if (LINE_MOVES.containsMatchIn(sql)) return true
        val limits = LIMITS.findAll(sql).map { it.value.uppercase() }.toList()
        return limits.size > 1 && "TOP" in limits
    }

    private sealed interface Lane {
        val observation: AdHocLane
        val name: String get() = observation.label
        val subject: String

        fun describe(into: kotlinx.serialization.json.JsonObjectBuilder)

        data class Sql(
            override val observation: AdHocLane,
            override val subject: String,
            val sql: String,
            val bindings: Map<String, BoundValue>,
            val qname: String?,
        ) : Lane {
            override fun describe(into: kotlinx.serialization.json.JsonObjectBuilder) {
                qname?.let { into.put("query", it) }
            }
        }

        data class Golem(
            val agent: String,
            val question: String,
        ) : Lane {
            override val observation = AdHocLane.GOLEM
            override val subject = "golem:$agent"

            override fun describe(into: kotlinx.serialization.json.JsonObjectBuilder) {
                into.put("agent", agent)
            }
        }
    }

    private fun lane(
        bundle: Bundle,
        request: QueryRequest,
    ): Lane {
        request.query?.let { name ->
            val query = ModelQueries.named(bundle, name)
            ModelQueries.unreadable(query)?.let { statement(it) }
            return Lane.Sql(
                AdHocLane.QUERY,
                query.qname.dotted(),
                query.sourceText,
                bind(query, request.parameters),
                query.qname.dotted(),
            )
        }
        request.statement?.let { sql ->
            if (sql.isBlank()) statement("the statement is empty")
            return Lane.Sql(
                AdHocLane.STATEMENT,
                "statement",
                sql,
                request.parameters.mapValues { (n, v) ->
                    inferred(n, v)
                },
                null,
            )
        }
        val golem = requireNotNull(request.golem)
        if (golem.agent.isBlank() || golem.question.isBlank()) statement("golem needs an agent and a question")
        // C-35: `{param}` slots are filled as text; an unfilled slot is the caller's mistake, not the Golem's.
        val question =
            SLOT.replace(golem.question) { m ->
                val value =
                    request.parameters[m.groupValues[1]] ?: statement("parameter ${m.groupValues[1]} is not given")
                (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
            }
        return Lane.Golem(golem.agent, question)
    }

    /** Binds the request's parameters to the query's declared ones; a declared default fills an omitted value. */
    private fun bind(
        query: Query,
        given: JsonObject,
    ): Map<String, BoundValue> {
        val declared = query.parameters.associateBy { it.name }
        (given.keys - declared.keys).firstOrNull()?.let {
            statement(
                "query ${query.qname.dotted()} has no parameter $it",
            )
        }
        return declared.mapValues { (name, p) ->
            val raw = given[name] ?: p.defaultValue?.let(::JsonPrimitive) ?: statement("parameter $name is required")
            BoundValue(p.type, typed(name, p.type, raw))
        }
    }

    private fun typed(
        name: String,
        type: String,
        raw: JsonElement,
    ): Any? {
        if (raw is JsonNull) return null
        val p = raw as? JsonPrimitive ?: statement("parameter $name is not a scalar")
        return when (type.lowercase()) {
            "int", "integer", "bigint" ->
                p.longOrNull ?: p.contentOrNull?.toLongOrNull()
                    ?: statement("parameter $name is an integer")
            "float", "double", "decimal", "numeric" ->
                p.doubleOrNull ?: p.contentOrNull?.toDoubleOrNull() ?: statement("parameter $name is a number")
            "bool", "boolean" -> p.booleanOrNull ?: statement("parameter $name is a boolean")
            else -> p.content
        }
    }

    private fun inferred(
        name: String,
        raw: JsonElement,
    ): BoundValue {
        if (raw is JsonNull) return BoundValue("text", null)
        val p = raw as? JsonPrimitive ?: statement("parameter $name is not a scalar")
        return when {
            p.isString -> BoundValue("text", p.content)
            p.booleanOrNull != null -> BoundValue("bool", p.booleanOrNull)
            p.longOrNull != null -> BoundValue("int", p.longOrNull)
            else -> BoundValue("float", p.doubleOrNull)
        }
    }

    /**
     * The door route of the read: the named [storage], or the world's only routed storage that is not the ledger's
     * (`automation_*`). Never a guess between two, and the caller is not told which there are.
     */
    private fun storage(
        world: String,
        storage: String?,
    ): String {
        val routed = doorRoutes.filter { it.startsWith("$world/") }.map { it.substringAfter('/') }
        if (storage != null) {
            if (storage !in routed) {
                throw AutomationException(
                    ErrorCode.DOOR_REFUSED,
                    FailureTexts.of(FailureTexts.STORAGE_UNMAPPED),
                    buildJsonObject { put("code", FailureTexts.STORAGE_UNMAPPED) },
                )
            }
            return storage
        }
        val readable = routed.filterNot { it.startsWith("automation") }
        return readable.singleOrNull()
            ?: bad(
                "name a storage: world $world has " +
                    if (readable.isEmpty()) "none that is read without its name" else "more than one",
            )
    }

    private fun identity(
        bundle: Bundle,
        deployment: String?,
        caller: Caller,
    ): RunIdentity {
        if (deployment == null) return RunIdentity(caller, RunAsRef.Caller, caller.principal, null)
        val d = bundle.deployments.getValue(deployment)
        val world = bundle.worldOf(d) ?: error("loaded deployment has no world")
        return RunAs(GrantMap(world.grants, world.identities, world.roles), world.identities, tokens).resolve(
            caller,
            DeploymentIdentity(deployment, d.program, BundleLoader.runAs(d.runAs), bundle.author),
        )
    }

    private fun rows(table: Table): List<JsonObject> =
        table.rows.map { row ->
            JsonObject(
                table.columns.withIndex().associate { (i, c) ->
                    c.name to Variables.json(row[i], exact = false)
                },
            )
        }

    private fun column(
        name: String,
        type: String,
    ) = buildJsonObject {
        put("name", name)
        put("type", type)
    }

    /** §1.2: a caller-asserted key is namespaced by the verified subject **and the deployment** (review-273 F6). */
    private fun key(
        caller: Caller,
        deployment: String?,
        key: String,
    ): String =
        org.tatrman.automation.ledger.idempotencyKey(
            "query",
            JsonArray(
                listOf(
                    JsonPrimitive(caller.sub),
                    deployment?.let(::JsonPrimitive) ?: JsonNull,
                    JsonPrimitive("query-v1"),
                    JsonPrimitive(key),
                ),
            ),
        )

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    private fun statement(message: String): Nothing = throw AutomationException(ErrorCode.STATEMENT, message)

    private fun bad(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)

    private companion object {
        val SLOT = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)}")

        /**
         * What the translator takes out or moves before it reads a statement, when it can hold a line end; see [lineMoves]. No
         * word boundary before a word: behind an accent that is a character of its own there is none, and the translator takes
         * the word all the same.
         */
        val LINE_MOVES =
            Regex(
                // TOP and its number on two lines.
                """(?iu)(?<!\w)TOP\b[^\w\r\n]*+[\r\n][\W&&\P{Nd}]*+\p{Nd}""" +
                    // A digit of another script in that number: the mistake is told where the number is moved to.
                    """|(?<!\w)TOP\b[\W&&\P{Nd}]*+\d*+[\p{Nd}&&\D]""" +
                    // A table hint, wherever it is closed.
                    """|(?<!\w)WITH\b[^\w(]*+\(""" +
                    // A line end between the braces of a parameter.
                    """|\{[^{}\r\n]*+[\r\n]""",
            )
        val LIMITS = Regex("""(?i)(?<!\w)(?:TOP|LIMIT|FETCH)\b""")
        val BREAKS = Regex("[\\s\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+")
    }
}
