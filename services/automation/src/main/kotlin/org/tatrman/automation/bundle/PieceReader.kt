// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import org.tatrman.automation.workflow.RequestKey
import org.w3c.dom.Element
import org.xml.sax.helpers.DefaultHandler
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Duration
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readBytes

/** What the bundles of a commit hold: the [pieces], and why each of another version, by name, is [passedOver]. */
internal class PiecesRead(
    val pieces: Map<String, LoadedPiece>,
    val passedOver: Map<String, String>,
    /** As [Bundle.unread]. */
    val unread: Map<String, String> = emptyMap(),
) {
    /** What a program can name as its recipe. */
    val recipeNames: Set<String> =
        pieces.filterValues { it.manifest.kind == PieceManifest.RECIPE }.keys + passedOver.keys
}

/**
 * Reads every `automation/<p>/<p>.bundle/` of a commit.
 *
 * A bundle of another version than [PieceManifest.SCHEMA_VERSION] is named in the warnings and left out: the others of
 * the commit load. Everything else that is wrong is a finding, which refuses the commit: a run could otherwise reach a
 * step that nothing can perform.
 */
internal class PieceReader(
    private val longestStep: Duration,
    private val held: List<HeldFiles>,
) {
    /** The bundles of [skip] are read elsewhere. Only when [limited] is a step judged by the longest one allowed. */
    fun read(
        automationRoot: Path,
        skip: Set<String>,
        findings: MutableList<String>,
        warnings: MutableList<String>,
        limited: Boolean = true,
    ): PiecesRead {
        if (!automationRoot.isDirectory()) return PiecesRead(emptyMap(), emptyMap())
        val passedOver = sortedMapOf<String, String>()
        val unread = sortedMapOf<String, String>()
        val pieces = sortedMapOf<String, LoadedPiece>()
        val broken = mutableSetOf<String>()
        if (Files.isSymbolicLink(automationRoot)) {
            findings += "`${automationRoot.name}/` is a link"
            return PiecesRead(emptyMap(), emptyMap())
        }
        val dirs = Files.list(automationRoot).use { it.sorted().toList() }
        for (dir in dirs) {
            val bundle = dir.resolve("${dir.name}.bundle")
            if (!dir.isDirectory() || !bundle.isDirectory() || dir.name in skip) continue
            try {
                // The stored files do not follow a link: the other replicas would not have what this one loads.
                for (folder in listOf(dir, bundle)) {
                    if (Files.isSymbolicLink(folder)) refuse("${automationRoot.relativize(folder)} is a link")
                }
                val piece = piece(dir.name, bundle, limited)
                if (piece.manifest.kind in PieceManifest.KINDS) {
                    pieces[dir.name] = piece
                    warnings += passedOverKeys(piece.manifest)
                    warnings +=
                        piece.unreadable.map {
                            "workflow ${dir.name}: $it is declared in a way that cannot be read here; " +
                                "the workflow cannot be asked for"
                        }
                } else {
                    warnings += "bundle ${dir.name}: kind ${piece.manifest.kind} is not known; it is not loaded"
                    unread["${piece.manifest.kind}:${dir.name}"] = sum(bundle)
                }
            } catch (e: OtherVersion) {
                passedOver[dir.name] = "bundle ${dir.name}: ${e.message}"
                unread["${e.kind}:${dir.name}"] = sum(bundle)
            } catch (e: BundleInvalidException) {
                broken += dir.name
                findings += e.diagnostics.map { "bundle ${dir.name}: $it" }
            }
        }
        warnings += passedOver.values
        findings += callsWithoutProcess(pieces, broken)
        return PiecesRead(pieces, passedOver, unread)
    }

    /** What a later compiler says of a request or a result, and this service does not know. */
    private fun passedOverKeys(manifest: PieceManifest): List<String> {
        val workflow = manifest.workflow ?: return emptyList()
        return listOf("request" to workflow.request, "result" to workflow.result).flatMap { (part, declared) ->
            RequestKey.unknownKeys(declared).map { (field, key) ->
                "workflow ${manifest.name}: ${listOfNotNull(part, field).joinToString(".")} has the key $key, " +
                    "which is not known here and is passed over"
            }
        }
    }

    private class OtherVersion(
        val kind: String,
        message: String,
    ) : Exception(message)

    private fun sum(bundle: Path) = Fingerprints.sha256(bundle.resolve(MANIFEST).readBytes())

    private fun piece(
        name: String,
        dir: Path,
        limited: Boolean,
    ): LoadedPiece {
        val (manifest, recipe) = manifest(dir)
        val problems = mutableListOf<String>()
        if (manifest.name != name) problems += "the manifest's name is ${manifest.name}"
        val sums =
            manifest.files.map { it.path to it.sha256 } +
                listOfNotNull(manifest.workflow?.bpmn?.run { file to sha256 }) +
                recipe?.let(RecipePiece::files).orEmpty()
        problems += sums.mapNotNull { (path, sum) -> fileProblem(dir, path, sum) }.distinct()
        val bpmn = manifest.workflow?.bpmn?.file
        if (problems.isEmpty() && bpmn != null) {
            val text =
                try {
                    dir.resolve(bpmn).readBytes().decodeToString(throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    refuse("$bpmn is not UTF-8")
                }
            val piece = LoadedPiece(manifest, text)
            problems +=
                processProblems(piece, bpmn) + piece.steps.mapNotNull(::callProblem) +
                piece.steps.mapNotNull { timeoutProblem(it, limited) } + piece.steps.mapNotNull(::retryProblem)
            if (problems.isEmpty()) {
                problems += held.mapNotNull { it.problem(piece) }.distinct()
                problems += listOfNotNull(WorkflowFileCheck.problem(piece, bpmn))
            }
            if (problems.isEmpty()) return piece
        }
        problems += recipe?.let(RecipePiece::problems).orEmpty()
        if (problems.isNotEmpty()) throw BundleInvalidException(problems)
        val statements = recipe?.let(RecipePiece::files).orEmpty().map { it.first }
        return LoadedPiece(
            manifest,
            recipe =
                recipe?.let { r ->
                    RecipePiece(r, statements.associateWith { dir.resolve(it).readBytes().decodeToString() })
                },
        )
    }

    /** The version first, then the binding: what follows them may have another shape in another version. */
    private fun manifest(dir: Path): Pair<PieceManifest, RecipeBody?> {
        val file = dir.resolve(MANIFEST)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) refuse("no manifest.json")
        try {
            val json =
                Json.parseToJsonElement(file.readBytes().decodeToString()) as? JsonObject
                    ?: refuse("manifest.json is not a manifest")
            val version =
                (json["schemaVersion"] as? JsonPrimitive)?.intOrNull ?: refuse("manifest.json has no schemaVersion")
            if (version != PieceManifest.SCHEMA_VERSION) {
                throw OtherVersion(
                    // A version that says no kind has recipes alone.
                    (json["kind"] as? JsonPrimitive)?.contentOrNull ?: PieceManifest.RECIPE,
                    "manifest schemaVersion $version, this Server reads ${PieceManifest.SCHEMA_VERSION}; it is not loaded",
                )
            }
            val workflow = json["workflow"] as? JsonObject
            if ((json["kind"] as? JsonPrimitive)?.contentOrNull == PieceManifest.WORKFLOW) {
                if (workflow == null) refuse("the manifest has no `workflow`")
                val binding = ((workflow["bpmn"] as? JsonObject)?.get("binding") as? JsonPrimitive)?.contentOrNull
                if (binding != null && binding != "${WorkflowFile.BINDING}") {
                    refuse("binding $binding, this Server reads ${WorkflowFile.BINDING}")
                }
                return LENIENT.decodeFromJsonElement<PieceManifest>(json) to null
            }
            val manifest = LENIENT.decodeFromJsonElement<PieceManifest>(JsonObject(json - "workflow"))
            if (manifest.kind != PieceManifest.RECIPE) return manifest to null
            return manifest to LENIENT.decodeFromJsonElement<RecipeBody>(json)
        } catch (e: IllegalArgumentException) {
            refuse("manifest.json is not a manifest (${e.message?.lineSequence()?.first()})")
        }
    }

    private fun fileProblem(
        dir: Path,
        path: String,
        sum: String,
    ): String? {
        val file = dir.resolve(path)
        // No link on the way and no `..` out of the bundle: the stored files have it at the same place.
        val inside =
            Files.isRegularFile(file) &&
                file.toRealPath().startsWith(dir.toRealPath()) &&
                file.toRealPath() == dir.toRealPath().resolve(path).normalize()
        return when {
            !inside -> "$path is missing"
            Fingerprints.sha256(file.readBytes()) != sum -> "$path does not match its sha256"
            else -> null
        }
    }

    /** What a process of the file has that a step can be. */
    private class FileProcess(
        val services: Set<String>,
        val calls: Set<String>,
        val waits: Set<String>,
        /** Every other element the engine would take for a task. */
        val others: Set<String>,
        val ends: Set<String>,
    ) {
        val activities: Set<String> = services + calls
    }

    private fun processProblems(
        piece: LoadedPiece,
        file: String,
    ): List<String> {
        val inFile = processes(checkNotNull(piece.bpmn)) ?: return listOf("$file is not BPMN")
        val problems =
            (inFile.keys - piece.stepsOf.keys).map { "$file has the process $it, which the manifest does not name" } +
                (piece.stepsOf.keys - inFile.keys).map { "$file has no process $it" } +
                // Deployed, it would take the place of the one that performs a recipe asked for by itself.
                (piece.stepsOf.keys intersect WorkflowFileCheck.OWN_PROCESSES).map {
                    "the process $it is the service's own"
                } +
                stepProblems(piece.steps)
        return problems.ifEmpty { inFile.flatMap { (key, process) -> disagreements(piece, key, process) } }
    }

    private fun stepProblems(steps: List<WorkflowStep>): List<String> {
        val (ends, others) = steps.partition { it.kind in WorkflowStep.ENDS }
        return ends.filter { it.id.isNullOrBlank() }.map { "a ${it.kind} has no id" } +
            others.filter { it.name.isNullOrBlank() }.map { "the ${it.kind} at ${it.path} has no name" } +
            others.filter { it.kind !in WorkflowStep.ACTIVITIES }.map {
                "step ${it.name ?: it.path} is of the kind ${it.kind}, which is not known"
            } +
            others
                .mapNotNull { it.name?.ifBlank { null } }
                .groupBy { it }
                .filterValues { it.size > 1 }
                .keys
                .map { "step $it is there twice" }
    }

    /** A run would come to an activity without a step, or never to a step without an activity. */
    private fun disagreements(
        piece: LoadedPiece,
        key: String,
        process: FileProcess,
    ): List<String> =
        piece.stepsOf.getValue(key).mapNotNull {
            when {
                it.kind in WorkflowStep.ENDS && it.id !in process.ends ->
                    "the ${it.kind} ${it.id} has no end event in the process $key"
                it.kind in WorkflowStep.ACTIVITIES && it.name !in process.activities ->
                    "step ${it.name} has no activity in the process $key"
                it.kind in WorkflowStep.ACTIVITIES && (it.kind in WorkflowStep.CALLING) != (it.name in process.calls) ->
                    "the ${it.kind} ${it.name} has an activity of another kind in the process $key"
                it.kind == WorkflowStep.FOR_EACH && "${it.name}$CLOSE" !in process.services ->
                    "the loop ${it.name} has no task ${it.name}$CLOSE in the process $key"
                else -> null
            }
        } +
            process.activities.filterNot { belongs(piece, key, it, it in process.calls) }.map {
                "the process $key has the activity $it, which is no step of the manifest"
            } +
            // Nobody would send what it waits for, and the run would stand still until its deadline.
            process.waits.filterNot { waitsForStep(piece, key, it) }.map {
                "the process $key waits at $it, which belongs to no call that is answered later"
            } +
            process.others.map { "the process $key has the task $it, which is of a kind no step has" }

    /** An activity is a step, the task after a loop, or the one after the wait of a call. */
    private fun belongs(
        piece: LoadedPiece,
        key: String,
        activity: String,
        calls: Boolean,
    ): Boolean {
        if (piece.processes[key]?.containsKey(activity) == true) return true
        val step = piece.stepAt(key, activity) ?: return false
        return !calls && (if (activity.endsWith(CLOSE)) step.kind == WorkflowStep.FOR_EACH else step.mode == "async")
    }

    private fun waitsForStep(
        piece: LoadedPiece,
        key: String,
        task: String,
    ): Boolean {
        val step = piece.processes[key]?.get(task.removeSuffix(WAIT)) ?: return false
        return task.endsWith(WAIT) && step.kind == WorkflowStep.CALL && step.mode == "async"
    }

    private fun processes(bpmn: String): Map<String, FileProcess>? =
        try {
            val root =
                DocumentBuilderFactory
                    .newDefaultNSInstance()
                    .apply {
                        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                        setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                    }.newDocumentBuilder()
                    .apply { setErrorHandler(DefaultHandler()) }
                    .parse(bpmn.byteInputStream())
                    .documentElement
            root.all("process").associate {
                it.getAttribute("id") to
                    FileProcess(
                        services = it.ids("serviceTask"),
                        calls = it.ids("callActivity"),
                        waits = it.ids("receiveTask"),
                        others = OTHER_TASKS.flatMap { task -> it.ids(task) }.toSet(),
                        ends = it.ids("endEvent"),
                    )
            }
        } catch (_: org.xml.sax.SAXException) {
            null
        }

    private fun Element.all(element: String): List<Element> =
        getElementsByTagNameNS(BPMN, element).let { found -> (0 until found.length).map { found.item(it) as Element } }

    private fun Element.ids(element: String): Set<String> = all(element).map { it.getAttribute("id") }.toSet()

    /** A write taken for a read would be sent again after an attempt whose outcome is not known. */
    private fun callProblem(step: WorkflowStep): String? =
        when {
            step.kind != WorkflowStep.CALL -> null
            step.writes == null -> "step ${step.path} does not say whether it writes"
            step.operation.isNullOrBlank() -> "step ${step.path} names no operation"
            step.mode == "async" -> "step ${step.path} is answered later, and this Server makes no such call"
            else -> null
        }

    private fun timeoutProblem(
        step: WorkflowStep,
        limited: Boolean,
    ): String? {
        val timeout = step.timeout ?: return null
        val written = "${timeout.amount.content} ${timeout.unit}"
        val duration = timeout.duration()
        return when {
            duration == null -> "step ${step.path} has a time-out this Server cannot read: $written"
            limited && duration > longestStep ->
                "step ${step.path} may take $written, and the longest step this Server allows is ${longestStep.seconds} s"
            else -> null
        }
    }

    private fun retryProblem(step: WorkflowStep): String? {
        val retry = step.retry ?: return null
        return if (step.sends?.takeIf { it > 0 } == null) {
            "step ${step.path} has a number of sends this Server cannot read: ${retry.content}"
        } else {
            null
        }
    }

    /** A `do` whose process is not there would leave its run entering the step before it until the deadline. */
    private fun callsWithoutProcess(
        pieces: Map<String, LoadedPiece>,
        broken: Set<String>,
    ): List<String> =
        pieces.values.flatMap { piece ->
            piece.steps.filter { it.kind == WorkflowStep.DO }.mapNotNull { step ->
                val called = step.workflow
                val key =
                    called?.let {
                        pieces[it.name]
                            ?.manifest
                            ?.workflow
                            ?.bpmn
                            ?.processKey
                    }
                if (called?.name in broken || (key != null && key == called?.processKey)) {
                    null
                } else {
                    "bundle ${piece.name}: step ${step.path} runs the workflow ${called?.name}, and the commit has " +
                        "none with the process ${called?.processKey}"
                }
            }
        }

    private fun refuse(message: String): Nothing = throw BundleInvalidException(listOf(message))

    private companion object {
        const val MANIFEST = "manifest.json"
        const val BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL"

        /** The task after a loop, and the one that waits for the answer of a call. */
        const val CLOSE = "__close"
        const val WAIT = "__wait"
        val OTHER_TASKS =
            listOf("task", "userTask", "scriptTask", "sendTask", "manualTask", "businessRuleTask")
        val LENIENT =
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
    }
}
