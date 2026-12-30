// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList

/** What the service and its libraries log at WARN and above, or at [from] and above, while a spec runs. */
class Logged(
    private val from: Level = Level.WARN,
) : AutoCloseable {
    private val events = CopyOnWriteArrayList<ILoggingEvent>()
    private val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    private val appender =
        object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                if (event.level.isGreaterOrEqual(from)) events += event
            }
        }

    init {
        appender.context = root.loggerContext
        appender.start()
        root.addAppender(appender)
    }

    fun errors(): List<String> = events.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    /** Every line, and beside it what each thing that was thrown says. */
    fun texts(): List<String> =
        events.flatMap { event ->
            generateSequence(event.throwableProxy) { it.cause }.mapNotNull { it.message }.toList() +
                event.formattedMessage
        }

    /** Of the deadline threads only. */
    fun ofDeadlines(): List<String> =
        events.filter { it.loggerName.endsWith(".DeadlineThreads") }.map { it.formattedMessage }

    /** Of the steps of a workflow only. */
    fun ofSteps(): List<String> = events.filter { it.loggerName.endsWith(".TtrStep") }.map { it.formattedMessage }

    fun of(source: Class<*>): List<String> = of(source.name)

    fun of(source: String): List<String> = events.filter { it.loggerName == source }.map { it.formattedMessage }

    /** The classes of what was thrown, and of its causes, where a line has them beside its text. */
    fun thrown(source: String): List<String> =
        events.filter { it.loggerName == source }.flatMap { event ->
            generateSequence(event.throwableProxy) { it.cause }.map { it.className }
        }

    override fun close() {
        root.detachAppender(appender)
        appender.stop()
    }
}
