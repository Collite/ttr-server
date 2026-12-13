# identity

The user and role directory and OPA bundle server: it syncs users and roles from Keycloak and an ERP into its own
PostgreSQL (or reads a JSON file) and serves `GET /whois` and `GET /bundle/{type}/roles.tar.gz` on HTTP port 7110.
It enriches roles; it is never an identity authority.

Documentation: [identity](../../docs/reference/units/identity.md)
