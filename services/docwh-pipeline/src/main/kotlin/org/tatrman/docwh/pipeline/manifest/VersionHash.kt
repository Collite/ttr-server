// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.dx.protocol.CanonicalJson
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Arrays

/** A pack that loads but carries something an operator should see (Rule 6 `messages`, the boot log). */
data class PackWarning(
    val code: String,
    val file: String,
    val message: String,
)

/**
 * A processor's version hash (C-11: the hash of what can change its output): `sha256:` over the canonical JSON
 * (dx-protocol `CanonicalJson`) of
 * `{family, version, kind, graph, engine, postConditions, codeVersion, files}` where
 * - `graph` and `engine` are the parsed manifest's (a YAML reformat is not a version; a changed `consumes`, `unit`
 *   or `when` is, since it changes what the processor reads);
 * - `codeVersion` is the deployed image tag of the manifest's host (`docwh.pipeline.hosts.<host>.code-version`): **a worker image bump is a version bump of every family it hosts**;
 * - `files` maps every pack file the engine block names to its sha256 — `prompt`, `schema`, `rules`, `mapping`,
 *   `gazetteers[]`, a `pack:chunkers/<module>.py#<class>` strategy's module, and the `few_shots.golden_set`
 *   directory `golden/<set>/` file by file (the few-shot examples are drawn from it). A named file the pack lacks is
 *   `null` in the map and a `manifest/missing-file` [PackWarning] (the PX pack carries no compile prompts yet), so the
 *   hash changes when it arrives. A path outside the pack root is refused `manifest/file-outside-pack`.
 *
 * `budget`, `measurement`, `privacy`, `role`, `mirror_of` and `description` are left out: they change how a run is
 * bounded, judged or shown, not what it produces.
 */
object VersionHash {
    private val CODE_POINT_ORDER: Comparator<String> =
        Comparator { a, b -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray()) }

    fun of(
        m: ProcessorManifest,
        packRoot: Path,
        codeVersions: Map<String, String>,
        warnings: MutableList<PackWarning>,
    ): String {
        val files = sortedMapOf<String, JsonElement>(CODE_POINT_ORDER)
        for (path in namedFiles(m.engine)) {
            if (path.endsWith("/")) {
                val dir = inside(packRoot, path.removeSuffix("/"), m.file)
                if (!Files.isDirectory(dir)) {
                    files[path] = JsonNull
                    warnings +=
                        PackWarning(
                            "manifest/missing-file",
                            m.file,
                            "the engine block names $path, which the pack lacks",
                        )
                    continue
                }
                Files.walk(dir).use { s ->
                    s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.forEach {
                        files[packRoot.relativize(it).joinToString("/")] =
                            JsonPrimitive(ModelContentHash.sha256(Files.readAllBytes(it)))
                    }
                }
            } else {
                val f = inside(packRoot, path, m.file)
                if (Files.isRegularFile(f)) {
                    files[path] = JsonPrimitive(ModelContentHash.sha256(Files.readAllBytes(f)))
                } else {
                    files[path] = JsonNull
                    warnings +=
                        PackWarning(
                            "manifest/missing-file",
                            m.file,
                            "the engine block names $path, which the pack lacks",
                        )
                }
            }
        }
        val input =
            JsonObject(
                mapOf(
                    "family" to m.document.getValue("family"),
                    "version" to m.document.getValue("version"),
                    "kind" to m.document.getValue("kind"),
                    "graph" to m.document.getValue("graph"),
                    "engine" to m.engine,
                    "postConditions" to JsonArray(m.postConditions.map { JsonPrimitive(it) }),
                    "codeVersion" to JsonPrimitive(codeVersions[m.host].orEmpty()),
                    "files" to JsonObject(files),
                ),
            )
        return "sha256:" + ModelContentHash.sha256(CanonicalJson.print(input).toByteArray(Charsets.UTF_8))
    }

    /** The pack paths [engine] names, in the order met; a directory ends with `/`. */
    internal fun namedFiles(engine: JsonObject): List<String> =
        buildList {
            for (key in listOf("prompt", "schema", "rules", "mapping")) {
                (engine[key] as? JsonPrimitive)?.takeIf { it.isString }?.let { add(it.content) }
            }
            (engine["gazetteers"] as? JsonArray)?.forEach { g ->
                (g as? JsonPrimitive)?.takeIf { it.isString }?.let { add(it.content) }
            }
            (engine["strategy"] as? JsonPrimitive)?.content?.takeIf { it.startsWith("pack:") }?.let {
                add(it.removePrefix("pack:").substringBefore('#'))
            }
            ((engine["few_shots"] as? JsonObject)?.get("golden_set") as? JsonPrimitive)?.takeIf { it.isString }?.let {
                add("golden/${it.content}/")
            }
        }.distinct()

    /** [path] resolved under [packRoot]; refused when it leaves the root, as written or through a link. */
    private fun inside(
        packRoot: Path,
        path: String,
        file: String,
    ): Path {
        val root = packRoot.toAbsolutePath().normalize()
        val target = root.resolve(path).normalize()
        val escapes = Path.of(path).isAbsolute || !target.startsWith(root) || path.isEmpty()
        val real = if (Files.exists(target)) target.toRealPath() else null
        if (escapes || (real != null && !real.startsWith(root.toRealPath()))) {
            throw PackRefusedException(
                "manifest/file-outside-pack",
                file,
                "the engine block names $path, outside the pack",
            )
        }
        return target
    }
}
