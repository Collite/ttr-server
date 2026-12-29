// SPDX-License-Identifier: Apache-2.0
package org.tatrman.mcp.identity

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.mcp.identity.TokenHolder.Client
import org.tatrman.mcp.identity.TokenHolder.Person
import org.tatrman.mcp.identity.TokenHolder.Unclear
import java.util.Base64

/** Whose a token is, by the claims it holds. */
class TokenHolderSpec :
    StringSpec({
        fun holder(claims: String): TokenHolder {
            fun part(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
            return TokenHolder.of("${part("""{"alg":"none"}""")}.${part("{$claims}")}.unread")
        }

        fun each(vararg cases: Pair<String, TokenHolder>) =
            cases.forEach { (claims, wanted) -> withClue(claims) { holder(claims) shouldBe wanted } }

        "a client id and the user name of its service account" {
            each(
                """"client_id":"desk","preferred_username":"service-account-desk"""" to Client("desk"),
                """"clientId":"desk","preferred_username":"service-account-desk"""" to Client("desk"),
                """"client_id":"desk","clientId":"desk","preferred_username":"service-account-desk"""" to
                    Client(
                        "desk",
                    ),
                """"client_id":"Desk-EU","preferred_username":"service-account-desk-eu"""" to Client("Desk-EU"),
            )
        }

        "a client id without a user name" {
            each(
                """"sub":"s-1","client_id":"desk"""" to Unclear,
                """"sub":"s-1","clientId":"desk"""" to Unclear,
                """"client_id":"desk"""" to Unclear,
            )
        }

        "a user name of the service account's form without a client id" {
            each(
                """"sub":"s-1","preferred_username":"service-account-desk"""" to Unclear,
                """"sub":"s-1","preferred_username":"Service-Account-desk"""" to Unclear,
                """"sub":"s-1","preferred_username":"service-account-"""" to Unclear,
                """"sub":"s-1","preferred_username":"service-account-desk","azp":"desk"""" to Unclear,
            )
        }

        "a user name of the service account's form and another client id" {
            each(
                """"client_id":"portal","preferred_username":"service-account-desk"""" to Unclear,
                """"client_id":"des","preferred_username":"service-account-desk"""" to Unclear,
                """"client_id":"desk ","preferred_username":"service-account-desk"""" to Unclear,
            )
        }

        "a user name of the service account's form with a capital, and the client id" {
            each(
                """"client_id":"desk","preferred_username":"service-account-Desk"""" to Unclear,
                """"client_id":"Desk","preferred_username":"service-account-Desk"""" to Unclear,
                """"client_id":"desk","preferred_username":"Service-account-desk"""" to Unclear,
            )
        }

        "a user name of the service account's form with a letter beyond ASCII, with a client id and without one" {
            for (name in listOf(
                "\u017fervice-account-desk",
                "service-account-des\u212a",
                "serv\u0131ce-account-desk",
                "serv\u0130ce-account-desk",
            )) {
                each(
                    """"client_id":"desk","preferred_username":"$name"""" to Unclear,
                    """"sub":"s-1","preferred_username":"$name"""" to Unclear,
                )
            }
            each(
                """"client_id":"É-desk","preferred_username":"service-account-é-desk"""" to Unclear,
                """"client_id":"é-desk","preferred_username":"service-account-é-desk"""" to Client("é-desk"),
            )
        }

        "two client ids that differ" {
            each(
                """"client_id":"desk","clientId":"portal","preferred_username":"service-account-desk"""" to Unclear,
                """"client_id":"desk","clientId":"Desk","preferred_username":"service-account-desk"""" to Unclear,
                """"client_id":"desk","clientId":"portal","preferred_username":"ada"""" to Unclear,
            )
        }

        "a person's user name, with a client id and without one" {
            each(
                """"sub":"s-1","preferred_username":"ada"""" to Person("ada"),
                """"sub":"s-1","preferred_username":"Ada"""" to Person("Ada"),
                """"sub":"s-1","preferred_username":"ada","client_id":"desk"""" to Person("ada"),
                """"sub":"s-1","preferred_username":"ada","clientId":"desk"""" to Person("ada"),
                """"sub":"s-1","preferred_username":"ada","azp":"desk"""" to Person("ada"),
                """"sub":"s-1","preferred_username":"desk","client_id":"desk"""" to Person("desk"),
                """"sub":"s-1","preferred_username":"my-service-account-desk"""" to Person("my-service-account-desk"),
            )
        }

        "neither a user name nor a client id" {
            each(
                """"sub":"s-1"""" to Unclear,
                """"sub":"s-1","azp":"desk"""" to Unclear,
            )
        }

        "a blank claim counts as absent" {
            each(
                """"sub":"s-1","preferred_username":" ","client_id":"desk"""" to Unclear,
                """"sub":"s-1","preferred_username":"","client_id":""""" to Unclear,
                """"sub":"s-1","preferred_username":"ada","client_id":" """" to Person("ada"),
                """"sub":"s-1","preferred_username":"service-account-desk","client_id":""""" to Unclear,
                """"client_id":"","clientId":"desk","preferred_username":"service-account-desk"""" to Client("desk"),
            )
        }

        "text that is no token" {
            for (text in listOf("", "x", "a.b", "a.b.c")) TokenHolder.of(text) shouldBe Unclear
        }
    })
