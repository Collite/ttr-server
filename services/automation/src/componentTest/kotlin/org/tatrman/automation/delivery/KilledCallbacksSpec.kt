// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.tatrman.automation.config.CallbacksConfig
import org.tatrman.automation.workflow.HeldProcess
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.StandIns
import org.tatrman.automation.workflow.WORKFLOW
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.body
import org.tatrman.automation.workflow.read
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.WorldClient
import shared.libs.db.common.DatabaseConnection
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createFile
import kotlin.io.path.exists

/** A replica is killed with a result in its hands; another one delivers it. */
class KilledCallbacksSpec :
    StringSpec({
        fun killed(
            hold: String,
            block: (Receiver) -> Unit,
        ) = Receiver().use { receiver ->
            WorkflowRig.rig(StandIns(linkedMapOf("look" to read()))) { rig ->
                val request =
                    RunRequest(
                        WORKFLOW,
                        key = WorkflowRig.key(1),
                        requestId = "r",
                        callback = RunRequest.Callback(receiver.address, "c-1"),
                    )
                val run = rig.runs.request(WorkflowRig.CALLER, request.body()).id
                rig.sealed(run)
                val dir = Files.createTempDirectory("killed-callback")
                val silent = CountDownLatch(1)
                if (hold == SENT) receiver.before = { silent.await() }
                HeldProcess(dir, hold, KilledCallbacks::class.java).use { process ->
                    process.awaiting("it holds the result") {
                        (dir.resolve("taken").exists() && (hold != SENT || receiver.got.isNotEmpty())).takeIf { it }
                    }
                    process.kill()
                }
                val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                val other =
                    Callbacks(
                        rig.db,
                        { listOf(KilledCallbacks.client(receiver.address)) },
                        KilledCallbacks.CONNECTIONS,
                        KilledCallbacks.CONFIG,
                    )
                try {
                    receiver.before = {}
                    other.start(scope) { delay(20) }
                    // It is the dead one's for a while yet.
                    Thread.sleep(500)
                    row(rig, run) shouldBe "pending 1"
                    rig.execute("UPDATE automation.outbox SET next_at = clock_timestamp()")
                    await("another one delivers it") { row(rig, run).takeIf { it == "delivered 2" } }
                    block(receiver)
                } finally {
                    silent.countDown()
                    runBlocking { other.stop() }
                    scope.cancel()
                }
            }
        }

        "killed between the sealing and the send: the result is sent once" {
            killed(TAKEN) { receiver -> receiver.got shouldHaveSize 1 }
        }

        "killed after the send and before its record: the result is sent again, as the same delivery" {
            killed(SENT) { receiver ->
                receiver.got shouldHaveSize 2
                receiver.got.map { it.delivery }.distinct() shouldHaveSize 1
                receiver.got.map { it.body }.distinct() shouldHaveSize 1
            }
        }
    }) {
    companion object {
        /** It dies with the row taken and nothing sent. */
        const val TAKEN = "taken"

        /** It dies while the receiver has the result and has not answered. */
        const val SENT = "sent"

        private fun row(
            rig: WorkflowRig,
            run: UUID,
        ) = rig
            .rows("SELECT state || ' ' || attempts FROM automation.outbox WHERE run_id = ?", run) { it.getString(1) }
            .single()
    }
}

/** The process that is killed: it only delivers, and stops where the spec says. */
object KilledCallbacks {
    val CONNECTIONS = mapOf("DESK" to "a-token")
    val CONFIG = CallbacksConfig(credentials = setOf("TTR_CONN_DESK"))

    fun client(address: String) =
        WorldClient(
            "c",
            QualifiedName(name = "demo"),
            keycloakClient = "demo-client",
            delivery = "callback",
            callbackFormat = "webhook",
            callbackAddresses = listOf(address),
            callbackCredential = "TTR_CONN_DESK",
        )

    @JvmStatic
    fun main(args: Array<String>) {
        val (host, port, dir, hold) = args
        val service = DatabaseConnection(HeldProcess.database(host, port)).also { it.init() }.getDataSource()
        // The address is the one the row has: which one the receiver got is the spec's to know.
        val address =
            service.connection.use { c ->
                c.createStatement().use { s ->
                    s.executeQuery("SELECT address FROM automation.outbox").use {
                        it.next()
                        it.getString(1)
                    }
                }
            }
        // A credential is asked for between the taking of a row and its send.
        val connections =
            object : Map<String, String> by CONNECTIONS {
                override fun get(key: String): String? {
                    Path.of(dir).resolve("taken").createFile()
                    if (hold == KilledCallbacksSpec.TAKEN) Thread.sleep(Long.MAX_VALUE)
                    return CONNECTIONS[key]
                }
            }
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        Callbacks(service, { listOf(client(address)) }, connections, CONFIG, Duration.ofMinutes(2)).start(scope)
        Thread.sleep(Long.MAX_VALUE)
    }
}
