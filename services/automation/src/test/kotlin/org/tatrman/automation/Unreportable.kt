// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

/** Whoever reports it first meets it again. The virtual machine too throws one and the same error when no memory is left. */
internal class Unreportable : OutOfMemoryError() {
    private var looked = false

    override val message: String
        get() {
            if (looked) return "Java heap space"
            looked = true
            throw this
        }
}
