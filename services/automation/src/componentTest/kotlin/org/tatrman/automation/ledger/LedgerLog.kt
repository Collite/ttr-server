// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/** What [Ledger] logs about abandoned runs, as the console prints it: the formatted INFO messages. */
internal class LedgerLog : AutoCloseable {
    private val logger = LoggerFactory.getLogger(Ledger::class.java) as Logger
    private val events = ListAppender<ILoggingEvent>().apply { start() }

    init {
        logger.addAppender(events)
    }

    fun abandoned(): List<String> = lines("run abandoned")

    fun failed(): List<String> = lines("waiting run failed")

    private fun lines(start: String): List<String> =
        synchronized(events) { events.list.toList() }
            .filter { it.level == Level.INFO }
            .map { it.formattedMessage }
            .filter { it.startsWith(start) }

    fun reset() = synchronized(events) { events.list.clear() }

    override fun close() {
        logger.detachAppender(events)
        events.stop()
    }
}
