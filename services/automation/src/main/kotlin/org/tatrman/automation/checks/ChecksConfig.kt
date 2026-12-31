// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import com.typesafe.config.Config
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.ttrp.cases.CaseFile
import java.time.Duration

/** The checks of golden cases, `automation.checks`. */
data class ChecksConfig(
    /** `ops.checkRoles`: who may ask for a check and read each of them. Nobody when it is empty. */
    val roles: Set<String> = emptySet(),
    /** How many cases run at once, in all replicas together. */
    val parallel: Int = 2,
    /** The longest a case may take, by the real clock. A shorter deadline of its workflow holds. */
    val caseTimeout: Duration = Duration.ofMinutes(2),
    /** The largest single case. */
    val maxCaseBytes: Long = CaseFile.MAX_BYTES.toLong(),
    /** The largest file of cases or of a golden set. */
    val maxFileBytes: Long = 8L shl 20,
    /** The largest golden set that is measured, in cases. */
    val maxScoreCases: Int = 500,
    /** The longest that the measurement of one golden set may take. */
    val scoreTimeout: Duration = Duration.ofMinutes(25),
    /** How many texts of golden sets one replica sends to the LLM gateway in a minute, a repeated one again. */
    val scorePerMinute: Int = 120,
) {
    init {
        require(parallel > 0) { "automation.checks.parallel must be positive" }
        require(caseTimeout > Duration.ZERO) { "automation.checks.caseTimeout must be positive" }
        require(maxCaseBytes > 0) { "automation.checks.maxCaseBytes must be positive" }
        require(maxFileBytes > 0) { "automation.checks.maxFileBytes must be positive" }
        require(maxScoreCases > 0) { "automation.checks.maxScoreCases must be positive" }
        require(scoreTimeout > Duration.ZERO) { "automation.checks.scoreTimeout must be positive" }
        require(scorePerMinute > 0) { "automation.checks.scorePerMinute must be positive" }
    }

    internal companion object {
        /** A key that is not there takes the default above. */
        fun load(c: Config): ChecksConfig {
            val d = ChecksConfig()

            fun bytes(
                path: String,
                default: Long,
            ) = if (c.hasPath(path)) c.getBytes(path) else default

            fun int(
                path: String,
                default: Int,
            ) = if (c.hasPath(path)) c.getInt(path) else default

            fun time(
                path: String,
                default: Duration,
            ) = if (c.hasPath(path)) c.getDuration(path) else default
            return ChecksConfig(
                if (c.hasPath("ops.checkRoles")) AutomationConfig.names(c.getString("ops.checkRoles")) else d.roles,
                int("checks.parallel", d.parallel),
                time("checks.caseTimeout", d.caseTimeout),
                bytes("checks.maxCaseBytes", d.maxCaseBytes),
                bytes("checks.maxFileBytes", d.maxFileBytes),
                int("checks.maxScoreCases", d.maxScoreCases),
                time("checks.scoreTimeout", d.scoreTimeout),
                int("checks.scorePerMinute", d.scorePerMinute),
            )
        }
    }
}
