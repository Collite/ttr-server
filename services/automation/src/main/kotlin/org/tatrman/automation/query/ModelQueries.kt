// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.query

import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.ttr.metadata.model.Query

/** The `def query` of a served model. */
internal object ModelQueries {
    /** By its name, or by its qualified name where two have the same. */
    fun named(
        bundle: Bundle,
        name: String,
    ): Query {
        val queries = bundle.model.queries.values
        return queries.singleOrNull { it.qname.dotted() == name }
            ?: queries.filter { it.qname.name == name }.let { found ->
                when (found.size) {
                    1 -> found.single()
                    0 -> throw AutomationException(ErrorCode.QUERY, "no query $name is served")
                    else -> statement("query $name is ambiguous: ${found.map { it.qname.dotted() }.sorted()}")
                }
            }
    }

    /** Why the door cannot run [query]; null when it can. */
    fun unreadable(query: Query): String? =
        if (query.sourceLanguage.equals("sql", ignoreCase = true)) {
            null
        } else {
            "query ${query.qname.dotted()} is ${query.sourceLanguage}, not SQL over entities"
        }

    private fun statement(message: String): Nothing = throw AutomationException(ErrorCode.STATEMENT, message)
}
