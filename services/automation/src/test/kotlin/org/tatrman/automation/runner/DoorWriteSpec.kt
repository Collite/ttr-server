// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.RowWrite
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language
import org.tatrman.worker.v1.ResultBatch
import java.time.Duration
import java.util.UUID

/** The door's write: its routes and the kinds of its failures. */
class DoorWriteSpec :
    StringSpec({
        "Door.write: write routes only; worker row failure, lost commit and refusals keep their kinds" {
            fun door(answer: (RunRequest) -> ResultBatch) =
                QueryDoor(
                    object : QueryRun {
                        override fun run(request: RunRequest) = flow { emit(answer(request)) }
                    },
                    mapOf("demo/erp_db" to "read-alias"),
                    ServiceTokens(emptyMap(), { error("unused") }),
                    mapOf("demo/erp_db" to "w-erp"),
                )

            fun failing(text: String) =
                ResultBatch
                    .newBuilder()
                    .addMessages(
                        ResponseMessage
                            .newBuilder()
                            .setSeverity(Severity.ERROR)
                            .setCode("c")
                            .setHumanMessage(text),
                    ).build()

            fun write(storage: String = "erp_db") =
                DoorWrite(
                    UUID.randomUUID(),
                    "t",
                    "demo",
                    storage,
                    org.tatrman.plan.v1.RowWrites
                        .newBuilder()
                        .addRows(RowWrite.getDefaultInstance())
                        .build(),
                    emptyList(),
                    RunIdentity(Caller("s", "svc", emptySet(), TokenKind.SERVICE, "t"), RunAsRef.Caller, "svc", null),
                    "fp",
                    Duration.ofSeconds(5),
                )
            var seen: RunRequest? = null
            shouldThrow<DoorWriteFailure.RowFailed> {
                door {
                    seen = it
                    failing("row_writes seq 0: duplicate key")
                }.write(write())
            }.seq shouldBe 0
            val sent = requireNotNull(seen)
            sent.world shouldBe "w-erp"
            sent.sourceLanguage shouldBe Language.REL_NODE
            sent.hasAllowedErReads() shouldBe false
            sent.context.userId shouldBe "svc"
            shouldThrow<DoorWriteFailure.Unknown> {
                door {
                    failing(
                        "row_writes commit: connection lost",
                    )
                }.write(write())
            }
            shouldThrow<DoorWriteFailure.Refused> { door { failing("refused") }.write(write()) }
            shouldThrow<DoorWriteFailure.Refused> {
                door {
                    error(
                        "unused",
                    )
                }.write(write("automation_db"))
            }.code shouldBe
                "storage-unmapped"
        }
    })
