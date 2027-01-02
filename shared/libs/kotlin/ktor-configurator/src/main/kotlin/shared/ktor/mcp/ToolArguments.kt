// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A wrong argument, in words its sender can act on. [safeMcpTool] answers it with `INVALID_ARGUMENT` and [message]
 * as it is, where any other exception is an [UnexpectedError]. So [message] names the argument and what it must be, and
 * nothing of the service behind the tool.
 */
class ToolArgumentException(
    override val message: String,
) : IllegalArgumentException(message)

/** The argument [key] as text, a number or a truth value as it is written; null when it is absent or `null`. */
fun JsonObject?.singleArg(key: String): String? = this?.get(key)?.single(key)

/** The argument [key] as a whole number, written as a number or as text; null when it is absent or `null`. */
fun JsonObject?.wholeNumberArg(key: String): Int? =
    singleArg(key)?.let { it.toIntOrNull() ?: throw ToolArgumentException("$key must be a whole number") }

/** The argument [key] as an object; null when it is absent or `null`. */
fun JsonObject?.objectArg(key: String): JsonObject? =
    present(key)?.let { it as? JsonObject ?: throw ToolArgumentException("$key must be an object") }

/** The argument [key] as a list of texts; null when it is absent or `null`. */
fun JsonObject?.listArg(key: String): List<String>? =
    present(key)?.let { given ->
        val list = given as? JsonArray ?: throw ToolArgumentException("$key must be a list")
        list.map {
            (it as? JsonPrimitive)?.contentOrNull
                ?: throw ToolArgumentException("$key must be a list of single values")
        }
    }

/** This element, the argument called [name], as text; null for `null`. */
fun JsonElement.single(name: String): String? =
    (this as? JsonPrimitive ?: throw ToolArgumentException("$name must be a single value, not an object or a list"))
        .contentOrNull

private fun JsonObject?.present(key: String): JsonElement? = this?.get(key)?.takeUnless { it is JsonNull }
