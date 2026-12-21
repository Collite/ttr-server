{{/* docwh-mcp container env. */}}
{{- define "docwh-mcp.env" -}}
- name: MCP_DNS_REBINDING_PROTECTION
  value: {{ .Values.mcp.dnsRebindingProtection | quote }}
- name: DOCWH_MCP_PORT
  value: {{ .Values.ports.http | quote }}
- name: OTEL_SERVICE_NAME
  value: {{ .Values.telemetry.serviceName | quote }}
- name: OTEL_ENABLED_DOCWH_MCP
  value: {{ .Values.telemetry.enabled | quote }}
{{- if and .Values.telemetry.enabled .Values.telemetry.endpoint }}
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: {{ .Values.telemetry.endpoint | quote }}
{{- end }}
{{- /* The address the tools advertise in the registry: this release's own service, in its own namespace.
       An estate that names the variable in extraEnv keeps its value, and no second entry is rendered. */ -}}
{{- $hasEndpoint := false }}
{{- range .Values.extraEnv }}
{{- if eq .name "DOCWH_MCP_SERVICE_ENDPOINT" }}{{- $hasEndpoint = true }}{{- end }}
{{- end }}
{{- if not $hasEndpoint }}
- name: DOCWH_MCP_SERVICE_ENDPOINT
  value: {{ printf "http://%s.%s.svc.cluster.local:%v" (include "tatrman-service.fullname" .) .Release.Namespace .Values.ports.http | quote }}
{{- end }}
{{- with .Values.extraEnv }}
{{- toYaml . | nindent 0 }}
{{- end }}
{{- end -}}
