// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureArg
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.ProcedureOut
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator

/** The pinned translator over this repo's model handle: a procedure call goes through untouched. */
class ProcedureCallPassThroughSpec :
    StringSpec({
        val handle = SnapshotModelHandle.from(ModelSnapshot.getDefaultInstance())
        val note = Literal.newBuilder().setType("text").setStringValue("příliš '; -- ?")
        val call =
            PlanNode
                .newBuilder()
                .setProcedureCall(
                    ProcedureCall
                        .newBuilder()
                        .setConnection("shop")
                        .setProcedure("Sales.release_order")
                        .addArgs(ProcedureArg.newBuilder().setName("p_note").setValue(note))
                        .addArgs(
                            ProcedureArg.newBuilder().setName("p_empty").setValue(Literal.newBuilder().setType("int")),
                        ).addOuts(ProcedureOut.newBuilder().setName("released_at").setType("datetime"))
                        .setCodeOut("result_code"),
                ).build()

        fun parse(plan: PlanNode) =
            Translator(handle).parseToRelNode(
                source = plan.toByteArray().toString(Charsets.ISO_8859_1),
                sourceLanguage = Language.REL_NODE,
                targetSchema = SchemaCode.DB,
                sourceSchema = SchemaCode.DB,
            )

        "a procedure call comes back byte for byte" {
            parse(call).shouldBeInstanceOf<ParseResult.Success>().plan.toByteString() shouldBe call.toByteString()
        }

        "a call under another node is refused" {
            parse(PlanNode.newBuilder().setProject(ProjectNode.newBuilder().setInput(call)).build())
                .shouldBeInstanceOf<ParseResult.Failure>()
        }

        "a call adds no namespace to the model" {
            withPlanNamespaces(handle, call).namespaces(SchemaCode.DB) shouldBe handle.namespaces(SchemaCode.DB)
        }
    })
