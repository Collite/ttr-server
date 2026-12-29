#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Render guards the golden fixtures cannot show: values a chart must REFUSE to render. Each case renders the
# umbrella with one bad setting and expects `helm template` to fail with the chart's own sentence; the default
# renders are the golden check's (scripts/helm-golden.sh).
#
#   scripts/helm-guards.sh       (CI: the `helm` job, after the golden check)
set -euo pipefail

cd "$(dirname "$0")/.."
CHART="helm/tatrman-server"
scripts/helm-deps.sh >/dev/null

rc=0
# expect_refusal <name> <expected message fragment> <helm --set args...>
expect_refusal() {
  local name="$1" expected="$2"
  shift 2
  local out
  if out=$(helm template tatrman-server "$CHART" --namespace ttr-server -f "$CHART/fixtures/values-minimal.yaml" "$@" 2>&1); then
    echo "✗ $name: rendered, but the chart should refuse it" >&2
    rc=1
  elif grep -qF "$expected" <<<"$out"; then
    echo "✓ $name refused"
  else
    echo "✗ $name: refused for another reason:" >&2
    echo "$out" >&2
    rc=1
  fi
}

# BI (C-1) — the Flight edge keeps a statement's ticket in the pod that started it.
expect_refusal "query: Flight edge on two replicas" "the Flight edge is single-replica" \
  --set query.flight.enabled=true --set query.flight.auth.issuer=https://keycloak.example.com/realms/r \
  --set query.replicaCount=2
# …and one replica with the edge on renders.
helm template tatrman-server "$CHART" --namespace ttr-server -f "$CHART/fixtures/values-minimal.yaml" \
  --set query.flight.enabled=true --set query.flight.auth.issuer=https://keycloak.example.com/realms/r \
  >/dev/null && echo "✓ query: Flight edge on one replica renders" || rc=1

# BI (C-6, review-123 R4) — receipts are best effort: their password Secret is optional, so a missing one costs
# receipts, not the door (a required secretKeyRef holds the container in CreateContainerConfigError).
receipts=$(helm template tatrman-server "$CHART" --namespace ttr-server -f "$CHART/fixtures/values-minimal.yaml" \
  --set query.flight.enabled=true --set query.flight.auth.issuer=https://keycloak.example.com/realms/r \
  --set query.flight.receipts.db.host=pg --set query.flight.receipts.db.passwordSecret.name=pg-query \
  | grep -A6 'name: QUERY_RECEIPTS_DB_PASSWORD' || true)
if grep -q 'optional: true' <<<"$receipts"; then
  echo "✓ query: the receipts password Secret is optional"
else
  echo "✗ query: the receipts password secretKeyRef is required — a missing Secret stops the door:" >&2
  echo "$receipts" >&2
  rc=1
fi

# #261 / review-184 — the world requirement must remain an opt-in chart setting.
worlds_default=$(helm template tatrman-server "$CHART" --namespace ttr-server \
  -f "$CHART/fixtures/values-minimal.yaml")
worlds_on=$(helm template tatrman-server "$CHART" --namespace ttr-server \
  -f "$CHART/fixtures/values-minimal.yaml" --set query.requireWorld=true)
if ! grep -q 'name: QUERY_REQUIRE_WORLD' <<<"$worlds_default" && \
  grep -A1 'name: QUERY_REQUIRE_WORLD' <<<"$worlds_on" | grep -q 'value: "true"'; then
  echo "✓ query: requireWorld is off by default and emits true only when opted in"
else
  echo "✗ query: requireWorld environment does not match the opt-in setting" >&2
  rc=1
fi

