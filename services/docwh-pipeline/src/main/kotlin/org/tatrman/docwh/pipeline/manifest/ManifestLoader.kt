// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import org.tatrman.dx.protocol.PackYaml

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path

/**
 * A manifest resolved against the pack's registry: its [consumes]/[produces] as [TypeRef]s, its parsed `when:`
 * [predicate] and the types that predicate reads ([whenTypes] — the planner waits for their producers), and
 * its [versionHash] ([VersionHash]).
 */
class ProcessorDef(
    val manifest: ProcessorManifest,
    val versionHash: String,
    val consumes: List<TypeRef>,
    val produces: List<TypeRef>,
    val unitType: TypeRef?,
    val predicate: WhenPredicate,
    val whenTypes: List<TypeRef>,
) {
    val family: String get() = manifest.family
    val role: String get() = manifest.role
    val host: String get() = manifest.host

    /** Whether this family re-emits a type it reads (`link-mentions` refines `Mention[item]`). */
    fun refines(ref: TypeRef): Boolean = consumes.any { c -> c.overlaps(ref) && produces.any { p -> p.overlaps(c) } }
}

/**
 * Reads and checks one `processors/<family>.yaml`. The rules, each refused with its slug and
 * the file named (a [PackRefusedException]); the specific ones run before the schema, so a bad `kind` says
 * `manifest/unknown-kind`, not a schema enum message:
 * - `manifest/yaml` — not readable as YAML ([PackYaml]: PyYAML's typing, no duplicate keys, no dates);
 * - `manifest/unknown-kind`, `manifest/unknown-host` — not in the kind/host vocabulary. `host:` is required although
 *   the schema lets it go: docproc reads `manifest["host"]` from the served text (its `KindRegistry.manifest`);
 * - `manifest/schema` — a violation of the shared `processor-manifest.schema.json`, with its JSON pointer;
 * - `manifest/family-stem` — `family` is not the file's stem;
 * - `manifest/host-mismatch` — a `host:` that contradicts [KindHosts]. The only legal deviation is the
 *   schema's own: `chunk` with `semantic`/`summary-prefix` on `docproc-llm`. There is no `host_override`
 *   key: the shared schema has none (`additionalProperties: false`), and docproc validates the same file;
 * - `manifest/budget-required` — a hosted manifest without `budget.timeout_s` and `budget.retries` (the work item's
 *   visibility timeout and the retry bound; docproc refuses the same);
 * - `manifest/unknown-type` — a `consumes`/`produces`/`unit: annotation[…]` key the merged registry lacks, or a
 *   producer-bound selector in `produces` (a producer writes the bare type);
 * - `when/parse` — the predicate does not parse (position + what was expected), `when/unknown-type` — it reads a
 *   type the registry lacks.
 */
