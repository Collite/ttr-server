// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.cibseven.bpm.engine.ProcessEngine
import org.cibseven.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl
import org.cibseven.bpm.engine.impl.el.JuelExpressionManager
import org.cibseven.bpm.engine.impl.el.StartProcessVariableScope
import org.cibseven.bpm.impl.juel.ExpressionAccessDeniedException
import java.lang.reflect.Proxy

/** What an expression of a definition has. */
class EngineConfigurationSpec :
    StringSpec({
        val engine =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ProcessEngine::class.java)) { _, _, _ -> null }
        val configuration =
            AutomationEngineConfiguration().apply {
                beans = mapOf<Any, Any>("ttrRuns" to "a bean", "engine" to engine)
                for (part in listOf("initExpressionManager", "initExpressionAccessPolicy")) {
                    ProcessEngineConfigurationImpl::class.java
                        .getDeclaredMethod(part)
                        .apply { isAccessible = true }
                        .invoke(this)
                }
            }

        val expressions = configuration.expressionManager as JuelExpressionManager

        fun value(expression: String): Any? =
            expressions
                .createValueExpression(expression)
                .getValue(expressions.getElContext(StartProcessVariableScope.getSharedInstance()))

        "an expression has the beans it is given, and only those" {
            value("\${ttrRuns}") shouldBe "a bean"
            shouldThrow<ExpressionAccessDeniedException> { value("\${engine}") }
        }
    })
