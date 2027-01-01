// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import org.tatrman.docwh.pipeline.clients.GatewayException
import org.tatrman.docwh.pipeline.clients.StoreException
import java.util.UUID

/** The number that joins an [unexpectedError] to its log line. */
internal fun errorNumber(): String = UUID.randomUUID().toString().take(8)

/**
 * What a caller's answer, a run and a step say of an error nobody foresaw. The exception's own words are in the log line
 * that has [number].
 */
internal fun unexpectedError(number: String): String = "An unexpected error. Number for the operator: $number."

/**
 * What a run or a step keeps of [e]: the first line of what the clients say of an answer of docwh-store or the LLM
 * gateway, else [unexpectedError]. Status 0 is no answer.
 */
internal fun keptWords(
    e: Exception,
    number: String,
): String {
    val answered = (e is StoreException && e.status != 0) || (e is GatewayException && e.status != 0)
    if (!answered) return unexpectedError(number)
    val words = e.message.orEmpty()
    return words.substringBefore('\n').trimEnd()
}
