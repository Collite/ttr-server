// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.typesafe.config.ConfigFactory
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.Pause
import shared.libs.db.common.DatabaseConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration

/** The process WorkflowEngineSpec kills: it starts one run and stays in its write for ever. */
object KilledProcess {
    fun workflows(release: (StepCall) -> StepAnswer) =
        StandIns(
            linkedMapOf("read_type" to read(), "release" to write(perform = release), "read_tail" to read()),
            Duration.ofMinutes(5),
        )

    @JvmStatic
    fun main(args: Array<String>) {
        val (host, port, marker) = args
        val db =
            ConfigFactory.parseString(
                """{type = POSTGRES, host = "$host", port = "$port", database = automation, user = automation, password = automation}""",
            )
        val service = DatabaseConnection(db).also { it.init() }.getDataSource()
        val workflows =
            workflows {
                val written = Files.writeString(Path.of("$marker.part"), it.run.toString())
                Files.move(written, Path.of(marker), StandardCopyOption.ATOMIC_MOVE)
                Thread.sleep(Long.MAX_VALUE)
                StepAnswer.Done()
            }
        val engine = WorkflowEngine(db, service, workflows, WorkflowConfig("replica-0"), Pause(service))
        engine.start()
        WorkflowRuns(EveryClient(workflows), engine, service, Duration.ofMinutes(5), NO_REALM)
            .request(WorkflowRig.CALLER, RunRequest(WORKFLOW, key = WorkflowRig.key(1), requestId = "killed").body())
        Thread.sleep(Long.MAX_VALUE)
    }
}
