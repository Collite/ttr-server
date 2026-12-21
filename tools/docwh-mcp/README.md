# Document Warehouse MCP

This adapter exposes fourteen Library tools on port 7262. It forwards calls
to Store (default `docwh-store:7261`) under the caller's mart scope. The optional
retrieval upstream applies only to `library.getContext`. A failed upstream
request can fall back to Store once. The service token for notebook creation
is used only after the administrator check. The administrator role is
`docwh.mcp.auth.admin-role` (`DOCWH_MCP_AUTH_ADMIN_ROLE`), default `kantheon-admin`;
set it to the role your realm grants its administrators.

`library.listNotebooks` forwards the caller's `bearer` argument to Store.
Store verifies the identity and lists notebooks visible by ownership or a visibility
role, with each notebook's walk fields. An authenticated caller without visible marts
receives an empty list. Missing credentials and Store's notebook identity refusal
yield `PERMISSION_DENIED`. Other upstream errors retain their existing handling.
User listing requires both an explicit issuer and an explicit audience in Store.
See the [Store README](../../services/docwh-store/README.md) for the settings.

Run the isolated tests from the Server root with
`./gradlew :tools:docwh-mcp:test :tools:docwh-mcp:ktlintCheck`. They use
synthetic callers and simulated peers. The module uses Server's capabilities
client, shared protobufs, Ktor, logging and telemetry libraries.

Registration is disabled unless `CAPABILITIES_MCP_URL` is set. Use the
exploded resources layout, as in Gradle's run task. The manifest loader
enumerates a directory and does not discover tools inside a standalone JAR.
Run outside the chart, the tools advertise `http://docwh-mcp:7262`; set
`DOCWH_MCP_SERVICE_ENDPOINT` when the registry needs another address. The chart sets
it to the release's own service in its namespace, and an estate's value wins.
A heartbeat 404 restores the same tool registration. Other errors leave its ID
unchanged.
