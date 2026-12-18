// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.util.JsonFormat
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.dx.protocol.PackYaml

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.dx.protocol.EngineTypes
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * A loaded domain pack: its feeds as [ProcessingGraph]s over its manifests, against the merged
 * [registry]. [warnings] are what loaded but should be seen (Rule 6 `messages`, the boot log).
 */
class Pack(
    val root: Path,
    val name: String,
    val version: String,
    val registry: TypeRegistry,
    val processors: Map<String, ProcessorDef>,
    val feeds: Map<String, ProcessingGraph>,
    val warnings: List<PackWarning>,
    /** `marts.yaml`'s marts ([Marts]); empty when the pack has none. */
    val marts: List<Mart> = emptyList(),
    val frozenRegistration: RegisterAssetRequest? = null,
)

/**
 * Loads a pack from its root (`docwh.pipeline.pack.path`; in tests `dx.pack.dir`). In order:
 * 1. `pack.yaml` — `name`, `version`, `feeds: {<feed>: [<family>, …]}` (`pack/invalid`, `pack/yaml`);
 * 2. the registry: the engine set (`EngineTypes`) ∪ `types/registry.yaml` (optional; schema-checked as
 *    `registry/schema`), with the model types' schemas from `types/generated/` — checked against `index.json`:
 *    the model's content hash is its `snapshotHash` (`registry/snapshot-mismatch`), each listed file's
 *    sha256 is its row's (`registry/file-hash`), no `*.schema.json` there is unlisted (`registry/unlisted-file`), and
 *    `registry.yaml`'s model types are exactly the index's, with the same tier, unit level, `rendered_from` and
 *    `feeds_records` (`registry/index-mismatch`). A structural type that feeds records is `registry/feeds-records-structural`;
 *    an engine key redeclared (other than `Import.<name>`) is `registry/engine-key`;
 * 3. every `processors/<family>.yaml` ([ManifestLoader]);
 * 4. each feed's [ProcessingGraph];
 * 5. `marts.yaml` (optional; [Marts], `marts/invalid`).
 *
 * The first refusal stops the load ([PackRefusedException]): nothing is half-loaded.
 */
object PackLoader {
    private val NAME = Regex("^[a-z][a-z0-9]*(-[a-z0-9]+)*$")

