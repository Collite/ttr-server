// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.GrantWho
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.RunAsRef
import org.tatrman.ttr.metadata.model.WorldDeployment
import org.tatrman.ttr.metadata.model.WorldGrant
import org.tatrman.ttr.metadata.model.WorldSchema
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.Reference
import org.tatrman.ttr.parser.model.SourceLocation
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * The programs, and per world their grants and deployments, of `automation/programs.json`. The grammar has no text for
 * them any more; what evaluates a recipe still runs by them and is specified on them.
 */
object ProgramData {
    const val FILE = "programs.json"
    private const val PACKAGE = "hartland.automation"

    fun addTo(
        automationRoot: Path,
        model: Model,
    ): Model {
        val file = automationRoot.resolve(FILE)
        if (!file.isRegularFile()) return model
        val data = Json.parseToJsonElement(file.readText()).jsonObject
        val automation = model.schemas["automation"] as? AutomationSchema ?: AutomationSchema()
        val programs = data.obj("programs").map { (name, value) -> program(name, value.jsonObject) }
        val worlds = model.schemas["world"] as? WorldSchema ?: WorldSchema()
        val declared = data.obj("worlds")
        return model.copy(
            schemas =
                model.schemas +
                    mapOf(
                        "automation" to
                            automation.copy(objects = automation.objects + programs.associateBy { it.qname }),
                        "world" to
                            worlds.copy(
                                worlds =
                                    worlds.worlds.mapValues { (_, world) ->
                                        val own = declared[world.qname.name]?.jsonObject ?: return@mapValues world
                                        world.copy(
                                            grants =
                                                own["grants"]?.jsonArray.orEmpty().mapIndexed { i, grant ->
                                                    grant(world.qname.name, i + 1, grant.jsonObject)
                                                },
                                            deployments =
                                                own.obj("deployments").map { (name, value) ->
                                                    deployment(world.qname.name, name, value.jsonObject)
                                                },
                                        )
                                    },
                            ),
                    ),
        )
    }

    private fun program(
        name: String,
        body: JsonObject,
    ): AutomationProgram {
        val q = FileBasedSource.qname("automation", "program", name, PACKAGE)
        return AutomationProgram(
            FileBasedSource.idFor("automation.program", q),
            q,
            properties = properties(body),
            recipe = body.text("recipe"),
            port = body.text("port"),
            mode = body.text("mode"),
            asOf = body.text("as_of"),
        )
    }

    private fun grant(
        world: String,
        number: Int,
        body: JsonObject,
    ): WorldGrant {
        val q = FileBasedSource.qname("world", world, "grant#$number", "hartland.worlds")
        val who = body.text("who")!!
        return WorldGrant(
            FileBasedSource.idFor("grant", q),
            q,
            who =
                when {
                    who == "*" -> GrantWho.Anyone
                    who.startsWith("role.") -> GrantWho.Role(who.removePrefix("role."))
                    who.startsWith("user.") -> GrantWho.User(who.removePrefix("user."))
                    else -> GrantWho.Identity(who.removePrefix("identity."))
                },
            program = body.text("program").takeIf { it != "*" },
            runAs = runAs(body.text("as")!!),
        )
    }

    private fun deployment(
        world: String,
        name: String,
        body: JsonObject,
    ): WorldDeployment {
        val q = FileBasedSource.qname("world", world, name, "hartland.worlds")

        fun flag(
            key: String,
            otherwise: Boolean = false,
        ) = body[key]?.jsonPrimitive?.booleanOrNull ?: otherwise
        return WorldDeployment(
            FileBasedSource.idFor("deployment", q),
            q,
            program = body.text("program")!!,
            target = body.text("target")!!,
            runAs = runAs(body.text("run_as")!!),
            dryRun = flag("dry_run"),
            enabled = flag("enabled", true),
            debug = flag("debug"),
            ungoverned = flag("ungoverned"),
            granularity = body.text("granularity"),
            properties = properties(body),
        )
    }

    private fun runAs(text: String): RunAsRef =
        when (text) {
            "caller" -> RunAsRef.Caller
            "author" -> RunAsRef.Author
            else -> RunAsRef.Identity(text.removePrefix("identity."))
        }

    private fun properties(body: JsonObject): List<Pair<String, AutoValue>> =
        body.map { (key, value) ->
            val flag = value.jsonPrimitive.booleanOrNull
            key to
                if (flag != null && !value.jsonPrimitive.isString) {
                    AutoValue.Bool(flag, SourceLocation.UNKNOWN)
                } else {
                    val ref = Reference(value.jsonPrimitive.content)
                    AutoValue.Id(ref, ref.parts, SourceLocation.UNKNOWN)
                }
        }

    private fun JsonObject.obj(key: String): Map<String, JsonElement> = this[key]?.jsonObject.orEmpty()

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
}
