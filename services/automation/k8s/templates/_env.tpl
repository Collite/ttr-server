{{/*
automation container env — AU contracts §8, as application.conf reads it (AUTOMATION_*). Secrets are
Secret refs only: the database password, the bundle repository's token and every TTR_CONN_<NAME>.
The four keys the service cannot start without fail the RENDER here, by name (`required`), so an
incomplete values file is a diff in olymp, not a crash loop on the cluster.
*/}}
{{- define "automation.env" -}}
- name: AUTOMATION_SERVER_PORT
  value: {{ .Values.ports.http | quote }}
- name: AUTOMATION_DB_HOST
  value: {{ required "automation: db.host is required" .Values.db.host | quote }}
- name: AUTOMATION_DB_PORT
  value: {{ .Values.db.port | quote }}
- name: AUTOMATION_DB_NAME
  value: {{ .Values.db.name | quote }}
- name: AUTOMATION_DB_USER
  value: {{ .Values.db.user | quote }}
- name: AUTOMATION_DB_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ required "automation: db.passwordSecret.name is required" .Values.db.passwordSecret.name }}
      key: {{ .Values.db.passwordSecret.key }}
- name: AUTOMATION_DOOR_QUERY_URL
  value: {{ .Values.door.queryUrl | quote }}
- name: AUTOMATION_DOOR_METADATA_URL
  value: {{ .Values.door.metadataUrl | quote }}
{{- with .Values.door.sidecarUrl }}
- name: AUTOMATION_DOOR_SIDECAR_URL
  value: {{ . | quote }}
{{- end }}
{{- with .Values.door.procedureRoutes }}
- name: AUTOMATION_DOOR_PROCEDURE_ROUTES
  value: {{ . | quote }}
{{- end }}
- name: AUTOMATION_GRPC_MAX_MESSAGE_SIZE_BYTES
  value: {{ .Values.grpc.maxMessageSizeBytes | int64 | quote }}
- name: AUTOMATION_MAX_REQUEST_BYTES
  value: {{ .Values.maxRequestBytes | int64 | quote }}
- name: AUTOMATION_DECIDE_SMALL_BYTES
  value: {{ .Values.decide.smallBytes | int64 | quote }}
- name: AUTOMATION_DECIDE_MAX_HELD_SHARE
  value: {{ .Values.decide.maxHeldShare | int64 | quote }}
- name: AUTOMATION_AUTH_JWKS_URL
  value: {{ required "automation: auth.jwksUrl is required" .Values.auth.jwksUrl | quote }}
- name: AUTOMATION_AUTH_ISSUER
  value: {{ required "automation: auth.issuer is required" .Values.auth.issuer | quote }}
{{- with .Values.auth.audience }}
- name: AUTOMATION_AUTH_AUDIENCE
  value: {{ . | quote }}
{{- end }}
{{- with .Values.auth.tokenUrl }}
- name: AUTOMATION_AUTH_TOKEN_URL
  value: {{ . | quote }}
{{- end }}
{{- with .Values.auth.authorMap }}
- name: AUTOMATION_AUTHOR_MAP
  value: {{ . | quote }}
{{- end }}
{{- with .Values.auth.refreshRoles }}
- name: AUTOMATION_AUTH_REFRESH_ROLES
  value: {{ join "," . | quote }}
{{- end }}
{{- if hasKey (.Values.bundle.previews | default dict) "refreshRoles" }}
{{- fail "automation: bundle.previews.refreshRoles is not a value of this chart; it is previews.refreshRoles" }}
{{- end }}
{{- with .Values.previews.refreshRoles }}
- name: AUTOMATION_PREVIEWS_REFRESH_ROLES
  value: {{ join "," . | quote }}
{{- end }}
{{- with .Values.bundle.git.url }}
- name: AUTOMATION_BUNDLE_GIT_URL
  value: {{ . | quote }}
{{- end }}
- name: AUTOMATION_BUNDLE_GIT_BRANCH
  value: {{ .Values.bundle.git.branch | quote }}
{{- with .Values.bundle.git.path }}
- name: AUTOMATION_BUNDLE_GIT_PATH
  value: {{ . | quote }}
{{- end }}
{{- if .Values.bundle.git.tokenSecret.name }}
- name: AUTOMATION_BUNDLE_GIT_TOKEN
  valueFrom:
    secretKeyRef:
      name: {{ .Values.bundle.git.tokenSecret.name }}
      key: {{ .Values.bundle.git.tokenSecret.key }}
{{- end }}
{{- with .Values.engine }}
{{- if .url }}
- name: AUTOMATION_ENGINE_URL
  value: {{ .url | quote }}
{{- end }}
{{- if .ca }}
- name: AUTOMATION_ENGINE_CA
  value: {{ .ca | quote }}
{{- end }}
{{- end }}
- name: AUTOMATION_REPLICAS
  value: {{ .Values.replicaCount | quote }}
{{- /* The pod's name owns the locks of the workflow jobs it runs. */}}
- name: HOSTNAME
  valueFrom:
    fieldRef:
      fieldPath: metadata.name
- name: AUTOMATION_ENGINE_LONGEST_STEP_SECONDS
  value: {{ .Values.engine.longestStepSeconds | quote }}
{{- /* int64: Helm reads a number as a float, and would write a large one as 1.6777216e+07. */}}
- name: AUTOMATION_STAGING_EXPIRY_HOURS
  value: {{ .Values.staging.expiryHours | int64 | quote }}
