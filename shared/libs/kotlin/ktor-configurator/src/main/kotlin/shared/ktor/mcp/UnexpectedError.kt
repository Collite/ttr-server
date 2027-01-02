// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import org.slf4j.Logger
import java.util.UUID

/**
 * What a caller is told about an error nobody foresaw: that there was one, and a number. The exception's words and its
 * class can name hosts, tables and users, so they stand in our log alone, in the line with the same number.
 */
class UnexpectedError private constructor(
    val number: String,
) {
    /** For a person or a model: with the number. */
    val message: String get() = "$SENTENCE Number for the operator: $number."

    companion object {
        /** For a field that callers take for a code: the same each time. */
        const val SENTENCE = "An unexpected error."

        /** Writes [cause] to [log] behind [what], with a new number, and returns what the caller may read. */
        fun logged(
            log: Logger,
            what: String,
            cause: Throwable,
        ): UnexpectedError =
            UnexpectedError(UUID.randomUUID().toString().take(NUMBER_LENGTH)).also {
                log.error("{} number={}", what, it.number, cause)
            }

        private const val NUMBER_LENGTH = 8
    }
}
