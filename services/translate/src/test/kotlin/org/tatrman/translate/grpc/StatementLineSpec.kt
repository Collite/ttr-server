// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.model.BootFixtureModel
import org.tatrman.translate.model.StaticModelHandleProvider
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest

/**
 * Which line the translator tells for a mistake, in statements that it rewrites before it reads them. What it takes out or
 * moves can hold a line end, and then the line it tells is not the line of the statement as it was sent.
 *
 * `statement-lines.json` has the `line` of the mistake and the one that is `told`. The automation service gives a line only
 * where the two are the same (`QueryStep.LINE_MOVES`), and its `QueryRouteTextsSpec` reads the same file. When a new version
 * of the translator turns this spec red, correct `told` there, add a case for what it rewrites now, and look at that pattern.
 */
class StatementLineSpec :
    StringSpec({
        val service = TranslatorServiceImpl(StaticModelHandleProvider(BootFixtureModel.handle()))
        val text = checkNotNull(javaClass.getResource("/statement-lines.json")).readText()
        val lineEnds = mapOf("LF" to "\n", "CRLF" to "\r\n", "CR" to "\r")

        for (case in Json.parseToJsonElement(text).jsonArray.map { it.jsonObject }) {
            case.getValue("what").jsonPrimitive.content {
                for ((name, end) in lineEnds) {
                    val context = PipelineContext.newBuilder()
                    for (parameter in case.getValue("parameters").jsonArray) {
                        context.addParameters(
                            ParameterBinding
                                .newBuilder()
                                .setName(parameter.jsonPrimitive.content.replace("\n", end))
                                .setType("text")
                                .setValue(Value.newBuilder().setStringValue("a")),
                        )
                    }
                    val statement = case.getValue("statement").jsonPrimitive.content
                    val reply =
                        service.parseToRelNode(
                            ParseRequest
                                .newBuilder()
                                .setSource(statement.replace("\n", end))
                                .setSourceLanguage(Language.SQL)
                                .setSourceSchema(SchemaCode.DB)
                                .setTargetSchema(SchemaCode.DB)
                                .setContext(context)
                                .build(),
                        )
                    val told = case.getValue("told").jsonPrimitive.int
                    withClue("$name: ${reply.messagesList}") {
                        reply.messagesList.first { it.severity == Severity.ERROR }.line shouldBe told
                    }
                    // A line that is not the caller's is never one to give.
                    if (case.getValue("given").jsonPrimitive.boolean) {
                        told shouldBe
                            case.getValue("line").jsonPrimitive.int
                    }
                }
            }
        }
    })
