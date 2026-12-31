// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.workflow.BundleReplica
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.body
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** The replica that nobody asks delivers by the model that the other one was given. */
class FollowedCallbacksSpec :
    StringSpec({
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.copy()
        }
        afterEach { dir.toFile().deleteRecursively() }

        /** The model has one world with one client, whose results go to [address]. */
        fun model(
            client: String,
            address: String,
        ) = dir.resolve("model/worlds").createDirectories().resolve("only.ttrm").writeText(
            """
            package workflows.worlds
            model world

            def world only {
                def client asking {
                    keycloak_client: "$client",
                    delivery: callback,
                    callback_format: webhook,
                    callback_addresses: ["$address"],
                    may_impersonate: false
                }
            }
            """.trimIndent(),
        )

        /** Its state and last error, as the replica that is asked nothing leaves it after a refresh on the other one. */
        fun delivered(
            receiver: Receiver,
            change: () -> Unit,
        ): String {
            BundleReplica("asked", { WorkflowBundles.checkout(dir) }).use { asked ->
                BundleReplica("quiet").use { quiet ->
                    asked.refresh()
                    quiet.bundles.follow()
                    change()
                    asked.commit = "1".repeat(40)
                    asked.refresh()
                    asked.rig.engine.start()
                    val request =
                        RunRequest(
                            "release_order",
                            key = WorkflowRig.key(1),
                            requestId = "one",
                            callback = RunRequest.Callback(receiver.address, "c-1"),
                        )
                    val run =
                        asked.rig.runs
                            .request(WorkflowRig.CALLER, request.body())
                            .id
                    asked.rig.sealed(run)
                    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                    val callbacks = Callbacks(quiet.rig.db, quiet.bundles::clients, emptyMap())
                    try {
                        callbacks.start(scope) { delay(20) }
                        return await("the callback has ended") {
                            quiet.rig
                                .rows(
                                    "SELECT concat_ws(' ', state, last_error) FROM automation.outbox " +
                                        "WHERE state <> 'pending'",
                                ) { it.getString(1) }
                                .singleOrNull()
                        }
                    } finally {
                        runBlocking { callbacks.stop() }
                        scope.cancel()
                    }
                }
            }
        }

        "a client that is new in the model is sent its result" {
            Receiver().use { receiver ->
                model("another-client", receiver.address)
                delivered(receiver) { model("demo-client", receiver.address) } shouldBe "delivered"
                receiver.got shouldHaveSize 1
            }
        }

        "to an address that was taken out of the model nothing is sent" {
            Receiver().use { receiver ->
                model("demo-client", receiver.address)
                delivered(receiver) { model("demo-client", "https://other.example/") } shouldBe
                    "undelivered the address is under none the client may use now"
                receiver.got.shouldBeEmpty()
            }
        }
    })
