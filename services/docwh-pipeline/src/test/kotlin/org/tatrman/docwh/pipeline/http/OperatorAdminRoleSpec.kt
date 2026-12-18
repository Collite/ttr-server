// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import org.tatrman.docwh.pipeline.operatorAdminRole
import java.util.Base64

/**
 * The role that sees every mart comes from `docwh.pipeline.auth.admin-role`. Its default stays `kantheon-admin`, so an
 * estate's realm mapping keeps working; an override replaces it, and the old name is then an ordinary role.
 */
class OperatorAdminRoleSpec :
    StringSpec({
        fun jwt(
            sub: String,
            vararg roles: String,
        ): String {
            fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
            val claims =
                """{"sub":"$sub","exp":${System.currentTimeMillis() / 1000 + 3600},""" +
                    """"realm_access":{"roles":[${roles.joinToString(",") { "\"$it\"" }}]}}"""
            return "Bearer ${b64("""{"alg":"none"}""")}.${b64(claims)}.x"
        }

        fun auth(adminRole: String) =
            OperatorAuth("svc", BearerAuthenticator(verifySignature = false), store = null, adminRole = adminRole)

        "the default admin role is unchanged: kantheon-admin sees every mart" {
            val role = operatorAdminRole(ConfigFactory.load())
            role shouldBe "kantheon-admin"
            role shouldBe OperatorAuth.ADMIN_ROLE
            operatorAdminRole(ConfigFactory.parseMap(mapOf("docwh.pipeline.auth.admin-role" to ""))) shouldBe
                "kantheon-admin"
            val admin = auth(role).caller(jwt("u-1", "kantheon-admin")).shouldNotBeNull()
            admin.all shouldBe true
            auth(role).caller(jwt("u-2", "platform-admin")).shouldNotBeNull().all shouldBe false
        }

        "an overridden admin role is honoured, and the old name is then refused" {
            val config =
                ConfigFactory
                    .parseMap(mapOf("docwh.pipeline.auth.admin-role" to "platform-admin"))
                    .withFallback(ConfigFactory.load())
            val role = operatorAdminRole(config)
            role shouldBe "platform-admin"
            auth(role).caller(jwt("u-1", "platform-admin")).shouldNotBeNull().all shouldBe true
            val old = auth(role).caller(jwt("u-2", "kantheon-admin")).shouldNotBeNull()
            old.all shouldBe false
            old.sees(listOf("any-mart")) shouldBe false
        }
    })