- name: AUTOMATION_STAGING_MAX_OUTPUT_BYTES
  value: {{ .Values.staging.maxOutputBytes | int64 | quote }}
{{- if ne .Values.staging.kind "local" }}
- name: AUTOMATION_STAGING_KIND
  value: {{ .Values.staging.kind | quote }}
- name: AUTOMATION_STAGING_URL
{{- if .Values.staging.urlSecret.name }}
  valueFrom:
    secretKeyRef:
      name: {{ .Values.staging.urlSecret.name }}
      key: {{ .Values.staging.urlSecret.key }}
{{- else }}
  value: {{ required "automation: staging.url or staging.urlSecret.name is required for a shared staging store" .Values.staging.url | quote }}
{{- end }}
{{- if eq .Values.staging.kind "seaweed" }}
- name: AUTOMATION_STAGING_BUCKET
  value: {{ required "automation: staging.bucket is required for seaweed" .Values.staging.bucket | quote }}
{{- end }}
{{- end }}
- name: AUTOMATION_VERDICTS_SINK
  value: {{ .Values.verdicts.sink | quote }}
- name: AUTOMATION_PAUSED
  value: {{ .Values.paused | quote }}
- name: AUTOMATION_CALLBACKS_WINDOW_HOURS
  value: {{ .Values.callbacks.windowHours | int64 | quote }}
{{- with .Values.callbacks.credentials }}
- name: AUTOMATION_CALLBACKS_CREDENTIALS
  value: {{ join "," . | quote }}
{{- end }}
- name: AUTOMATION_RAW_ENABLED
  value: {{ .Values.raw.enabled | quote }}
{{- with .Values.llm }}
{{- if .gatewayUrl }}
- name: AUTOMATION_LLM_GATEWAY_URL
  value: {{ .gatewayUrl | quote }}
- name: AUTOMATION_LLM_COMPLETIONS_PATH
  value: {{ .completionsPath | quote }}
- name: AUTOMATION_LLM_GATEWAY_KEY
  valueFrom:
    secretKeyRef:
      name: {{ required "automation: llm.gatewayKeySecret.name is required with llm.gatewayUrl" .gatewayKeySecret.name }}
      key: {{ .gatewayKeySecret.key }}
- name: AUTOMATION_LLM_COST_CENTER
  value: {{ required "automation: llm.costCenter is required with llm.gatewayUrl" .costCenter | quote }}
- name: AUTOMATION_LLM_CALLS_AT_ONCE
  value: {{ .callsAtOnce | quote }}
- name: AUTOMATION_LLM_MAX_CALLS_PER_STEP
  value: {{ .maxCallsPerStep | int64 | quote }}
{{- end }}
{{- end }}
{{- with .Values.ops.pauseRoles }}
- name: AUTOMATION_OPS_PAUSE_ROLES
  value: {{ join "," . | quote }}
{{- end }}
{{- with .Values.ops.checkRoles }}
- name: AUTOMATION_OPS_CHECK_ROLES
  value: {{ join "," . | quote }}
- name: AUTOMATION_CHECKS_PARALLEL
  value: {{ $.Values.checks.parallel | int64 | quote }}
- name: AUTOMATION_CHECKS_CASE_TIMEOUT
  value: {{ $.Values.checks.caseTimeout | quote }}
{{- end }}
{{- with .Values.ops.reviewRoles }}
- name: AUTOMATION_OPS_REVIEW_ROLES
  value: {{ join "," . | quote }}
{{- end }}
{{- with .Values.ops.approveRoles }}
- name: AUTOMATION_OPS_APPROVE_ROLES
  value: {{ join "," . | quote }}
{{- end }}
{{- $ca := .Values.previewAuthorityCa | default dict }}
{{- if ne (empty $ca.configMapName) (empty (or $ca.authorityKey $ca.tokenKey)) }}
{{- fail "automation: previewAuthorityCa requires a configMapName and at least one of authorityKey and tokenKey" }}
{{- end }}
{{- $caDir := include "tatrman-service.previewAuthorityCaDir" . }}
{{- if $ca.authorityKey }}
- name: AUTOMATION_CHANGE_PREVIEW_AUTHORITY_CA_FILE
  value: {{ printf "%s/authority.pem" $caDir | quote }}
{{- end }}
{{- if $ca.tokenKey }}
- name: AUTOMATION_CHANGE_PREVIEW_TOKEN_CA_FILE
  value: {{ printf "%s/token.pem" $caDir | quote }}
{{- end }}
{{- range .Values.credentials }}
- name: {{ printf "TTR_CONN_%s" .name }}
  valueFrom:
    secretKeyRef:
      name: {{ .secretName }}
      key: {{ .secretKey }}
{{- end }}
- name: OTEL_SERVICE_NAME
  value: {{ .Values.telemetry.serviceName | quote }}
- name: OTEL_ENABLED_AUTOMATION
  value: {{ .Values.telemetry.enabled | quote }}
{{- if and .Values.telemetry.enabled .Values.telemetry.otlpHost }}
- name: OTEL_EXPORTER_OTLP_HOST
  value: {{ .Values.telemetry.otlpHost | quote }}
- name: OTEL_EXPORTER_OTLP_GRPC_PORT
  value: {{ .Values.telemetry.otlpGrpcPort | default 4317 | quote }}
{{- end }}
{{- with .Values.extraEnv }}
{{- toYaml . | nindent 0 }}
{{- end }}
{{- end -}}
