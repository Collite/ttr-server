// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** Thrown away again: fails on purpose, to show that its part turns `component-test` red. */
class AaaThrowawaySpec :
    StringSpec({
        "fails on purpose" {
            1 shouldBe 2
        }
    })