object ManifestLoader {
    fun load(
        packRoot: Path,
        file: Path,
        registry: TypeRegistry,
        codeVersions: Map<String, String>,
        warnings: MutableList<PackWarning>,
    ): ProcessorDef {
        val rel = packRoot.relativize(file).joinToString("/")
        val text =
            try {
                Files.readString(file)
            } catch (e: CharacterCodingException) {
                throw PackRefusedException("manifest/yaml", rel, "not UTF-8")
            }
        val document =
            try {
                PackYaml.read(text)
            } catch (e: PackYaml.YamlReadException) {
                throw PackRefusedException("manifest/yaml", rel, e.message ?: "unreadable")
            } as? JsonObject ?: throw PackRefusedException("manifest/schema", rel, "a manifest is a mapping")

        val kind = (document["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (kind != null && kind !in KindHosts.KINDS) {
            throw PackRefusedException("manifest/unknown-kind", rel, "kind '$kind' is not one of ${KindHosts.KINDS}")
        }
        val hostValue = document["host"]
        val host = (hostValue as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (hostValue == null && kind != null && kind != KindHosts.RERANK) {
            throw PackRefusedException(
                "manifest/unknown-host",
                rel,
                "host is required (docproc reads it from the served manifest); kind $kind runs on ${KindHosts.hostOf(
                    kind,
                    document,
                )}",
            )
        }
        if (host != null && host !in KindHosts.HOSTS) {
            throw PackRefusedException("manifest/unknown-host", rel, "host '$host' is not one of ${KindHosts.HOSTS}")
        }
        PackSchemas.violations(PackSchemas.manifest, document).firstOrNull()?.let { v ->
            throw PackRefusedException("manifest/schema", rel, "${v.pointer.ifEmpty { "/" }}: ${v.message}")
        }
        val manifest = ProcessorManifest.of(rel, document, text)
        val stem = file.fileName.toString().removeSuffix(".yaml")
        if (manifest.family != stem) {
            throw PackRefusedException(
                "manifest/family-stem",
                rel,
                "family '${manifest.family}' is not the file stem '$stem'",
            )
        }
        if (manifest.kind != KindHosts.RERANK) {
            val expected = KindHosts.hostOf(manifest.kind, document)
            if (manifest.host != expected) {
                throw PackRefusedException(
                    "manifest/host-mismatch",
                    rel,
                    "kind ${manifest.kind} runs on $expected, not ${manifest.host}",
                )
            }
            if (manifest.budget == null) {
                throw PackRefusedException(
                    "manifest/budget-required",
                    rel,
                    "budget.timeout_s and budget.retries are required",
                )
            }
        }
        // a compile's pages carry no run: compiled per subject, each live round of the subject would leave its own
        // pages, and nothing can retire them
        if (manifest.kind == "compile" && manifest.graph.unit != "document") {
            throw PackRefusedException(
                "manifest/compile-unit",
                rel,
                "a compile runs per document, not at unit '${manifest.graph.unit}': its pages carry no run, so each " +
                    "live round of a subject would leave its own pages and nothing can retire them; compile at " +
                    "unit: document",
            )
        }

        fun resolve(
            written: String,
            where: String,
        ): TypeRef =
            registry.resolve(written)
                ?: throw PackRefusedException(
                    "manifest/unknown-type",
                    rel,
                    "$where '$written' is not in registry ${registry.version}",
                )

        val consumes = manifest.graph.consumes.map { resolve(it, "consumes") }
        val produces =
            manifest.graph.produces.map { written ->
                resolve(written, "produces").also {
                    if (it.byProducer && it.selector != null) {
                        throw PackRefusedException(
                            "manifest/unknown-type",
                            rel,
                            "produces '$written': a ${it.name} selector names its producer; a producer writes '${it.name}'",
                        )
                    }
                }
            }
        val unitType =
            ANNOTATION_UNIT.matchEntire(manifest.graph.unit)?.let { resolve(it.groupValues[1], "unit: annotation") }
        val predicate =
            try {
                WhenPredicate.parse(manifest.graph.whenExpr)
            } catch (e: PredicateSyntaxException) {
                throw PackRefusedException(
                    "when/parse",
                    rel,
                    "'${manifest.graph.whenExpr}' at ${e.position}: expected ${e.expected} (${e.code})",
                )
            }
        val whenTypes =
            predicate.referencedNames.map { name ->
                registry.resolveField(name)
                    ?: throw PackRefusedException(
                        "when/unknown-type",
                        rel,
                        "'$name' in when '${manifest.graph.whenExpr}' names no type of registry ${registry.version}",
                    )
            }
        val hash = VersionHash.of(manifest, packRoot, codeVersions, warnings)
        return ProcessorDef(manifest, hash, consumes, produces, unitType, predicate, whenTypes)
    }

    private val ANNOTATION_UNIT = Regex("annotation\\[(.+)]")
}

/**
 * The kind → host table: `split`, `embed`, `compile` run in docwh-pipeline
 * (`pipeline`); the deterministic kinds in docproc; the LLM kinds in docproc-llm. `chunk` is docproc's, except the
 * paid strategies `semantic` and `summary-prefix`. `rerank` is a retrieval-time slot, never a step.
 */
object KindHosts {
    const val PIPELINE = "pipeline"
    const val DOCPROC = "docproc"
    const val DOCPROC_LLM = "docproc-llm"
    const val RERANK = "rerank"

    val HOSTS: List<String> = listOf(PIPELINE, DOCPROC, DOCPROC_LLM)

    private val TABLE: Map<String, String> =
        listOf("split", "embed", "compile").associateWith { PIPELINE } +
            listOf("chunk", "classify", "nlp-pipeline", "link", "rule", "import", "diff", "lemmatize", "record-etl")
                .associateWith { DOCPROC } +
            listOf("llm-extract", "llm-classify", "link-pick", "decide").associateWith { DOCPROC_LLM }

    val KINDS: List<String> = TABLE.keys.toList() + RERANK

    private val LLM_CHUNKERS = setOf("semantic", "summary-prefix")

    fun hostOf(
        kind: String,
        document: JsonObject,
    ): String {
        if (kind == "chunk") {
            val strategy = ((document["engine"] as? JsonObject)?.get("strategy") as? JsonPrimitive)?.content
            if (strategy in LLM_CHUNKERS) return DOCPROC_LLM
        }
        return TABLE.getValue(kind)
    }
}