# More than one process at a time, whether by the count or by a rolling update, needs a staging store they share.
AUTOMATION=(--set automation.enabled=true -f "$CHART/fixtures/values-automation.yaml")
SHARED=(--set automation.staging.kind=redis --set automation.staging.url=redis://redis:6379/0)
SHARING="automation: more than one replica, or a RollingUpdate, needs a shared staging store"
expect_refusal "automation: two replicas on local staging" "$SHARING" "${AUTOMATION[@]}" --set automation.replicaCount=2
expect_refusal "automation: a rolling update on local staging" "$SHARING" \
  "${AUTOMATION[@]}" --set automation.strategy.type=RollingUpdate
expect_refusal "automation: no replica" "automation: replicaCount must be 1 or more" \
  "${AUTOMATION[@]}" --set automation.replicaCount=0
expect_refusal "automation: an unknown staging store" "automation: staging.kind must be local, redis or seaweed" \
  "${AUTOMATION[@]}" --set automation.staging.kind=s3
expect_refusal "automation: a shared store without its address" "automation: staging.url or staging.urlSecret.name is required" \
  "${AUTOMATION[@]}" --set automation.staging.kind=redis
expect_refusal "automation: seaweed without a bucket" "automation: staging.bucket is required" \
  "${AUTOMATION[@]}" --set automation.staging.kind=seaweed --set automation.staging.url=http://seaweed:8333
expect_refusal "automation: a grace period shorter than a step" "automation: terminationGracePeriodSeconds must be at least 330" \
  "${AUTOMATION[@]}" --set automation.engine.longestStepSeconds=300

automation_deployment() {
  helm template tatrman-server "$CHART" --namespace ttr-server "${AUTOMATION[@]}" "$@" \
    --show-only charts/automation/templates/deployment.yaml
}
# expect_lines <name> <render> <an extended regular expression per line that must be there>...
expect_lines() {
  local name="$1" render line
  render=$(tr '\n' '~' <<<"$2")
  shift 2
  for line in "$@"; do
    if ! grep -qE -e "$line" <<<"$render"; then
      echo "✗ $name: not in the render: $line" >&2
      rc=1
      return
    fi
  done
  echo "✓ $name"
}
# The heap's share of the pod's memory (`jvm.maxRamPercentage`), in the one variable that the config fragment does not set.
# metadata stands for the charts that set no share; dispatch has a config fragment too.
deployment_of() { # <subchart> <helm args...>
  local chart="$1"
  shift
  helm template tatrman-server "$CHART" --namespace ttr-server -f "$CHART/fixtures/values-minimal.yaml" "$@" \
    --show-only "charts/$chart/templates/deployment.yaml"
}
heap_share() { # <percent> → the pattern of the line
  echo "- name: JDK_JAVA_OPTIONS~ +value: \"-XX:MaxRAMPercentage=$1\"~"
}
# expect_heap_lines <name> <how many> <render>
expect_heap_lines() {
  local found
  found=$(grep -c 'name: JDK_JAVA_OPTIONS' <<<"$3" || true)
  if [ "$found" = "$2" ]; then
    echo "✓ $1"
  else
    echo "✗ $1: JDK_JAVA_OPTIONS is there $found times, not $2" >&2
    rc=1
  fi
}
expect_heap_lines "a chart without a heap share renders no JVM option" 0 "$(deployment_of metadata)"
expect_lines "a chart with a heap share renders it" \
  "$(deployment_of metadata --set metadata.jvm.maxRamPercentage=62.5)" "$(heap_share 62.5)"
expect_lines "the heap share stands beside the config fragment's own variable" \
  "$(deployment_of dispatch --set dispatch.jvm.maxRamPercentage=40 --set dispatch.configFragment.content=a=1)" \
  "$(heap_share 40)" '- name: JAVA_TOOL_OPTIONS~ +value: "-Dconfig.file='
own=$(deployment_of metadata --set metadata.jvm.maxRamPercentage=40 \
  --set-json 'metadata.extraEnv=[{"name":"JDK_JAVA_OPTIONS","value":"-Xmx700m"}]')
expect_heap_lines "an own JDK_JAVA_OPTIONS in extraEnv is the only one" 1 "$own"
expect_lines "an own JDK_JAVA_OPTIONS in extraEnv is kept" "$own" '- name: JDK_JAVA_OPTIONS~ +value: -Xmx700m~'

arenas='- name: MALLOC_ARENA_MAX~ +value: "2"~'
own=$(deployment_of metadata --set metadata.jvm.mallocArenas=2 \
  --set-json 'metadata.extraEnv=[{"name":"MALLOC_ARENA_MAX","value":"7"}]')
if [ "$(grep -c 'name: MALLOC_ARENA_MAX' <<<"$own" || true)" = 1 ]; then
  echo "✓ an own MALLOC_ARENA_MAX in extraEnv is the only one"
else
  echo "✗ an own MALLOC_ARENA_MAX in extraEnv does not stand alone" >&2
  rc=1
fi
expect_lines "an own MALLOC_ARENA_MAX in extraEnv is kept" "$own" '- name: MALLOC_ARENA_MAX~ +value: "?7"?~'

expect_lines "automation: the heap share, the arenas and the memory limit they were measured with" \
  "$(automation_deployment)" "$(heap_share 40)" "$arenas" 'limits:~ +cpu: "1"~ +memory: 1536Mi~'

owner="- name: HOSTNAME~ +valueFrom:~ +fieldRef:~ +fieldPath: metadata.name~"
expect_lines "automation: one replica with Recreate" "$(automation_deployment)" \
  '~  replicas: 1~' '~  strategy:~    type: Recreate~' '~      terminationGracePeriodSeconds: 150~' "$owner" \
  '- name: AUTOMATION_REPLICAS~ +value: "1"~' '- name: AUTOMATION_ENGINE_LONGEST_STEP_SECONDS~ +value: "120"~' \
  '- name: AUTOMATION_STAGING_EXPIRY_HOURS~ +value: "72"~' \
  '- name: AUTOMATION_STAGING_MAX_OUTPUT_BYTES~ +value: "16777216"~'
expect_lines "automation: the staging store's bounds as set" \
  "$(automation_deployment --set automation.staging.expiryHours=100 --set automation.staging.maxOutputBytes=33554432)" \
  '- name: AUTOMATION_STAGING_EXPIRY_HOURS~ +value: "100"~' \
  '- name: AUTOMATION_STAGING_MAX_OUTPUT_BYTES~ +value: "33554432"~'
expect_refusal "automation: a preview's refresh roles in the wrong place" "it is previews.refreshRoles" \
  "${AUTOMATION[@]}" --set 'automation.bundle.previews.refreshRoles={studio}'
expect_lines "automation: who may refresh a preview" \
  "$(automation_deployment --set 'automation.previews.refreshRoles={analysts,studio}')" \
  '- name: AUTOMATION_PREVIEWS_REFRESH_ROLES~ +value: "analysts,studio"~'
# An LLM gateway is of use only with its key and the cost centre, and without one nothing of it is rendered.
LLM=(--set automation.llm.gatewayUrl=http://llm-gateway:7280)
expect_refusal "automation: an LLM gateway without its key" "automation: llm.gatewayKeySecret.name is required" \
  "${AUTOMATION[@]}" "${LLM[@]}" --set automation.llm.costCenter=orders-1
expect_refusal "automation: an LLM gateway without a cost centre" "automation: llm.costCenter is required" \
  "${AUTOMATION[@]}" "${LLM[@]}" --set automation.llm.gatewayKeySecret.name=llm
if [ -z "$(automation_deployment)" ] || grep -q AUTOMATION_LLM_ <<<"$(automation_deployment)"; then
  echo "✗ automation: a service without an LLM gateway has settings of one" >&2
  rc=1
else
  echo "✓ automation: no LLM gateway by default"
fi
expect_lines "automation: an LLM gateway with its key from a Secret" \
  "$(automation_deployment "${LLM[@]}" --set automation.llm.gatewayKeySecret.name=llm --set automation.llm.costCenter=orders-1)" \
  '- name: AUTOMATION_LLM_GATEWAY_URL~ +value: "http://llm-gateway:7280"~' \
  '- name: AUTOMATION_LLM_COMPLETIONS_PATH~ +value: "/v1/chat/completions"~' \
  '- name: AUTOMATION_LLM_GATEWAY_KEY~ +valueFrom:~ +secretKeyRef:~ +name: llm~ +key: key~' \
  '- name: AUTOMATION_LLM_COST_CENTER~ +value: "orders-1"~' \
  '- name: AUTOMATION_LLM_CALLS_AT_ONCE~ +value: "4"~' \
  '- name: AUTOMATION_LLM_MAX_CALLS_PER_STEP~ +value: "500"~'
expect_lines "automation: a rolling update of one replica on a shared store" \
  "$(automation_deployment "${SHARED[@]}" --set automation.strategy.type=RollingUpdate)" \
  '~  replicas: 1~' '~  strategy:~    type: RollingUpdate~'
expect_lines "automation: two replicas with a rolling update on a shared store" \
  "$(automation_deployment "${SHARED[@]}" --set automation.replicaCount=2 --set automation.strategy.type=RollingUpdate)" \
  '~  replicas: 2~' '~  strategy:~    type: RollingUpdate~' '~      terminationGracePeriodSeconds: 150~' "$owner" \
  '- name: AUTOMATION_REPLICAS~ +value: "2"~' '- name: AUTOMATION_STAGING_KIND~ +value: "redis"~' \
  '- name: AUTOMATION_STAGING_URL~ +value: "redis://redis:6379/0"~'
expect_lines "automation: two replicas on seaweed, its address from a Secret" \
  "$(automation_deployment --set automation.replicaCount=2 --set automation.staging.kind=seaweed \
    --set automation.staging.bucket=runs --set automation.staging.urlSecret.name=store)" \
  '- name: AUTOMATION_STAGING_URL~ +valueFrom:~ +secretKeyRef:~ +name: store~ +key: url~' \
  '- name: AUTOMATION_STAGING_BUCKET~ +value: "runs"~'

# The gRPC ports of dispatch and the PostgreSQL worker can be closed to all but their one caller; off by default.
policies_off=$(helm template tatrman-server "$CHART" --namespace ttr-server -f "$CHART/fixtures/values-minimal.yaml")
policies_on=$(helm template tatrman-server "$CHART" --namespace ttr-server -f "$CHART/fixtures/values-minimal.yaml" \
  --set dispatch.networkPolicy.enabled=true --set postgres.networkPolicy.enabled=true)
# <subchart> <caller> <gRPC port>: the pods the policy selects, the one caller, and the port it may reach
admits_only() {
  local policy
  policy=$(awk -v src="# Source: tatrman-server/charts/$1/templates/networkpolicy.yaml" \
    '$0 == src { on = 1; next } /^---$/ { on = 0 } on' <<<"$policies_on")
  [ "$(grep -c 'app.kubernetes.io/name: ' <<<"$policy")" = 3 ] &&
    grep -A2 'matchLabels:$' <<<"$policy" | grep -q "^      app.kubernetes.io/name: $1$" &&
    grep -A8 '    - from:$' <<<"$policy" | grep -q "app.kubernetes.io/name: $2$" &&
    grep -A8 '    - from:$' <<<"$policy" | grep -q "port: $3 }"
}
if ! grep -q 'kind: NetworkPolicy' <<<"$policies_off" && [ "$(grep -c '^kind: NetworkPolicy$' <<<"$policies_on")" = 2 ] &&
  admits_only dispatch query 7291 && admits_only postgres dispatch 7303; then
  echo "✓ dispatch and postgres: network policies are off by default and admit one caller each when on"
else
  echo "✗ dispatch and postgres: network policies do not match their setting" >&2
  rc=1
fi
expect_refusal "dispatch: a network policy that admits everybody" "networkPolicy.grpcFrom is empty" \
  --set dispatch.networkPolicy.enabled=true --set-json 'dispatch.networkPolicy.grpcFrom=[]'

# MW-P1 S1.5: optional CN configuration must remain compatible with legacy env values/Secret refs.
scripts/helm-metadata-cn.sh || rc=1
expect_refusal "metadata: CN DB Secret without a key" "CN Secret key is required for METADATA_CN_DB_PASSWORD" \
  --set metadata.cn.db.passwordSecret.name=cn-db --set metadata.cn.db.passwordSecret.key=
expect_refusal "metadata: CN PR Secret without a key" "CN Secret key is required for METADATA_CN_PR_TOKEN" \
  --set metadata.cn.promotion.github.tokenSecret.name=cn-pr --set metadata.cn.promotion.github.tokenSecret.key=

# A define name is global to an umbrella render: a chart that redefines a `tatrman-service.*` name replaces the
# library's block for EVERY subchart. The init containers are composed by the library, so no chart may redefine them.
if git grep -n 'define "tatrman-service.initContainers"' -- 'services' 'tools' 'workers' 'infra' 'connectors' | grep -q .; then
  echo "✗ a chart redefines tatrman-service.initContainers:" >&2
  git grep -n 'define "tatrman-service.initContainers"' -- 'services' 'tools' 'workers' 'infra' 'connectors' >&2
  rc=1
else
  echo "✓ no chart redefines tatrman-service.initContainers"
fi
# …and the two contributors reach their own pods in one umbrella render: charon's plugin init container and another
# unit's pack init container (fixtures/values-init-containers.yaml).
init_render=$(helm template tatrman-server "$CHART" --namespace ttr-server -f "$CHART/fixtures/values-init-containers.yaml")
init_names() { # <subchart> → the init container names of its Deployment
  awk -v src="# Source: tatrman-server/charts/$1/templates/deployment.yaml" '
    $0 == src { on = 1; next } /^---$/ { on = 0 }
    on && /^      initContainers:$/ { ic = 1; next }
    on && ic && /^        - name: / { print $3; next }
    on && ic && /^      [a-z]/ { ic = 0 }' <<<"$init_render"
}
if [ "$(init_names charon)" = "secret-resolver-plugin" ] && [ "$(init_names chrono)" = "pack" ]; then
  echo "✓ umbrella: charon's plugin init container and chrono's pack init container both render"
else
  echo "✗ umbrella: init containers lost (charon: '$(init_names charon)', chrono: '$(init_names chrono)')" >&2
  rc=1
fi

exit $rc
