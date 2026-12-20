# Run locally

There is no all-in-one compose file: the Server is Kubernetes-native. Locally you either run single services from the
build, or install a subset of the umbrella chart into a throwaway kind cluster.

## Run one Kotlin service from the build

Every Kotlin service has the Gradle `run` task. Service defaults point at peers on `localhost`, so services started
side by side find each other.

1. Start `metadata`. With no configuration it clones and serves the public Hartland demo model
   (`Collite/ttr-demo`, sub-path `model`):

   ```bash
   ./gradlew :services:metadata:run
   ```

2. Check it worked: `/ready` answers `200` once the model has loaded, and `/status` shows what each source loaded.

   ```bash
   curl -fsS http://localhost:7260/ready
   curl -fsS http://localhost:7260/status
   ```

3. Start a service that reads the model, for example `translate` (it reads `metadata` on `localhost:7261` by
   default):

   ```bash
   ./gradlew :services:translate:run
   ```

Ports and environment variables of each service are on its [unit page](../reference/configuration.md). To serve your
own model instead of Hartland, set `METADATA_GIT_REMOTE_URI`, `METADATA_GIT_BRANCH` and `METADATA_GIT_SUBDIR` (see
[metadata](../reference/units/metadata.md#configuration)).

## Run a Python service

Python units run from their folder with uv. morph-studio has its own recipe and guide:
[run morph-studio](run-morph-studio.md). For the others, see the unit's page for the entry point and settings.

## Install a subset in a local kind cluster

The CI's `helm-install` job does exactly this; the same commands work on your machine. You need
[kind](https://kind.sigs.k8s.io/), `kubectl`, Helm (CI uses v4.3.3) and bash 4 or newer (`scripts/helm-deps.sh`
uses `mapfile`).

1. Create a cluster:

   ```bash
   kind create cluster --name ttr-local
   ```

2. Vendor the chart dependencies (offline, deterministic; the output is gitignored):

   ```bash
   scripts/helm-deps.sh
   ```

3. Install the light subset of `values-kind-ci.yaml`: metadata (serving the Hartland demo model), query, translate,
   validate, identity, health and a development identity provider. Workers, the LLM gateway, the MCP doors and the
   understanding layer are off because they need external backing.

   ```bash
   helm install ttr helm/tatrman-server -n ttr-local --create-namespace \
     -f helm/tatrman-server/deploy/values-kind-ci.yaml --wait --timeout 8m
   ```

4. Check it worked:

   ```bash
   kubectl -n ttr-local get pods
   kubectl -n ttr-local port-forward svc/health 7000:7000 &
   curl -fsS http://localhost:7000/health/all
   ```

5. Remove it: `kind delete cluster --name ttr-local`.

## BI tools

To try Superset or a JDBC client against the Flight SQL edge, see [connect Superset](connect-superset.md) and
[connect Flight SQL clients](connect-flight-sql-clients.md).
