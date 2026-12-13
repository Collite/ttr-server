# Install with Helm

The whole Server installs as one Helm release of the umbrella chart `helm/tatrman-server`. Each service is a
subchart over the shared `tatrman-service` library chart and is switched on with `<key>.enabled`. The supported values
are the chart's [values contract](https://github.com/Collite/ttr-server/blob/master/helm/tatrman-server/values-contract.md);
keys not listed there are not promised.

## From this checkout

1. Vendor the subchart dependencies (offline; needs bash 4 or newer):

   ```bash
   scripts/helm-deps.sh
   ```

2. Write a values file that enables what you need and points the services at your backing (databases, identity
   provider, LLM provider). Start from the contract's value keys; `helm/tatrman-server/deploy/values-kind-ci.yaml` is a
   working minimal example.

3. Install or upgrade:

   ```bash
   helm upgrade --install ttr helm/tatrman-server -n <namespace> --create-namespace -f <your-values>.yaml
   ```

4. Check it worked: every enabled pod is Ready, and the health rollup answers `200`:

   ```bash
   kubectl -n <namespace> get pods
   kubectl -n <namespace> port-forward svc/health 7000:7000 &
   curl -fsS http://localhost:7000/health/all
   ```

## From the published chart

Released chart versions are pushed to `oci://ghcr.io/collite/charts` (see [release](release.md#the-umbrella-chart)):

```bash
helm upgrade --install ttr oci://ghcr.io/collite/charts/tatrman-server --version <chart-version> \
  -n <namespace> --create-namespace -f <your-values>.yaml
```

## Image tags

`global.image.tag` applies to every image unless a service sets `<key>.image.tag`; with neither, the chart's
`appVersion` is used. The four NLP backends are pinned individually. Value keys are chart names and differ from image
names for some services (for example `fuzzy` is the `lex-matcher` image, `whois` is `identity`); the contract's §1.1
table maps them.

## Before you change the chart

Render and check locally with `just charts` (lint, golden output, render guards). After an intended change, regenerate
the golden output with `just charts-golden` and review the diff.
