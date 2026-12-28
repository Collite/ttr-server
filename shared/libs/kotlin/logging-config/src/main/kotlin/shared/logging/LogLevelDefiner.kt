// SPDX-License-Identifier: Apache-2.0
package shared.logging

import ch.qos.logback.core.PropertyDefinerBase

/**
 * `LOG_LEVEL` as a `logback.xml` should read it: a level's name, and INFO where the variable is not set or names no
 * level. Logback itself reads a word it does not know, and an empty one, as DEBUG.
 *
 * ```xml
 * <define name="LOG_LEVEL" class="shared.logging.LogLevelDefiner"/>
 * ```
 */
class LogLevelDefiner : PropertyDefinerBase() {
    override fun getPropertyValue(): String {
        val set = context?.getProperty(NAME) ?: System.getProperty(NAME) ?: System.getenv(NAME) ?: return DEFAULT
        val level = set.trim().uppercase()
        if (level in LEVELS) return level
        addWarn("$NAME is '$set', which is no level: $DEFAULT is used")
        return DEFAULT
    }

    private companion object {
        const val NAME = "LOG_LEVEL"
        const val DEFAULT = "INFO"
        val LEVELS = setOf("ALL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF")
    }
}
