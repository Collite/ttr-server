// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.llm.StandInGateway
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.DoorWrite
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.workflow.Admission
import org.tatrman.automation.workflow.BundleReplica
import org.tatrman.automation.workflow.CallDefaults
import org.tatrman.automation.workflow.Changes
import org.tatrman.automation.workflow.DecideStep
import org.tatrman.automation.workflow.Decisions
import org.tatrman.automation.workflow.EveryClient
import org.tatrman.automation.workflow.KeptRows
import org.tatrman.automation.workflow.NO_REALM
import org.tatrman.automation.workflow.ProcedureCall
import org.tatrman.automation.workflow.QueryCall
import org.tatrman.automation.workflow.RunCases
import org.tatrman.automation.workflow.ServedWorkflows
import org.tatrman.automation.workflow.ServicePerformers
import org.tatrman.automation.workflow.Typist
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.asCaller
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.text
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * What a replica reaches outside itself, for specs of checks. A live run is answered by [open]; while there is none, whoever
 * asks is noted in [met] and gets an error.
 */
class Outside(
    @Volatile var open: Door? = null,
) : Door {
    val met = CopyOnWriteArrayList<String>()

    private fun door(what: String): Door =
        open ?: run {
            met += what
            error("$what reached the installation")
        }

    override suspend fun read(read: DoorRead) = door("a read of ${read.island}").read(read)

    override suspend fun query(query: DoorQuery) = door("the query ${query.label}").query(query)

    override suspend fun write(write: DoorWrite) = door("the write of rows ${write.label}").write(write)

    override suspend fun call(call: DoorCall) = door("the call ${call.correlationId}").call(call)
}

/** Staging stores of specs, each in a folder of its own. A spec clears them after each case. */
object OwnStores {
    private val folders = CopyOnWriteArrayList<Path>()

    fun next(): LocalStagingStore = LocalStagingStore(Files.createTempDirectory("checks").also(folders::add))

    fun clear() {
        folders.forEach { it.toFile().deleteRecursively() }
        folders.clear()
    }
}

