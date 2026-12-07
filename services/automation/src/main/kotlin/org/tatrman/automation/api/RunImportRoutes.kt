// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.config.OpsConfig
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.identity.caller
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.OfflineRunImport
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException

private const val MAX_IMPORT_BYTES = 1_048_576L
private const val MAX_IMPORT_RUNS = 64
private const val MAX_EVIDENCE_ROWS = 512
private const val MAX_KEY_COLUMNS = 16
private const val MAX_VALUE_LENGTH = 4096
private const val IMPORT_ENGINE = "python-offline"
private const val IMPORT_EXECUTOR = "python_offline"
private val earliestImport = Instant.parse("0001-01-01T00:00:00Z")
private val importUpperBound = Instant.parse("+10000-01-01T00:00:00Z")
private val jsonNumber = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

@Serializable
private data class RunImportResult(
    val imported: Int,
    val rejected: Int,
)

fun Route.runImportRoutes(
    config: OpsConfig,
    bundles: Bundles,
    ledger: Ledger,
) {
    post("/automation/runs/import") {
        val caller = call.caller()
        val allowed = config.importDeployments[caller.sub]
        if (caller.kind != TokenKind.SERVICE || allowed == null) importForbidden()
        if (!call.request.contentType().match(ContentType.Application.Json)) {
            throw AutomationException(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "run import requires application/json")
        }
        val bytes = call.receiveChannel().readBuffer(MAX_IMPORT_BYTES + 1).readByteArray()
        if (bytes.size > MAX_IMPORT_BYTES) invalidImport("run import exceeds the body limit")
        val request =
            try {
                Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.nio.charset.CharacterCodingException) {
                null
            } ?: invalidImport("run import requires a JSON object")
        if (request.keys != setOf("deployment", "engine", "runs")) invalidImport("invalid run import envelope")
        val name = request.text("deployment") ?: invalidImport("deployment is required")
        if (name !in allowed) importForbidden()
        if (request.text("engine") != IMPORT_ENGINE) invalidImport("unsupported import engine")
        val runs = request["runs"] as? JsonArray ?: invalidImport("runs must be an array")
        if (runs.size !in 1..MAX_IMPORT_RUNS) invalidImport("invalid number of imported runs")

        // A request authorizes once against an immutable served snapshot, even when all items are replays.
        val bundle = bundles.served ?: importForbidden()
        val deployment = bundle.deployments[name] ?: importForbidden()
        if (!deployment.enabled ||
            !deployment.ungoverned ||
            bundle.targetType(deployment) != IMPORT_EXECUTOR
        ) {
            importForbidden()
        }
        val program = bundle.programs[deployment.program] ?: importForbidden()
        val recipe = program.recipe ?: importForbidden()
        val world = bundle.worldOf(deployment)?.name ?: importForbidden()

        val imported =
            withContext(Dispatchers.IO) {
                runs.count { row ->
                    val item = importEvidence(row) ?: return@count false
                    ledger.importOfflineRun(
                        OfflineRunImport(
                            recipe = recipe,
                            program = deployment.program,
                            deployment = name,
                            deploymentIdentity = "$world/$name",
                            bundle = bundle.id,
                            uploaderSubject = caller.sub,
                            uploaderPrincipal = caller.principal,
                            externalId = item.externalId,
                            asOf = item.asOf,
                            digest = digestEvidence(item.payload),
                            evidence = item.payload,
                        ),
                    )
                }
            }
        call.respond(HttpStatusCode.Accepted, RunImportResult(imported, runs.size - imported))
    }
}

private data class ImportEvidence(
    val externalId: String,
    val asOf: Instant,
    val payload: JsonObject,
)

private fun importEvidence(value: JsonElement): ImportEvidence? {
    val row = value as? JsonObject ?: return null
    if (row.keys != setOf("externalId", "asOf", "keys", "verdicts", "actions")) return null
    val externalId =
        row.text("externalId")?.takeIf { it.length <= 256 && it == it.trim() && it.none(Char::isISOControl) }
            ?: return null
    val asOf =
        try {
            Instant.parse(row.text("asOf") ?: return null)
        } catch (_: DateTimeParseException) {
            return null
        }
    // Keep timestamps representable by the database and available to the owner readers.
    if (asOf < earliestImport || asOf >= importUpperBound) return null
    val keys = row["keys"] as? JsonArray ?: return null
    val verdicts = row["verdicts"] as? JsonArray ?: return null
    val actions = row["actions"] as? JsonArray ?: return null
    if (listOf(keys, verdicts, actions).any { it.size > MAX_EVIDENCE_ROWS }) return null
    if (!keys.all(::validKey)) return null
    val acceptedKeys = keys.toSet()
    if (!verdicts.all { validVerdict(it, acceptedKeys) } || !actions.all { validAction(it, acceptedKeys) }) return null
    val evidence =
        buildJsonObject {
            put("kind", "import")
            put("governance", "ungoverned")
            put("engine", IMPORT_ENGINE)
            put("externalId", externalId)
            put("asOf", asOf.toString())
            put("keys", keys)
            put("verdicts", verdicts)
            put("actions", actions)
        }
    return ImportEvidence(externalId, asOf, evidence)
}

private fun validKey(value: JsonElement): Boolean {
    val key = value as? JsonObject ?: return false
    return key.size in 1..MAX_KEY_COLUMNS &&
        key.all { (name, field) ->
            name.length in 1..128 &&
                name.all { it.isLetterOrDigit() || it == '_' } &&
                field is JsonPrimitive &&
                field.isEvidenceScalar()
        }
}

private fun JsonPrimitive.isEvidenceScalar(): Boolean {
    if (this == JsonNull || content.length > MAX_VALUE_LENGTH) return false
    if (isString) return content.isDatabaseText()
    if (content == "true" || content == "false") return true
    if (!jsonNumber.matches(content)) return false
    // PostgreSQL jsonb stores numbers as numeric and rejects values outside this range.
    val number = content.toBigDecimalOrNull() ?: return false
    return number.scale() <= 16_383 && number.precision().toLong() - number.scale() <= 131_072
}

private fun validVerdict(
    value: JsonElement,
    keys: Set<JsonElement>,
): Boolean {
    val row = value as? JsonObject ?: return false
    return row.keys.all { it in setOf("key", "route", "verdict_reason") } &&
        row["key"] in keys &&
        row.text("route")?.length in 1..128 &&
        ("verdict_reason" !in row || row.text("verdict_reason") != null)
}

private fun validAction(
    value: JsonElement,
    keys: Set<JsonElement>,
): Boolean {
    val row = value as? JsonObject ?: return false
    return row.keys == setOf("key", "action", "status") &&
        row["key"] in keys &&
        row.text("action")?.length in 1..128 &&
        row.text("status")?.length in 1..128
}

private fun JsonObject.text(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf {
        it.isNotBlank() &&
            it.length <= MAX_VALUE_LENGTH &&
            it.isDatabaseText()
    }

private fun String.isDatabaseText(): Boolean = '\u0000' !in this && Charsets.UTF_8.newEncoder().canEncode(this)

private fun digestEvidence(value: JsonObject): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(canonical(value).toString().encodeToByteArray())
        .joinToString("", prefix = "v1:") { "%02x".format(it) }

private fun canonical(value: JsonElement): JsonElement =
    when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        is JsonPrimitive -> value
    }

private fun importForbidden(): Nothing =
    throw AutomationException(ErrorCode.IDENTITY, "run import is not available to this caller")

private fun invalidImport(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)
