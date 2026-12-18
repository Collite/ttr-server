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
{{- with .Values.extraEnv }}
{{- toYaml . | nindent 0 }}
{{- end }}
{{- end -}}