    fun load(
        root: Path,
        codeVersions: Map<String, String> = emptyMap(),
    ): Pack {
        val packFile = root.resolve("pack.yaml")
        if (!Files.isRegularFile(
                packFile,
            )
        ) {
            throw PackRefusedException("pack/invalid", "pack.yaml", "the pack root $root has no pack.yaml")
        }
        val pack = yamlObject(packFile, "pack.yaml", "pack")
        val name =
            (pack["name"] as? JsonPrimitive)?.takeIf { it.isString && NAME.matches(it.content) }?.content
                ?: throw PackRefusedException(
                    "pack/invalid",
                    "pack.yaml",
                    "name must be a lowercase-hyphenated identifier",
                )
        val version =
            (pack["version"] as? JsonPrimitive)
                ?.takeIf {
                    !it.isString && it.content.toBigIntegerOrNull()?.signum() == 1
                }?.content
                ?: throw PackRefusedException("pack/invalid", "pack.yaml", "version must be an integer ≥ 1")
        val feedsJson = pack["feeds"] as? JsonObject
        if (feedsJson.isNullOrEmpty()) {
            throw PackRefusedException(
                "pack/invalid",
                "pack.yaml",
                "feeds must name at least one feed",
            )
        }
        val feeds =
            feedsJson.mapValues { (feed, families) ->
                if (!NAME.matches(
                        feed,
                    )
                ) {
                    throw PackRefusedException(
                        "pack/invalid",
                        "pack.yaml",
                        "feed '$feed' is not a lowercase-hyphenated identifier",
                    )
                }
                val list = (families as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                if (list.isNullOrEmpty() || list.any { it == null }) {
                    throw PackRefusedException("pack/invalid", "pack.yaml", "feed '$feed' must list family names")
                }
                list.filterNotNull().also { fs ->
                    fs.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.firstOrNull()?.let {
                        throw PackRefusedException("pack/invalid", "pack.yaml", "feed '$feed' names '$it' twice")
                    }
                }
            }

        val registry = registry(root, name, version)
        val warnings = mutableListOf<PackWarning>()
        val dir = root.resolve("processors")
        val files =
            if (Files.isDirectory(dir)) {
                Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".yaml") }.sorted().toList() }
            } else {
                emptyList()
            }
        val defs =
            files
                .map {
                    ManifestLoader.load(
                        root,
                        it,
                        registry,
                        codeVersions,
                        warnings,
                    )
                }.associateBy { it.family }
        val graphs = feeds.mapValues { (feed, families) -> ProcessingGraph.of(feed, families, defs, registry) }
        val martsFile = root.resolve("marts.yaml")
        val marts =
            if (Files.isRegularFile(
                    martsFile,
                )
            ) {
                Marts.of(yamlObject(martsFile, "marts.yaml", "marts"), defs, feeds.values.flatten().toSet())
            } else {
                emptyList()
            }
        val frozenRegistration = frozenRegistration(root, pack["frozen_registration"], feeds.keys)
        return Pack(root, name, version, registry, defs, graphs, warnings, marts, frozenRegistration)
    }

    private fun frozenRegistration(
        root: Path,
        enabled: JsonElement?,
        feeds: Set<String>,
    ): RegisterAssetRequest? {
        if (enabled == null || enabled == JsonPrimitive(false)) return null
        if (enabled != JsonPrimitive(true)) {
            throw PackRefusedException("pack/frozen-registration", "pack.yaml", "frozen_registration must be boolean")
        }
        val file = "frozen-registration.json"
        val path = root.resolve(file)
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw PackRefusedException("pack/frozen-registration", file, "an inline registration fixture is required")
        }
        val builder = RegisterAssetRequest.newBuilder()
        try {
            JsonFormat.parser().merge(Files.readString(path), builder)
        } catch (_: InvalidProtocolBufferException) {
            throw PackRefusedException("pack/frozen-registration", file, "invalid registration fixture JSON")
        }
        val fixture = builder.build()
        val document = fixture.document
        if (!fixture.hasDocument() ||
            document.documentId.isBlank() ||
            document.version.isBlank() ||
            document.context.martsCount != 1 ||
            document.feed != feeds.singleOrNull() ||
            fixture.content.isEmpty ||
            fixture.contentRef.isNotEmpty()
        ) {
            throw PackRefusedException(
                "pack/frozen-registration",
                file,
                "expected one fully scoped inline registration",
            )
        }
        return fixture
    }

    private fun registry(
        root: Path,
        packName: String,
        packVersion: String,
    ): TypeRegistry {
        val engine =
            EngineTypes.load().map {
                RegistryType(it.key, TypeTier.STRUCTURAL, it.unitLevel, it.feedsRecords, it.schemaJson, engine = true)
            }
        val engineKeys = engine.map { it.key }.toSet()
        val types = root.resolve("types")
        val registryFile = types.resolve("registry.yaml")
        val declared =
            if (Files.isRegularFile(registryFile)) {
                val doc = yamlObject(registryFile, "types/registry.yaml", "registry")
                (doc["types"] as? JsonArray)?.forEach { t ->
                    val o = t as? JsonObject ?: return@forEach
                    if (o.str("tier") == "structural" && (o["feeds_records"] as? JsonPrimitive)?.content == "true") {
                        throw PackRefusedException(
                            "registry/feeds-records-structural",
                            "types/registry.yaml",
                            "${o.str("key")} is structural: only a model type feeds records (DX-D8)",
                        )
                    }
                }
                PackSchemas.violations(PackSchemas.typeRegistry, doc).firstOrNull()?.let { v ->
                    throw PackRefusedException(
                        "registry/schema",
                        "types/registry.yaml",
                        "${v.pointer.ifEmpty { "/" }}: ${v.message}",
                    )
                }
                doc.getValue("types").let { it as JsonArray }.map { it.jsonObject }
            } else {
                emptyList()
            }
        val seen = mutableSetOf<String>()
        for (t in declared) {
            val key = t.str("key")!!
            if (!seen.add(
                    key,
                )
            ) {
                throw PackRefusedException("registry/schema", "types/registry.yaml", "$key is declared twice")
            }
            if (key in
                engineKeys
            ) {
                throw PackRefusedException(
                    "registry/engine-key",
                    "types/registry.yaml",
                    "$key is an engine type: a pack extends the engine registry, never overrides it",
                )
            }
        }
        val generated = generatedSchemas(root, declared.filter { it.str("tier") == "model" })
        val pack =
            declared.map { t ->
                val key = t.str("key")!!
                val model = t.str("tier") == "model"
                val schema =
                    if (model) {
                        generated.getValue(key)
                    } else {
                        structuralSchema(root, types, t.str("schema")!!, key)
                    }
                RegistryType(
                    key = key,
                    tier = if (model) TypeTier.MODEL else TypeTier.STRUCTURAL,
                    unitLevel = t.str("unit_level")!!,
                    feedsRecords = (t["feeds_records"] as? JsonPrimitive)?.content == "true",
                    schemaJson = schema,
                    engine = false,
                )
            }
        val all = engine + pack
        return TypeRegistry(TypeRegistry.versionOf(packName, packVersion, all), all)
    }

    /** The model types' schemas, after the pack's `index.json` checks. */
    private fun generatedSchemas(
        root: Path,
        models: List<JsonObject>,
    ): Map<String, String> {
        val dir = root.resolve("types/generated")
        val indexFile = dir.resolve("index.json")
        if (!Files.isRegularFile(indexFile)) {
            if (models.isEmpty()) return emptyMap()
            throw PackRefusedException(
                "registry/index-mismatch",
                "types/generated/index.json",
                "the registry declares model types but the pack has no rendered index",
            )
        }
        val rel = "types/generated/index.json"
        val index =
            try {
                Json.parseToJsonElement(Files.readString(indexFile)).jsonObject
            } catch (e: Exception) {
                throw PackRefusedException(
                    "registry/index-mismatch",
                    rel,
                    "not a JSON object: ${e.message?.lineSequence()?.first()}",
                )
            }
        val snapshot = (index["snapshotHash"] as? JsonPrimitive)?.content
        val model = root.resolve("model")
        val actual = if (Files.isDirectory(model)) ModelContentHash.of(model) else null
        if (snapshot == null || snapshot != actual) {
            throw PackRefusedException(
                "registry/snapshot-mismatch",
                rel,
                "snapshotHash $snapshot is not the content hash of model/ ($actual): re-run render-types",
            )
        }
        val rows = (index["types"] as? JsonArray)?.map { it.jsonObject }.orEmpty()
        val listed = mutableSetOf<String>()
        val schemas = mutableMapOf<String, String>()
        for (row in rows) {
            val file =
                row.str("file") ?: throw PackRefusedException("registry/index-mismatch", rel, "a row names no file")
            val path = dir.resolve(file).normalize()
            if (path.parent != dir.normalize() || Files.isSymbolicLink(path)) {
                throw PackRefusedException("registry/file-outside-pack", rel, "$file is not a file of types/generated/")
            }
            if (!listed.add(file)) throw PackRefusedException("registry/index-mismatch", rel, "$file is listed twice")
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw PackRefusedException(
                    "registry/file-hash",
                    "types/generated/$file",
                    "listed in index.json but missing",
                )
            }
            val bytes = Files.readAllBytes(path)
            if (ModelContentHash.sha256(bytes) != row.str("sha256")) {
                throw PackRefusedException(
                    "registry/file-hash",
                    "types/generated/$file",
                    "its sha256 is not index.json's: re-run render-types",
                )
            }
            val key = row.str("key") ?: throw PackRefusedException("registry/index-mismatch", rel, "$file has no key")
            if (schemas.put(key, String(bytes, Charsets.UTF_8)) != null) {
                throw PackRefusedException("registry/index-mismatch", rel, "$key is listed twice")
            }
        }
        Files
            .list(dir)
            .use { s ->
                s
                    .map { it.fileName.toString() }
                    .filter { it.endsWith(".schema.json") }
                    .sorted()
                    .toList()
            }.firstOrNull { it !in listed }
            ?.let {
                throw PackRefusedException(
                    "registry/unlisted-file",
                    "types/generated/$it",
                    "not listed in index.json",
                )
            }

        val byKey = rows.associateBy { it.str("key")!! }
        val declaredKeys = models.map { it.str("key")!! }.toSet()
        (byKey.keys - declaredKeys).firstOrNull()?.let {
            throw PackRefusedException(
                "registry/index-mismatch",
                "types/registry.yaml",
                "$it is rendered (index.json) but not declared",
            )
        }
        for (m in models) {
            val key = m.str("key")!!
            val row =
                byKey[key]
                    ?: throw PackRefusedException(
                        "registry/index-mismatch",
                        "types/registry.yaml",
                        "$key is declared but not rendered (index.json)",
                    )
            // index.json still says feedsGold (ttr-core's renderer); registry.yaml says feeds_records.
            val rowFeeds = ((row["feedsRecords"] ?: row["feedsGold"]) as? JsonPrimitive)?.content == "true"
            val mismatch =
                listOfNotNull(
                    "tier".takeIf { row.str("tier") != "model" },
                    "unit_level".takeIf { row.str("unitLevel") != m.str("unit_level") },
                    "feeds_records".takeIf { rowFeeds != ((m["feeds_records"] as? JsonPrimitive)?.content == "true") },
                    "rendered_from".takeIf { row["renderedFrom"] != m["rendered_from"] },
                )
            if (mismatch.isNotEmpty()) {
                throw PackRefusedException(
                    "registry/index-mismatch",
                    "types/registry.yaml",
                    "$key: ${mismatch.joinToString()} differ from index.json",
                )
            }
        }
        return schemas
    }

    private fun structuralSchema(
        root: Path,
        types: Path,
        schema: String,
        key: String,
    ): String {
        val file = types.resolve(schema).normalize()
        val rel = root.relativize(file).joinToString("/")
        if (!file.startsWith(types.normalize()) ||
            !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
            !file.toRealPath().startsWith(types.toRealPath())
        ) {
            throw PackRefusedException(
                "registry/schema",
                "types/registry.yaml",
                "$key names $schema, which is not a file of types/ (a symlink is not)",
            )
        }
        val text = Files.readString(file)
        try {
            PackSchemas.compileText(text)
        } catch (e: IllegalArgumentException) {
            throw PackRefusedException("registry/schema", rel, e.message ?: "not a schema")
        }
        return text
    }

    private fun yamlObject(
        file: Path,
        rel: String,
        prefix: String,
    ): JsonObject {
        val text =
            try {
                Files.readString(file)
            } catch (e: CharacterCodingException) {
                throw PackRefusedException("$prefix/yaml", rel, "not UTF-8")
            }
        val json =
            try {
                PackYaml.read(text)
            } catch (e: PackYaml.YamlReadException) {
                throw PackRefusedException("$prefix/yaml", rel, e.message ?: "unreadable")
            }
        return json as? JsonObject
            ?: throw PackRefusedException(
                if (prefix ==
                    "pack"
                ) {
                    "pack/invalid"
                } else {
                    "$prefix/schema"
                },
                rel,
                "not a mapping",
            )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)
            ?.takeIf {
                it !is JsonNull &&
                    it.isString
            }?.content
}
