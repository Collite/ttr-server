// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.google.protobuf.ByteString
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.Approver
import java.time.Instant
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureCall as ProcedureNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import io.grpc.Status
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The compiled workflows that write, from a client's token to the request that reaches `query`: the product's own door. */
class ProcedureRuns : AutoCloseable {
    val realm = TestRealm()
    val verifier =
        CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
    private val client = checkNotNull(Caller.of(realm.service("chat", listOf(DESK))))
    val dir: Path = WorkflowBundles.compiledNow()
    val query = ProcedureStandIn()
    private lateinit var performers: Performers

    init {
        edit("model/worlds/hero.ttrm") { it.replaceFirst("    def grant {", "$WORLD\n    def grant {") }
    }

    fun edit(
        file: String,
        change: (String) -> String,
    ) = dir.resolve(file).let {
        val before = it.readText()
        val after = change(before)
        check(after != before) { "$file is as it was" }
        it.writeText(after)
    }

    /** A person's own token. */
    fun person(
        name: String = "maya",
        roles: List<String> = listOf(DESK),
        groups: List<String> = emptyList(),
    ) = realm.person(name, roles, groups = groups)

    /** The token of [person], who signed in through the client [at]; [own] are their roles of the service's client. */
    fun signedIn(
        person: String,
        vararg own: String,
        at: String = "chat",
    ) = realm.person(person, clientId = at, clientRoles = mapOf(TestRealm.AUDIENCE to own.toList()))

    /** A client's own token; [own] are its roles of the service's client. */
    fun token(
        vararg own: String,
        name: String = "chat",
        roles: List<String> = listOf(DESK),
        of: String = TestRealm.AUDIENCE,
    ) = realm.service(name, roles, clientRoles = mapOf(of to own.toList()))

    /** The direct calls of [replica], which this has served. */
    fun direct(replica: BundleReplica) =
        DirectCalls(
            { replica.bundles.served },
            performers,
            replica.rig.engine,
            replica.rig.db,
            Duration.ofMinutes(2),
        )

    fun served(
        routes: Map<String, ProcedureRoute> = mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main")),
        start: Boolean = true,
        block: (BundleReplica) -> Unit,
    ) {
        val tokens =
            ServiceTokens(mapOf("AUTOMATION_DECIDER" to "id:secret"), { realm.service(IDENTITY, listOf("writer")) })
        val door = QueryDoor(query, emptyMap(), tokens, procedureRoutes = routes)
        val staging = LocalStagingStore(Files.createTempDirectory("procedure-runs"))
        val performers =
            ServicePerformers(
                QueryCall(door, emptySet(), staging, 100),
                CallDefaults(),
                procedures = ProcedureCall(door, routes),
            )
        this.performers = performers
        BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers) { bundles ->
            ServedAdmission({ bundles.served }, performers, LedgerBundles(), verifier, bundles::previewAt)
        }.use {
            it.refresh()
            it.approveWrites()
            if (start) it.rig.engine.start()
            block(it)
        }
    }

    fun ask(
        replica: BundleReplica,
        workflow: String = "write_release",
        key: String = """{"block": 7}""",
        user: String? = null,
        deployment: String = workflow,
        more: String = "",
    ): UUID =
        replica.rig.runs
            .request(
                client,
                """{"workflow": "$workflow", "deployment": "$deployment", "requestId": "r-1", "key": $key$more}""",
                user,
            ).id

    override fun close() {
        realm.close()
        dir.toFile().deleteRecursively()
    }

    /** The workflows that write, and their deployments: other pieces of the commit cannot all be approved. */
    private fun BundleReplica.approveWrites() {
        val bundle = checkNotNull(bundles.served)
        val approver = Approver({ bundle }, LedgerBundles(), Instant::now)
        for (piece in WRITES.map { bundle.pieces.getValue(it).manifest }) {
            val fps = ApprovalFps(piece.fingerprints.text, piece.fingerprints.values)
            for (kind in listOf(piece.kind, "values")) approver.approve(piece.kind, piece.name, fps, kind, "olga")
        }
        for (name in WRITES + "release_for_user") {
            val fps = ApprovalFps(fp = bundle.deploymentFps.getValue(name))
            approver.approve("deployment", name, fps, "deployment", "olga")
        }
    }

    companion object {
        const val DESK = "hartland-order-desk"
        const val IDENTITY = "svc-hartland-automation"
        private val WRITES = listOf("write_release", "write_note", "write_once", "write_settle")
        private val WORLD =
            """
            |    def client chat {
            |        keycloak_client: "chat", delivery: poll, may_impersonate: true, user_roles: [role.order_desk]
            |    }
            |    def grant { who: role.order_desk, workflow: write_release, as: on_behalf_of }
            |    def deployment release_for_user { workflow: write_release, run_as: on_behalf_of }
            """.trimMargin() +
                WRITES.joinToString("") {
                    "\n    def grant { who: role.order_desk, workflow: $it, as: identity.automation_decider }" +
                        "\n    def deployment $it { workflow: $it, run_as: identity.automation_decider, user: gates_writes }"
                }
    }
}

