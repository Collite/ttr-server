// SPDX-License-Identifier: Apache-2.0 AND MIT
package org.tatrman.dx.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.AbstractConstruct
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.MarkedYAMLException
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.representer.Representer
import org.yaml.snakeyaml.resolver.Resolver
import java.math.BigInteger
import java.util.regex.Pattern

/**
 * The reader for authored pack YAML (`pack.yaml`, `types/registry.yaml`, `processors/<family>.yaml`). docproc reads the same
 * manifest text with PyYAML's `safe_load` (`Processor.manifest_yaml`), so a scalar must get the type PyYAML
 * gives it, or the two hosts validate different documents: SnakeYAML is a port of PyYAML, and [PyYamlResolver] puts
 * back PyYAML's implicit resolvers where SnakeYAML's differ (SnakeYAML reads `1e3` as a float, PyYAML as a string).
 * YAML 1.1 therefore holds on both sides: `on`/`off`/`yes`/`no` are booleans, `010` is 8.
 *
 * Stricter than PyYAML where PyYAML's answer is not JSON or is an accident: a duplicate key (PyYAML keeps the last), a
 * non-string mapping key, an unquoted date (PyYAML makes it a `date`), `.nan`/`.inf`, `!!binary`/`!!set`/`!!pairs`,
 * `!!omap` (SnakeYAML builds an ordered map, PyYAML a list of pairs — the two hosts would read two documents) and
 * any other tag are refused. Refusing at the manager is the safe side: a manifest docwh-pipeline refuses never reaches
 * docproc. Aliases are expanded as PyYAML expands them, within SnakeYAML's alias and nesting limits.
 */
object PackYaml {
    class YamlReadException(
        message: String,
    ) : RuntimeException(message)

    /** [text] as JSON; throws [YamlReadException] with the reason. */
    fun read(text: String): JsonElement {
        val options =
            LoaderOptions().apply {
                isAllowDuplicateKeys = false
                maxAliasesForCollections = 50
                nestingDepthLimit = 50
            }
        val yaml =
            Yaml(StrictConstructor(options), Representer(DumperOptions()), DumperOptions(), options, PyYamlResolver())
        val value =
            try {
                yaml.load<Any?>(text)
            } catch (e: MarkedYAMLException) {
                val line = e.problemMark?.let { " (line ${it.line + 1})" }.orEmpty()
                throw YamlReadException(
                    (e.problem ?: e.message?.lineSequence()?.first() ?: e.javaClass.simpleName) + line,
                )
            } catch (e: YAMLException) {
                throw YamlReadException(e.message?.lineSequence()?.first() ?: e.javaClass.simpleName)
            } catch (e: StackOverflowError) {
                throw YamlReadException("nested too deep")
            }
        return toJson(value, "")
    }

    private fun toJson(
        v: Any?,
        at: String,
    ): JsonElement =
        when (v) {
            null -> JsonNull
            is String -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            is Int, is Long, is BigInteger -> JsonPrimitive(v as Number)
            is Double ->
                if (v.isFinite()) JsonPrimitive(v) else throw YamlReadException("${where(at)}$v is not a JSON number")
            is Map<*, *> ->
                JsonObject(
                    v.entries.associate { (k, value) ->
                        val key = k as? String ?: throw YamlReadException("${where(at)}the key $k is not a string")
                        key to toJson(value, "$at/$key")
                    },
                )
            is List<*> -> JsonArray(v.mapIndexed { i, item -> toJson(item, "$at/$i") })
            is java.util.Date -> throw YamlReadException("${where(at)}an unquoted date or time: quote it")
            else -> throw YamlReadException("${where(at)}a ${v.javaClass.simpleName} is not JSON")
        }

    private fun where(at: String) = if (at.isEmpty()) "" else "$at: "

    /** [SafeConstructor] with `!!omap` refused: what it builds is an object here and a list of pairs in PyYAML. */
    private class StrictConstructor(
        options: LoaderOptions,
    ) : SafeConstructor(options) {
        init {
            yamlConstructors[Tag.OMAP] =
                object : AbstractConstruct() {
                    override fun construct(node: Node): Any = throw YAMLException("!!omap is not JSON")
                }
        }
    }

    /**
     * PyYAML 6's implicit resolvers (`yaml/resolver.py`), in its order: the first pattern registered for a scalar's
     * first character that matches wins. Differences from SnakeYAML's: a float needs a dot and a signed exponent,
     * `0b`/`0x`/octal take no leading underscore rule. The patterns are PyYAML's verbose regexes with the
     * whitespace removed.
     */
    private class PyYamlResolver : Resolver() {
        override fun addImplicitResolvers() {
            add(
                Tag.BOOL,
                "^(?:yes|Yes|YES|no|No|NO|true|True|TRUE|false|False|FALSE|on|On|ON|off|Off|OFF)$",
                "yYnNtTfFoO",
            )
            add(
                Tag.FLOAT,
                "^(?:[-+]?(?:[0-9][0-9_]*)\\.[0-9_]*(?:[eE][-+][0-9]+)?|\\.[0-9][0-9_]*(?:[eE][-+][0-9]+)?" +
                    "|[-+]?[0-9][0-9_]*(?::[0-5]?[0-9])+\\.[0-9_]*|[-+]?\\.(?:inf|Inf|INF)|\\.(?:nan|NaN|NAN))$",
                "-+0123456789.",
            )
            add(
                Tag.INT,
                "^(?:[-+]?0b[0-1_]+|[-+]?0[0-7_]+|[-+]?(?:0|[1-9][0-9_]*)|[-+]?0x[0-9a-fA-F_]+" +
                    "|[-+]?[1-9][0-9_]*(?::[0-5]?[0-9])+)$",
                "-+0123456789",
            )
            add(Tag.MERGE, "^(?:<<)$", "<")
            add(Tag.NULL, "^(?:~|null|Null|NULL|)$", "~nN")
            addImplicitResolver(Tag.NULL, Pattern.compile("^(?:~|null|Null|NULL|)$"), null, Int.MAX_VALUE)
            add(
                Tag.TIMESTAMP,
                "^(?:[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]|[0-9][0-9][0-9][0-9]-[0-9][0-9]?-[0-9][0-9]?" +
                    "(?:[Tt]|[ \\t]+)[0-9][0-9]?:[0-9][0-9]:[0-9][0-9](?:\\.[0-9]*)?" +
                    "(?:[ \\t]*(?:Z|[-+][0-9][0-9]?(?::[0-9][0-9])?))?)$",
                "0123456789",
            )
            add(Tag("tag:yaml.org,2002:value"), "^(?:=)$", "=")
        }

        private fun add(
            tag: Tag,
            regex: String,
            first: String,
        ) = addImplicitResolver(tag, Pattern.compile(regex), first, Int.MAX_VALUE)
    }
}
