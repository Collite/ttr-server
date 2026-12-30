// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import org.tatrman.ttr.metadata.model.AutomationDuration
import java.time.Duration

internal fun AutomationDuration.duration(): Duration {
    val millis =
        when (unit) {
            "ms", "millisecond", "milliseconds" -> amount
            "s", "second", "seconds" -> amount * 1000
            "m", "minute", "minutes" -> amount * 60_000
            "h", "hour", "hours" -> amount * 3_600_000
            "d", "day", "days" -> amount * 86_400_000
            else -> error("unsupported run budget unit $unit")
        }
    require(millis.isFinite() && millis >= 1 && millis < Long.MAX_VALUE.toDouble()) { "invalid run budget" }
    return Duration.ofMillis(millis.toLong())
}
