# Issue LLM gateway keys

Issue, list, revoke and rotate the `ttrk-` keys that callers use on the LLM gateway's data plane (`/v1/*`). The keys
are managed through the gateway's admin plane, `/admin/keys`, which accepts a realm JWT carrying the admin role
(`llm-gateway-admin` by default). The data plane validates the keys itself.

## Prerequisites

- The gateway runs with its database and the admin plane enabled:

    | Env var | Value |
    |---|---|
    | `LLM_GATEWAY_DB_ENABLED` | `true` (plus `LLM_GATEWAY_DB_HOST`, `_PORT`, `_NAME`, `_USER`, `_PASSWORD`) |
    | `LLM_GATEWAY_ADMIN_ENABLED` | `true` |
    | `LLM_GATEWAY_ADMIN_REALM_PUBLIC_KEY` | the realm's RS256 public key, base64 X.509 (in Keycloak: Realm Settings → Keys → RS256 → Public key) |
    | `LLM_GATEWAY_ADMIN_ISSUER`, `LLM_GATEWAY_ADMIN_AUDIENCE` | the issuer and audience the admin token must carry (checked when set) |
    | `LLM_GATEWAY_ADMIN_ROLE` | the admin realm role, default `llm-gateway-admin` |

    Without these the `/admin/keys` routes are not mounted (`404`).
- The team you issue for is listed in the gateway's `governance.yaml`.
- A realm client or user that holds the admin role. `curl` and `jq`.

`$GW` below is the gateway base URL, for example `http://localhost:7280`.

## Steps

1. Get an admin token, for example with the client-credentials grant of a client that holds the admin role:

    ```bash
    export KC=https://keycloak.example/realms/tatrman
    export TOKEN=$(curl -s -X POST "$KC/protocol/openid-connect/token" \
      -d grant_type=client_credentials \
      -d client_id=llm-gateway-admin-cli \
      -d client_secret="$KC_CLIENT_SECRET" | jq -r .access_token)
    ```

    The gateway checks the token's signature, expiry, issuer and audience, and the admin role. A token without the
    role gets `403`; a missing or invalid token `401`.

2. Issue a key for a team:

    ```bash
    curl -s -X POST "$GW/admin/keys" \
      -H "Authorization: Bearer $TOKEN" \
      -H 'Content-Type: application/json' \
      -d '{"team":"<team>","name":"<team>-prod"}'
    ```

    The answer is `201` with `{id, key, team, name, created_at}`. **The plaintext `key` is shown only here**: store
    it in your secret manager now; the gateway keeps only its SHA-256 hash. Hand it to the caller, which sends it as
    `Authorization: Bearer ttrk-…`. An unknown team is `400`.

3. List keys (omit `?team=` to list every team's):

    ```bash
    curl -s "$GW/admin/keys?team=<team>" -H "Authorization: Bearer $TOKEN"
    ```

    Each entry has `id`, `team`, `name`, `created_at`, `revoked_at` and `last_used_at`, never the plaintext or hash.

4. Revoke a key (for example a leaked one):

    ```bash
    curl -s -X DELETE "$GW/admin/keys/<key-id>" -H "Authorization: Bearer $TOKEN" -o /dev/null -w '%{http_code}\n'
    ```

    The answer is `204`, also when repeated. The key stops working within 30 seconds (the validator's cache).

## Rotate a team onto a new key

1. Issue the new key (step 2) and roll it out to the caller.
2. List the team's keys (step 3) and wait until `last_used_at` advances on the new key.
3. Revoke the old key (step 4). A caller still on the old key gets `401` within 30 seconds.

## Check it worked

Call the data plane with the key:

```bash
curl -s "$GW/v1/models" -H "Authorization: Bearer ttrk-…" -o /dev/null -w '%{http_code}\n'
```

`200` means the key is valid; `401` means it is unknown or revoked.

## See also

- [LLM gateway overview](../overview/llm-gateway.md): keys, teams and attribution headers.
- [llm-gateway unit reference](../reference/units/llm-gateway.md)