/** The run's result, once it has one. The first decision of a process loads the database it is made in, which can take long. */
fun BundleReplica.sealed(run: UUID): JsonObject {
    val end = System.nanoTime() + Duration.ofSeconds(60).toNanos()
    while (System.nanoTime() < end) {
        rig
            .rows("SELECT result::text FROM automation.runs WHERE id = ?", run) { it.getString(1) }
            .single()
            ?.let { return Json.parseToJsonElement(it).jsonObject }
        Thread.sleep(25)
    }
    error("the run $run has not ended")
}

fun JsonObject.effects(): List<Map<String, Any?>> =
    getValue("effects").jsonArray.map { effect ->
        (effect.jsonObject - "step" - "operation").mapValues { (_, value) ->
            (value as? JsonPrimitive)?.content
                ?: "$value"
        }
    }

/** Stands for `query` and the database behind it. Each request is kept; the answers are by script, the last one stays. */
class ProcedureStandIn : QueryRun {
    class Asked(
        val check: Boolean,
        val request: RunRequest,
    ) {
        val node: ProcedureNode = PlanNode.parseFrom(request.source.toByteArray(Charsets.ISO_8859_1)).procedureCall
        val user: String get() = request.context.userId
        val roles: List<String> get() = request.context.authRolesList
        val args: Map<String, Any?> get() = node.argsList.associate { it.name to it.value.read() }

        override fun toString() = if (check) "check $user" else "run $user"

        private fun Literal.read(): Any? = if (isNull) null else allFields.values.first()
    }

    private val taken = mutableListOf<Asked>()
    private val answers = ArrayDeque<(Asked) -> Flow<ResultBatch>>()
    private val checks = ArrayDeque<(Asked) -> CompileResponse>()

    val asked: List<Asked> get() = synchronized(this) { taken.toList() }
    val sent: List<Asked> get() = asked.filterNot { it.check }

    /** Runs when a request has come, before it is answered. */
    @Volatile
    var onAsked: (Asked) -> Unit = {}

    fun answers(vararg all: (Asked) -> Flow<ResultBatch>) =
        synchronized(this) {
            answers.clear()
            answers.addAll(all)
        }

    /** What the policy says of a check; without a script it says yes. */
    fun checks(vararg all: (Asked) -> CompileResponse) =
        synchronized(this) {
            checks.clear()
            checks.addAll(all)
        }

    override fun run(request: RunRequest): Flow<ResultBatch> {
        val asked = Asked(false, request)
        val answer = take(asked, answers) ?: error("no answer is in the script")
        return answer(asked)
    }

    override suspend fun compile(request: RunRequest): CompileResponse {
        val asked = Asked(true, request)
        return (take(asked, checks) ?: YES)(asked)
    }

    private fun <T> take(
        asked: Asked,
        script: ArrayDeque<T>,
    ): T? {
        val next =
            synchronized(this) {
                taken += asked
                if (script.size > 1) script.removeFirst() else script.firstOrNull()
            }
        onAsked(asked)
        return next
    }

    companion object {
        val YES = { a: Asked -> CompileResponse.newBuilder().setPlan(PlanNode.parseFrom(a.bytes())).build() }

        private fun Asked.bytes() = request.source.toByteArray(Charsets.ISO_8859_1)

        /** The row a worker answers: the code, then the outputs the call declares, null where [outs] has none. */
        fun row(
            code: Int,
            vararg outs: Pair<String, Any?>,
        ): (Asked) -> Flow<ResultBatch> =
            { asked ->
                val declared = asked.node.outsList
                val types = mapOf("datetime" to "timestamptz")
                val columns = declared.map { ManifestColumn(it.name, types[it.type] ?: it.type) }
                val values = outs.toMap()
                val row = listOf(code.toLong()) + declared.map { values[it.name] }
                val table = Table(listOf(ManifestColumn("code", "int")) + columns, listOf(row))
                flowOf(ResultBatch.newBuilder().setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table))).build())
            }

        fun status(
            code: Status.Code,
            text: String = "gone",
        ): (Asked) -> Flow<ResultBatch> = { flow { throw Status.fromCode(code).withDescription(text).asException() } }

        fun message(
            code: String,
            text: String = "no",
            target: String = "",
        ): (Asked) -> Flow<ResultBatch> =
            { flowOf(ResultBatch.newBuilder().addMessages(error(code, text, target)).build()) }

        fun no(code: String): (Asked) -> CompileResponse =
            { CompileResponse.newBuilder().addMessages(error(code, "no", "")).build() }

        fun denied(text: String = "no rule"): (Asked) -> CompileResponse =
            { throw Status.PERMISSION_DENIED.withDescription(text).asException() }

        private fun error(
            code: String,
            text: String,
            target: String,
        ) = ResponseMessage
            .newBuilder()
            .setSeverity(Severity.ERROR)
            .setCode(code)
            .setHumanMessage(text)
            .setTargetCode(target)
    }
}
