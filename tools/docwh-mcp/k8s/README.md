# docwh-mcp Helm chart

```yaml
module: docwh-mcp
image: ghcr.io/collite/docwh-mcp   # jib
ports: { http: 7262 }
needs:
  downstream: [ docwh-store, capabilities-mcp ]   # DOCWH_MCP_STORE_HOST=docwh-store:7261; CAPABILITIES_MCP_URL=http://capabilities-mcp:7501
```

The MCP edge over docwh-store. The container and Service port is named `http`; telemetry is off by default. Readiness
probes `/ready`, liveness `/health`.

The chart is a thin consumer of the `tatrman-service` library chart. It is also an opt-in subchart of the umbrella chart
(`docwh-mcp.enabled`, off by default).

## Notes

- `mcp.dnsRebindingProtection` (default `false`) sets `MCP_DNS_REBINDING_PROTECTION`. The service's own default is on, and
  then allows only the `localhost`, `127.0.0.1` and `[::1]` host names; a cluster reaches the service by its in-cluster
  host name, which the check would refuse.
- `extraEnv` replaces the default list, so repeat the three defaults (`DOCWH_MCP_STORE_HOST`, `DOCWH_MCP_STORE_PORT`,
  `CAPABILITIES_MCP_URL`) beside any addition. Without `CAPABILITIES_MCP_URL` the service stops registering its
  capabilities, and says nothing.
- `DOCWH_MCP_SERVICE_ENDPOINT`, the address the tools advertise in the registry, is set by the chart to this release's own
  service in its own namespace (`http://<service>.<namespace>.svc.cluster.local:<port>`). An estate that names the
  variable in `extraEnv` keeps its value, and the chart adds no second entry.

## Check

```sh
helm dependency build tools/docwh-mcp/k8s && helm lint tools/docwh-mcp/k8s
helm template check tools/docwh-mcp/k8s
```
