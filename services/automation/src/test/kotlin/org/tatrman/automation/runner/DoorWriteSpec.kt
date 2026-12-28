// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.keycloak.auth.KeycloakTokenProvider
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language
import org.tatrman.worker.v1.ResultBatch
import java.net.ConnectException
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

        "a message that a worker's answer was lost is no answer: the write may be there" {
            for (code in listOf("query_failed", "worker_stream_failed")) {
                val door = writeDoor(NOBODY) { flowOf(refusing(code, "gone")) }
                withClue(code) {
                    shouldThrow<DoorWriteFailure.Unknown> { door.write(write(CALLER)) }.let {
                        it.code to it.message shouldBe (code to "gone")
                    }
                }
            }
        }

        "a lost answer is none, also when its message speaks of a row" {
            val door = writeDoor(NOBODY) { flowOf(refusing("worker_stream_failed", "row_writes seq 0: gone")) }
            shouldThrow<DoorWriteFailure.Unknown> { door.write(write(CALLER)) }
        }

        "a silent identity provider is asked within the time of the write, and nothing is sent" {
            var sent = 0
            val door =
                writeDoor(ServiceTokens(mapOf("AUTOMATION" to "svc:secret"), { awaitCancellation() })) {
                    sent++
                    flowOf(refusing("refused", "no"))
                }
            val failure =
                withTimeout(10_000) {
                    shouldThrow<DoorWriteFailure.Refused> {
                        door.write(write(NAMED).copy(timeout = Duration.ofMillis(200)))
                    }
                }
            failure.code shouldBe "identity-unavailable"
            sent shouldBe 0
        }

        "an identity provider that is away is told from one that refuses" {
            for ((why, code) in listOf(
                ConnectException("away") to "identity-unavailable",
                KeycloakTokenProvider.TokenEndpointStatusException(503) to "identity-unavailable",
                KeycloakTokenProvider.TokenEndpointStatusException(401) to "identity-refused",
            )) {
                val door =
                    writeDoor(ServiceTokens(mapOf("AUTOMATION" to "svc:secret"), { throw why })) { error("sent") }
                withClue("$why") {
                    shouldThrow<DoorWriteFailure.Refused> { door.write(write(NAMED)) }.code shouldBe code
                }
            }
        }

        "a run that is cancelled while its token is fetched stays cancelled" {
            val asked = CompletableDeferred<Unit>()
            val tokens =
                ServiceTokens(mapOf("AUTOMATION" to "svc:secret"), {
                    asked.complete(Unit)
                    awaitCancellation()
                })
            coroutineScope {
                val write = async { writeDoor(tokens) { error("sent") }.write(write(NAMED)) }
                asked.await()
                write.cancel()
                shouldThrow<CancellationException> { write.await() }
            }
        }
    })

private val NOBODY = ServiceTokens(emptyMap(), { error("no token is asked for") })

private val PERSON = Caller("s", "svc", emptySet(), TokenKind.SERVICE, "t")
private val CALLER = RunIdentity(PERSON, RunAsRef.Caller, "svc", null)
private val NAMED = RunIdentity(PERSON, RunAsRef.Named("decider"), "svc", "AUTOMATION")

private fun writeDoor(
    tokens: ServiceTokens,
    answer: () -> Flow<ResultBatch>,
) = QueryDoor(QueryRun { answer() }, emptyMap(), tokens, mapOf("demo/automation_db" to "w"))

private fun write(identity: RunIdentity) =
    DoorWrite(
        UUID.randomUUID(),
        "decide",
        "demo",
        "automation_db",
        RowWrites.newBuilder().addRows(RowWrite.getDefaultInstance()).build(),
        emptyList(),
        identity,
        "fp",
        Duration.ofSeconds(5),
    )

private fun refusing(
    code: String,
    text: String,
): ResultBatch =
    ResultBatch
        .newBuilder()
        .addMessages(
            ResponseMessage
                .newBuilder()
                .setSeverity(Severity.ERROR)
                .setCode(code)
                .setHumanMessage(text),
        ).build()
