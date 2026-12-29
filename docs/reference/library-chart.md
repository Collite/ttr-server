# tatrman-service library chart

`shared/charts/tatrman-service` is a Helm library chart (`type: library`, version `0.1.0`). It
renders nothing on its own. Every per-service chart under `<component>/k8s` depends on it and
includes its named templates, so the Deployment and Service shape, the probes, labels, scheduling
and the shared volume mounts are written once. The umbrella chart `helm/tatrman-server` pulls the
per-service charts in as subcharts; its values are documented in the
[umbrella values contract](https://github.com/Collite/ttr-server/blob/master/helm/tatrman-server/values-contract.md).

## A service chart

```
<component>/k8s/
├── Chart.yaml            # type: application, depends on tatrman-service
├── values.yaml           # image, ports, probes, resources, extraEnv
└── templates/
    ├── deployment.yaml   # {{ include "tatrman-service.deployment" . }}
    ├── service.yaml      # {{ include "tatrman-service.service" . }}
    └── _env.tpl          # define "<chart name>.env": the container env
```

The dependency stanza in `Chart.yaml` (every chart sits three levels below the repository root):

```yaml
dependencies:
  - name: tatrman-service
    version: 0.1.0
    repository: "file://../../../shared/charts/tatrman-service"
```

The container `env:` block is the one part each service writes itself. The library includes the
template named `<.Chart.Name>.env` under `env:` with `nindent 12`, so the chart defines it with its
items at column 0:

```gotemplate
{{- define "translate.env" -}}
- name: TRANSLATE_SERVER_PORT
  value: {{ .Values.ports.http | quote }}
{{- with .Values.extraEnv }}
{{- toYaml . | nindent 0 }}
{{- end }}
{{- end -}}
```

## Named templates

| Template | Emits |
|---|---|
| `tatrman-service.deployment` | The Deployment: one container named after the chart, ports `http`, `grpc` (if set) and `ports.extra`, the env hook, probes, resources, the volumes below, scheduling. |
| `tatrman-service.service` | The Service: `http`, `grpc` (if set) and every `ports.extra` entry with its optional `appProtocol`; port equals target port. |
| `tatrman-service.name`, `.fullname`, `.labels`, `.selectorLabels` | Names and the `app.kubernetes.io/*` and `helm.sh/chart` labels, from the consuming chart's name and versions. |
| `tatrman-service.image` | `<image.repository>:<tag>`; the tag is `image.tag`, else the umbrella's `global.image.tag`, else the chart's `appVersion`. |
| `tatrman-service.configFragmentConfigMap` | The ConfigMap of the config fragment (see below); a chart includes it from a one-line template. |
| `tatrman-service.grpcNetworkPolicy` | The NetworkPolicy of a service's ports, when `networkPolicy.enabled` is set: the pods of `networkPolicy.grpcFrom` may reach the gRPC port, everyone the HTTP port. An empty `grpcFrom` is refused. Each port of `ports.extra` needs a list `networkPolicy.<name>From` (`[]` admits nobody); without it the chart does not render. A chart includes it from a one-line template. |
| `tatrman-service.lexiconPath`, `.lexiconPaths`, `.lexiconCount` | For the env hook: the in-container path of the first lexicon archive, all paths comma-separated, and their number. |
| `tatrman-service.fe-configmap`, `.fe-deployment`, `.fe-service`, `.httproute` | A frontend shape (nginx SPA with a runtime ConfigMap and an optional Gateway API `HTTPRoute`). No chart in this repository uses the first three. |

## Values it reads

| Key | Meaning |
|---|---|
| `replicaCount` | Replicas. |
| `strategy` | Deployment strategy (optional). |
| `image.repository`, `image.tag`, `image.pullPolicy` | The image; an empty tag falls back as described above. |
| `imagePullSecrets` | Pull secrets (optional). |
| `nameOverride`, `fullnameOverride` | Name overrides (optional). |
| `ports.http` | Container port, Service port and probe port. |
| `ports.grpc` | gRPC port; unset for an HTTP-only service. |
| `ports.extra` | Further listeners, `[{name, port, appProtocol}]` (for example the query service's Flight SQL port). |
| `service.type` | Service type, normally `ClusterIP`. |
| `envFrom` | Container `envFrom` (optional). |
| `serviceAccount.name` | Runs the pod as this ServiceAccount (optional; the chart must create it). |
| `podAnnotations` | Extra pod annotations. |
| `startupProbe.{path, initialDelaySeconds, periodSeconds, failureThreshold}` | HTTP startup probe (optional). |
| `readinessProbe.{path, initialDelaySeconds, periodSeconds, failureThreshold}` | HTTP readiness probe. |
| `livenessProbe.{path, initialDelaySeconds, periodSeconds}` | HTTP liveness probe. |
| `resources` | Container resources. |
| `nodeSelector`, `affinity`, `tolerations` | Scheduling. |
| `global.image.tag` | Set by the umbrella; the product-wide image tag. |

## Optional mounts

Helm template names are global in an umbrella render, so two charts that override the same hook
would erase each other. The library therefore owns `volumes:` and `volumeMounts:` and renders each
contributor below only when its value is set. With none set, the Deployment renders without
volumes.

| Values | Mounts |
|---|---|
| `lexicon.configMapName`, `lexicon.configMapNames`, `lexicon.key`, `lexicon.mountPath` | Compiled lexicon archives from ConfigMaps, read-only. The first at `lexicon.mountPath`, each further one at `<mountPath>.d/<configMapName>`. |
| `packs.configMapName`, `packs.mountPath` | Rule packs from a ConfigMap. |
| `lists.configMapName`, `lists.mountPath` | Gazetteer lists from a ConfigMap. |
| `pack.image`, `pack.pullPolicy`, `pack.path` (default `/pack`) | A domain-pack image: an init container copies its `/pack` into an `emptyDir` mounted read-only at `pack.path`. |
| `configFragment.content`, `configFragment.mountPath` (default `/etc/tatrman/conf.d`), `configFragment.key` (default `overlay.conf`) | A HOCON fragment for a JVM service. The ConfigMap starts with `include classpath("application.conf")` followed by `content`; the container gets `JAVA_TOOL_OPTIONS=-Dconfig.file=<path>`, and a checksum annotation rolls the pods when the content changes. |
| `previewAuthorityCa.configMapName`, `.authorityKey`, `.tokenKey` | A CA bundle mounted at `/etc/tatrman/preview-ca` (`authority.pem`, `token.pem`). |

The library also owns `initContainers:`. It renders the `pack.image` init container above, and the
secret-resolver plugin's (`pluginDir.image`, `pluginDir.mountPath`): an init container copies the jars
of a separately published image into an `emptyDir` that the service reads as its plugin directory.
No chart redefines `tatrman-service.initContainers`: a redefinition replaces the block for every
subchart of an umbrella render, and `scripts/helm-guards.sh` refuses it. A chart that needs another
init container adds a contributor to the library, behind values that are off by default.

A chart can add its own volume items through the `tatrman-service.extraVolumes` and
`tatrman-service.extraVolumeMounts` hooks (list items only, indented 8 and 12 spaces). Only one chart
in an umbrella render may override a given one of these two hooks.

## Render and check

`file://` dependencies are vendored before rendering; the vendored `charts/` directories and
`Chart.lock` files are build artifacts and are not committed.

```sh
scripts/helm-deps.sh                                   # vendor the library into every chart, then the umbrella
helm template translate services/translate/k8s         # render one chart
just charts                                            # lint the umbrella, compare with the goldens, run the guards
just charts-golden                                     # regenerate the goldens after an intended change
```

Deployment is done with the umbrella chart `helm/tatrman-server`.
