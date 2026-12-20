// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.slf4j.Logger
import java.io.File

class AutomationLogbackSpec :
    StringSpec({
        "the packaged logging config suppresses Apache HTTP diagnostics that can carry payloads" {
            val context = LoggerContext()
            try {
                context.mdcAdapter = LogbackMDCAdapter()
                JoranConfigurator().apply { setContext(context) }.doConfigure(File("src/main/resources/logback.xml"))

                val captured = ListAppender<ILoggingEvent>().apply { start() }
                context.getLogger(Logger.ROOT_LOGGER_NAME).apply {
                    detachAndStopAllAppenders()
                    addAppender(captured)
                }

                context.getLogger("org.apache.http.wire").debug("synthetic-wire-marker")
                context.getLogger("org.apache.http.headers").debug("synthetic-header-marker")
                context.getLogger("org.apache.http.impl.nio.client.MainClientExec").debug("synthetic-status-marker")
                context.getLogger("org.apache.http.impl.auth.HttpAuthenticator").warn("synthetic-challenge-marker")
                context.getLogger("org.tatrman.automation").warn("synthetic-diagnostic-marker")

                captured.list.map { it.formattedMessage } shouldBe listOf("synthetic-diagnostic-marker")
            } finally {
                context.stop()
            }
        }

        "the packaged logging config keeps JGit's DEBUG lines out of the log, and its warnings in" {
            val context = LoggerContext()
            try {
                context.mdcAdapter = LogbackMDCAdapter()
                JoranConfigurator().apply { setContext(context) }.doConfigure(File("src/main/resources/logback.xml"))

                val captured = ListAppender<ILoggingEvent>().apply { start() }
                context.getLogger(Logger.ROOT_LOGGER_NAME).apply {
                    detachAndStopAllAppenders()
                    addAppender(captured)
                }

                val jgit = context.getLogger("org.eclipse.jgit.internal.storage.file.FileSnapshot")
                jgit.debug("file snapshot")
                jgit.warn("pack file is damaged")

                captured.list.map { it.formattedMessage } shouldBe listOf("pack file is damaged")
            } finally {
                context.stop()
            }
        }
    })
