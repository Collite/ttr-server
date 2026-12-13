# charon chart

The Helm chart of [charon](../../../docs/reference/units/charon.md), a thin wrapper over the shared `tatrman-service`
library chart, installed by the umbrella chart `helm/tatrman-server` under the value key `charon`.

- Image `ghcr.io/collite/charon`; ports HTTP 7250 and gRPC 7251 (container, service and probe target).
- **Storage wiring** (object-store endpoint, Redis URL, connections path) is in the `extraEnv` defaults.
- **Credentials:** `envFrom` reads the Secret `charon-db-credentials` (`optional: true`), which supplies the `${ENV}`
  tokens of the named-connection file. The deploying environment creates it; this chart does not.
- **Connections file:** set `connections.configMapName` to a ConfigMap holding `connections.yaml`; it is mounted
  read-only at `connections.mountPath` (`/etc/charon`). Empty by default, so a default install boots with the object
  store and Redis only. The ConfigMap is environment-specific and created by the deploying context, not templated here.
- **Secret-store adapter:** `pluginDir.image` names an image whose jars an init container copies into
  `pluginDir.mountPath` (`CHARON_PLUGIN_DIR`); empty by default. `pluginDir.requireResolver` sets
  `CHARON_REQUIRE_SECRET_RESOLVER`.
- The chart uses the library default rolling update.

`k8s/base/` and `k8s/overlays/local/` are a Kustomize variant of the same deployment for a local cluster.
