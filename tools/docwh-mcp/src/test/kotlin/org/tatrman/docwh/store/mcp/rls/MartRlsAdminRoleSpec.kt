// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp.rls

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.tatrman.docwh.store.mcp.LibraryForwarder
import org.tatrman.docwh.store.mcp.mcpAdminRole
import java.util.Base64

/**
 * The role for the `"*"` admin scope and the mart writes comes from `docwh.mcp.auth.admin-role`. Its default stays
 * `kantheon-admin`, so a deployment's realm mapping and the refusal text read as before; an override replaces it, and the
 * old name is then an ordinary role. Neither check reaches the store.
 */
class MartRlsAdminRoleSpec :
    StringSpec({
        fun jwt(
            sub: String,
            vararg roles: String,
        ): String {
            val rolesJson = roles.joinToString(",") { "\"$it\"" }
            val payload =
                Base64
                    .getUrlEncoder()
                    .withoutPadding()
                    .encodeToString("""{"sub":"$sub","realm_access":{"roles":[$rolesJson]}}""".toByteArray())
            return "Bearer h.$payload.s"
        }

        fun args(json: String) = Json.parseToJsonElement(json) as JsonObject

        fun guard(adminRole: String) =
            MartRlsGuard(LibraryForwarder(HttpClient(CIO), "http://127.0.0.1:9"), adminRole = adminRole)

        val adminScope = args("""{"notebookId":"*","query":"q"}""")
        val create = args("""{"displayName":"M"}""")

        "the default admin role is unchanged: kantheon-admin, and the refusal text reads as before" {
            val role = mcpAdminRole(ConfigFactory.load())
            role shouldBe "kantheon-admin"
            role shouldBe MartRls.ADMIN_ROLE
            mcpAdminRole(ConfigFactory.parseMap(mapOf("docwh.mcp.auth.admin-role" to ""))) shouldBe "kantheon-admin"
            val g = guard(role)
            g.check("library.getContext", adminScope, jwt("ops", "kantheon-admin")) shouldBe RlsDecision.Allow
            g.check("library.createNotebook", create, jwt("ops", "kantheon-admin")) shouldBe RlsDecision.Allow
            g.check("library.getContext", adminScope, jwt("u", "platform-admin")) shouldBe
                RlsDecision.Deny("admin scope requires kantheon-admin")
        }

        "an overridden admin role is honoured, and the old name is then refused" {
            val config =
                ConfigFactory
                    .parseMap(mapOf("docwh.mcp.auth.admin-role" to "platform-admin"))
                    .withFallback(ConfigFactory.load())
            val role = mcpAdminRole(config)
            role shouldBe "platform-admin"
            val g = guard(role)
            g.check("library.getContext", adminScope, jwt("ops", "platform-admin")) shouldBe RlsDecision.Allow
            g.check("library.createNotebook", create, jwt("ops", "platform-admin")) shouldBe RlsDecision.Allow
            g.check("library.getContext", adminScope, jwt("old", "kantheon-admin")) shouldBe
                RlsDecision.Deny("admin scope requires platform-admin")
            (g.check("library.createNotebook", create, jwt("old", "kantheon-admin")) is RlsDecision.Deny) shouldBe true
        }
    })