/** A replica with a service's performers and the checks. [outside] and [gateway] are what a check may not reach. */
class CheckRig(
    dir: Path,
    /** The model with a Change of maya's, for [Changes]; null when there is no preview. */
    changed: Path? = null,
    val staging: StagingStore = OwnStores.next(),
    config: ChecksConfig = ChecksConfig(roles = setOf(CHECKER)),
    callers: CallerVerifier = NO_REALM,
    name: String = "r0",
    start: Boolean = true,
    /** False where a fingerprint was changed that the model has too: the load would hold one against the other. */
    compared: Boolean = true,
    /** False for a replica that has not been able to load `main`. */
    served: Boolean = true,
    /** What the gateway answers while a spec sets nothing else: a replica that starts asks at once when a set waits. */
    answering: ((String) -> String)? = null,
    admissionOf: ((ServicePerformers) -> (Bundles) -> Admission)? = null,
) : AutoCloseable {
    val outside = Outside()
    val gateway = StandInGateway().also { it.answering = answering }
    private val typist = Typist(gateway.client, 4, 500, 3)
    private val live =
        ServicePerformers(
            QueryCall(outside, setOf("hero/erp"), staging, 100),
            CallDefaults(),
            DecideStep(
                Decisions(outside, 1_000, 1_000_000, Long.MAX_VALUE, typist = typist),
                staging,
                Duration.ofSeconds(60),
            ),
            ProcedureCall(outside, mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))),
            typist = typist,
        )
    private val answers = CasePerformers(staging, CallDefaults(), config)
    private var commits = 0
    private val change = changed?.let { Changes(it, PreviewPerson(TestRealm.ISSUER, "sub-maya")) }
    val replica =
        BundleReplica(
            name,
            { WorkflowBundles.checkout(dir) },
            live,
            change,
            callers,
            compared = compared,
            checking = answers,
            admissionOf = admissionOf?.invoke(live) ?: { EveryClient(ServedWorkflows(it, live, answers)) },
        )
    val checks =
        Checks(
            replica.rig.service,
            replica.bundles,
            replica.rig.engine,
            answers,
            config,
            LedgerBundles(),
            GoldenScore(gateway.client, 4, 3, config),
        )

    init {
        if (served) replica.refresh()
        if (start) {
            replica.rig.engine.start()
            checks.start()
        }
    }

    /** Takes in the Change of [caller] at [SLOT] as it is now, as another commit; the preview's bundle. */
    fun preview(caller: Caller): Bundle {
        checkNotNull(change) { "there is no preview" }.head = another()
        return runBlocking { replica.bundles.refresh(SLOT, caller) }.bundle
    }

    /** The bundle that is served at [slot]. */
    fun bundleAt(slot: String): Bundle =
        checkNotNull(if (slot == "main") replica.bundles.served else replica.bundles.previewOf(slot)?.bundle)

    /** The answer of a finished check of [pieces]; without any, the check finds them itself. */
    fun checked(
        vararg pieces: String,
        slot: String = "main",
        caller: Caller = WorkflowRig.CALLER,
    ): JsonObject = done(checks.ask(caller, slot, pieces.toList().ifEmpty { null }))

    /**
     * The case [name] that the service itself makes of a dry run of [workflow], for which the installation is [by] and an LLM
     * says [says]. A person then writes [outcomes] for its writes, by their steps, and lays [expected] over its result.
     */
    fun recorded(
        name: String,
        workflow: String,
        key: String,
        by: Door,
        says: String? = null,
        outcomes: Map<String, String> = emptyMap(),
        expected: String = "{}",
    ): JsonObject {
        lateinit var made: JsonObject
        asCaller { made = live(name, workflow, key, by, says, outcomes, expected) }
        return made
    }

    /** As [recorded], where the caller has seen to it already that a run is one of a deployment. */
    fun live(
        name: String,
        workflow: String,
        key: String,
        by: Door,
        says: String? = null,
        outcomes: Map<String, String> = emptyMap(),
        expected: String = "{}",
    ): JsonObject {
        outside.open = by
        gateway.answering = says?.let { { _ -> it } }
        val asked = """{"workflow": "$workflow", "requestId": "$name", "key": $key, "dryRun": true}"""
        val run =
            replica.rig.runs
                .request(WorkflowRig.CALLER, asked)
                .id
        replica.rig.sealed(run)
        outside.open = null
        gateway.answering = null
        gateway.asked.clear()
        val made = json(checkNotNull(RunCases(replica.rig.db, staging, 1_000_000, KeptRows { null }).of(run)))
        val responses = JsonObject(made.getValue("responses").jsonObject + outcomes.mapValues { json(it.value) })
        val result = JsonObject(made.getValue("result").jsonObject + json(expected))
        return JsonObject(
            mapOf("name" to JsonPrimitive(name)) + made + ("responses" to responses) + ("result" to result),
        )
    }

    /** Serves what the directory holds now, as another commit. */
    fun next() {
        replica.commit = another()
        replica.refresh()
    }

    /** A bundle's id has the first twelve digits. */
    private fun another(): String = "%012x".format(++commits).padEnd(40, '0')

    fun done(id: UUID): JsonObject =
        await("the check is done", Duration.ofSeconds(60)) { read(id).takeIf { it.text("state") == "done" } }

    fun read(id: UUID): JsonObject = checkNotNull(checks.read(id))

    /** Lets the runs of all checks go that have ended by now, as if the ledger's number stood and their time was over. */
    fun forget(): Int =
        checks.forget { delete -> replica.rig.db.readCommitted { delete(it, Instant.now().plusSeconds(1)) } }

    /** The runs of kind `check`, in the order they were started. */
    fun runs(): List<UUID> =
        replica.rig.rows("SELECT id::text FROM automation.runs WHERE kind = 'check' ORDER BY started_at, id") {
            UUID.fromString(it.getString(1))
        }

    override fun close() {
        checks.close()
        replica.close()
        gateway.close()
    }

    companion object {
        const val CHECKER = "hartland-checks"
        const val SLOT = "model/maya/1"
    }
}

/** The entry of the case [name]. */
fun JsonObject.case(name: String): JsonObject =
    getValue("cases").jsonArray.map { it.jsonObject }.single { it.text("case") == name }

/** The name of each case, and whether it passed. */
fun JsonObject.passed(): Map<String, JsonElement> =
    getValue("cases").jsonArray.map { it.jsonObject }.associate { it.text("case") to it.getValue("passed") }

/** One golden case, as the service answers it, with a name. The parts are JSON. */
fun goldenCase(
    name: String,
    request: String,
    responses: String,
    result: String,
    asOf: String = "2026-03-04T05:06:07Z",
): JsonObject =
    buildJsonObject {
        put("name", name)
        put("request", json(request))
        put("asOf", asOf)
        put("responses", json(responses))
        put("result", json(result))
    }

/**
 * Puts [cases] into the bundle of [name], as the compiler does: one file in `tests/`, unchanged, that the manifest lists with
 * its checksum. A file of an earlier call with the same [file] is replaced.
 */
fun Path.withCases(
    kind: String,
    name: String,
    vararg cases: JsonObject,
    file: String = "cases.yaml",
    /** Whose bundle holds the file, when it is not that of the piece at its top. */
    of: String = name,
) {
    val text =
        buildJsonObject {
            putJsonObject("piece") {
                put("kind", kind)
                put("name", name)
            }
            putJsonArray("cases") { cases.forEach(::add) }
        }.toString()
    withFile(of, "tests/$file", text)
}

