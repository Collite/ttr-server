// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.tools

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.tatrman.mcp.identity.IdentitySource
import org.tatrman.mcp.identity.UserIdentity
import org.tatrman.plan.v1.PlanNode
import org.tatrman.query.mcp.QueryMcpConfig
import org.tatrman.query.mcp.upstream.TranslatorClient
import org.tatrman.query.mcp.upstream.ValidatorClient
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translate.v1.TranslateResponse
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse

/** `compile` shows the SQL of the model that the plan was checked with, as `query` runs it. */
class CompileCheckedModelSpec :
    StringSpec({
        val endpoint = QueryMcpConfig.GrpcEndpoint("h", 1, 30)
        val config =
            QueryMcpConfig(
                serverPort = 7401,
                mcpTransport = "streamable-http",
                mcpPath = "/mcp",
                upstream = QueryMcpConfig.Upstream(endpoint, endpoint, endpoint, endpoint),
                limits = QueryMcpConfig.Limits(500, 5000, 120, 32 * 1024 * 1024),
                security = QueryMcpConfig.Security(requireIdentity = false),
                toolTimeoutsMs = mapOf("compile" to 60_000L),
            )
        val asked = mutableListOf<UnparseRequest>()
        var looks = 0
        val translate =
            object : TranslatorClient {
                override suspend fun parseToRelNode(request: ParseRequest): ParseResponse =
                    ParseResponse.newBuilder().setPlan(PlanNode.getDefaultInstance()).build()

                override suspend fun translate(request: TranslateRequest): TranslateResponse = error("not called")

                override suspend fun unparseFromRelNode(request: UnparseRequest): UnparseResponse {
                    asked += request
                    return UnparseResponse.newBuilder().setOutput("SELECT 1").build()
                }
            }
        val validate =
            object : ValidatorClient {
                override suspend fun validate(request: ValidateRequest): ValidateResponse {
                    looks++
                    return ValidateResponse
                        .newBuilder()
                        .setPlan(request.plan)
                        .setCheckedModel("1;v7;0011223344556677")
                        .build()
                }
            }

        suspend fun compile(applySecurity: Boolean): String {
            asked.clear()
            looks = 0
            val arguments =
                buildJsonObject {
                    put("source", JsonPrimitive("SELECT 1"))
                    put("source_language", JsonPrimitive("sql"))
                    put("target_dialect", JsonPrimitive("postgresql"))
                    put("apply_security", JsonPrimitive(applySecurity))
                }
            // Only an administrator may leave the rules out.
            val identity = UserIdentity(id = "ann", roles = setOf("admin"), source = IdentitySource.TOKEN)
            CompileTool(config, translate, validate)
                .execute(CallToolRequest(params = CallToolRequestParams("compile", arguments)), identity)
                .isError shouldBe false
            return asked.single().checkedModel
        }

        "the name goes from validate's answer to translate" {
            compile(applySecurity = true) shouldBe "1;v7;0011223344556677"
            looks shouldBe 1
        }

        "without the rules nothing was checked, and no model is named" {
            compile(applySecurity = false) shouldBe ""
            looks shouldBe 0
        }
    })
