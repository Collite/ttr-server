// SPDX-License-Identifier: Apache-2.0
package org.tatrman.mcp.identity

/** Whose token it is: a client's own, or a person's. */
sealed interface TokenHolder {
    /** The client itself, known by its id as the token spells it. */
    data class Client(
        val id: String,
    ) : TokenHolder

    /** A person, known by the whole user name. */
    data class Person(
        val name: String,
    ) : TokenHolder

    /** The token does not say whose it is. No caller may be made of it. */
    data object Unclear : TokenHolder

    companion object {
        /** The reason a door gives when it refuses an [Unclear] token; safe to log and to return. */
        const val UNCLEAR = "unclear_holder"

        /** How Keycloak begins the user name of a client's service account; the client id follows in lower case. */
        private const val SERVICE_ACCOUNT_PREFIX = "service-account-"

        /**
         * Reads the claims of a token that a [BearerVerifier] has accepted.
         *
         * A token is a client's own when it carries the client's id (`client_id`, also written `clientId`) and the user
         * name of that client's service account: exactly `service-account-` and the client id with A to Z in lower
         * case. Any other token with a user name is a person's, unless the name has the service account's form.
         * [Unclear] are that form without its client id, a token without a user name, and two client ids that differ.
         * A blank claim counts as absent, and `azp` and `sub` decide nothing.
         */
        fun of(token: String): TokenHolder {
            val claims = IdentityResolver.claimsOf(token) ?: return Unclear
            val user = claims.text("preferred_username") ?: return Unclear
            val ids = listOfNotNull(claims.text("client_id"), claims.text("clientId")).distinct()
            val client = ids.firstOrNull()
            return when {
                ids.size > 1 -> Unclear
                client != null && user == serviceAccountOf(client) -> Client(client)
                // Without regard to case, unlike the comparison above.
                user.startsWith(SERVICE_ACCOUNT_PREFIX, ignoreCase = true) -> Unclear
                else -> Person(user)
            }
        }

        private fun serviceAccountOf(client: String): String =
            SERVICE_ACCOUNT_PREFIX +
                client.map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")
    }
}