/** Lays the file [path] with [text] into the bundle of [piece], and names it in the manifest as one of its tests. */
fun Path.withFile(
    piece: String,
    path: String,
    text: String,
) {
    val bundle = resolve("automation/$piece/$piece.bundle")
    bundle.resolve(path).let {
        it.parent.createDirectories()
        it.writeText(text)
    }
    val manifest = resolve(WorkflowBundles.manifest(piece))
    val before = json(manifest.readText())
    val files = before.getValue("files").jsonArray.filter { it.jsonObject.text("path") != path }
    val tests = before["tests"]?.jsonArray.orEmpty().filter { it != JsonPrimitive(path) }
    val own =
        buildJsonObject {
            put("path", path)
            put("sha256", Fingerprints.sha256(text))
        }
    manifest.writeText(
        "${JsonObject(
            before + ("files" to JsonArray(files + own)) + ("tests" to JsonArray(tests + JsonPrimitive(path))),
        )}",
    )
}

/** Writes [value] at [key] in the manifest of [piece]. */
fun Path.declares(
    piece: String,
    key: String,
    value: JsonPrimitive,
) = resolve(WorkflowBundles.manifest(piece)).let {
    it.writeText("${JsonObject(json(it.readText()) + (key to value))}")
}

/** Another fingerprint of the sentences of [piece], and of nothing else of it. */
fun Path.relabelled(piece: String) =
    resolve(WorkflowBundles.manifest(piece)).let {
        val old = json(it.readText()).getValue("fingerprints").jsonObject.text("labels")
        it.writeText(it.readText().replace(old, Fingerprints.sha256("$old changed")))
    }

/** Changes the statement of the decision of the recipe [name] as a changed rule would, with the checksum; not its fingerprint. */
fun Path.rule(
    name: String,
    before: String,
    after: String,
) {
    val bundle = resolve("automation/$name/$name.bundle")
    val sql = bundle.resolve("islands/verdict.verdict.duckdb.sql")
    val old = sql.readText()
    check(before in old) { "the statement of $name has no $before" }
    sql.writeText(old.replace(before, after))
    bundle.resolve("manifest.json").let {
        it.writeText(it.readText().replace(Fingerprints.sha256(old), Fingerprints.sha256(sql.readText())))
    }
}

/** Another fingerprint in the place of the one that [name] has as a [kind], wherever a manifest names it: a changed text. */
fun Path.changed(
    kind: String,
    name: String,
) {
    val manifests =
        resolve("automation")
            .toFile()
            .walk()
            .filter { it.name == "manifest.json" }
            .toList()
    val old =
        if (kind == PieceManifest.RECIPE || kind == PieceManifest.WORKFLOW) {
            json(resolve(WorkflowBundles.manifest(name)).readText()).getValue("fingerprints").jsonObject.text("text")
        } else {
            manifests
                .flatMap { json(it.readText()).getValue("uses").jsonArray }
                .map { it.jsonObject }
                .first { it.text("kind") == kind && it.text("name") == name }
                .text("fingerprint")
        }
    val next = Fingerprints.sha256("$old changed")
    manifests.forEach { it.writeText(it.readText().replace(old, next)) }
}

/** The parameter of the recipe `release_payment_block` with another value, in the model and in the manifest with its sum. */
fun Path.changedParameter() {
    fun sum(value: String) = Fingerprints.sha256("ttrp-recipe-values/1\ninvoice_tolerance\tdecimal\t$value\n")
    val model = resolve("automation/operations.ttrm")
    model.writeText(model.readText().replace("value: 50.00", "value: 75.00"))
    val manifest = resolve(WorkflowBundles.manifest("release_payment_block"))
    val old = manifest.readText()
    check(sum("50.00") in old) { "the sum of the parameters is made in another way" }
    manifest.writeText(old.replace(sum("50.00"), sum("75.00")).replace("\"value\": \"50.00\"", "\"value\": \"75.00\""))
}

/** How the LLM calls did, in the answer of a check. */
fun JsonObject.scores(): List<JsonObject> = getValue("scores").jsonArray.map { it.jsonObject }

fun JsonObject.right(): Int = getValue("right").jsonPrimitive.content.toInt()

/** The checksum of the golden set in the bundle of [piece]. */
fun Path.sum(piece: String): String =
    Fingerprints.sha256(resolve("automation/$piece/$piece.bundle/tests/cases.yaml").readText())

/** The fingerprint of the LLM call [name], as [piece] uses it. */
fun Path.fingerprint(
    name: String,
    piece: String = "release_comment_block",
): String =
    json(resolve(WorkflowBundles.manifest(piece)).readText())
        .getValue("uses")
        .jsonArray
        .map { it.jsonObject }
        .single { it.text("kind") == "llm_call" && it.text("name") == name }
        .text("fingerprint")

internal fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
