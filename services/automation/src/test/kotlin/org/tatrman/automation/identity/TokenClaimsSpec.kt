// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.identity

import com.auth0.jwt.JWT
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier

/** The caller by what the token holds, and what follows from it wherever a caller's name or kind is asked for. */
class TokenClaimsSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val callers =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), TestRealm.ISSUER, TestRealm.AUDIENCE))

        fun caller(token: String): Caller = (callers.checkToken(token) as CallerCheck.Verified).caller

        val identities = listOf(IdentityDecl("clerk", "desk", "TTR_CONN_CLERK"))

        fun granted(
            who: Who,
            caller: Caller,
        ) = GrantMap(listOf(GrantDecl(who, "p", RunAsRef.Named("clerk"))), identities, emptyList())
            .allows(caller, "p", RunAsRef.Named("clerk"))

        fun refused(token: String) =
            withClue(JWT.decode(token).claims) {
                callers.checkToken(token) shouldBe CallerCheck.Refused("unclear_holder")
                callers.check("Bearer $token") shouldBe CallerCheck.Refused("unclear_holder")
                Caller.of(token) shouldBe null
            }

        "a client id with the user name of its service account: the client" {
            for (id in listOf("desk", "Desk")) {
                val c = caller(realm.service(id, username = "service-account-desk"))
                withClue(id) {
                    c.kind to c.principal shouldBe (TokenKind.SERVICE to id)
                    c.isEngine(id) shouldBe true
                    granted(Who.Identity("clerk"), c) shouldBe (id == "desk")
                    granted(Who.User(id), c) shouldBe false
                }
            }
        }

        "a person's user name with a client id: the person" {
            for (token in listOf(realm.person("ada", claim = "desk"), realm.person("ada", clientId = "desk"))) {
                val c = caller(token)
                withClue(JWT.decode(token).claims) {
                    c.kind to c.principal shouldBe (TokenKind.PERSON to "ada")
                    c.isEngine("desk") shouldBe false
                    granted(Who.Identity("clerk"), c) shouldBe false
                    granted(Who.User("ada"), c) shouldBe true
                }
            }
        }

        "a user name equal to the client id: a person" {
            val c = caller(realm.person("desk", claim = "desk"))
            c.kind to c.principal shouldBe (TokenKind.PERSON to "desk")
            c.isEngine("desk") shouldBe false
            granted(Who.Identity("clerk"), c) shouldBe false
        }

        "a client id without a user name: refused" {
            refused(realm.service("desk", username = null))
        }

        "a user name of the service account's form that is not the client's own: refused" {
            refused(realm.service("desk", claim = null))
            refused(realm.service("desk", claim = "portal"))
            refused(realm.service("desk", username = "service-account-Desk"))
            refused(realm.person("service-account-desk"))
        }

        "neither a user name nor a client id: refused" {
            refused(realm.service("desk", username = null, claim = null))
        }
    })
