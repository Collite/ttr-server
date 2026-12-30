// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.CallerVerifier
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The gate of a service that serves no bundle: every caller's roles are their own. */
fun ownRoles(verifier: CallerVerifier) = RoleGate({ null }, verifier)

/** The compiled samples as a service serves them, with what [world] declares beside what their own world has. */
fun servedWith(world: String): Bundle {
    val dir = WorkflowBundles.compiledNow()
    try {
        dir.resolve("model/worlds/hero.ttrm").let {
            it.writeText(it.readText().trimEnd().removeSuffix("}") + world + "\n}\n")
        }
        return WorkflowBundles.load(dir)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

/** A client, by its id in the realm, that may ask on behalf of a person. */
const val CHAT =
    """
    def client chat {
        keycloak_client: "chat", delivery: poll, may_impersonate: true, user_roles: [role.order_desk]
    }
"""
