{{/*
docwh-store container env: probe/http ports + OTel + the lexicon archive path + DB extraEnv.
ports.http is the probe port (7260); ports.grpc is the HTTP API port (7261).
*/}}
{{- define "docwh-store.env" -}}
- name: DOCWH_STORE_PROBE_PORT
  value: {{ .Values.ports.http | quote }}
- name: DOCWH_STORE_HTTP_PORT
  value: {{ .Values.ports.grpc | quote }}
- name: OTEL_SERVICE_NAME
  value: {{ .Values.telemetry.serviceName | quote }}
- name: OTEL_ENABLED_DOCWH_STORE
  value: {{ .Values.telemetry.enabled | quote }}
{{- if and .Values.telemetry.enabled .Values.telemetry.endpoint }}
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: {{ .Values.telemetry.endpoint | quote }}
{{- end }}
{{- if include "tatrman-service.lexiconEnabled" . }}
# the concept mirror's source: the mounted archive (the same gate as the library chart's volume)
- name: DOCWH_STORE_CONCEPTS_ARCHIVE_PATH
  value: {{ include "tatrman-service.lexiconPath" . | quote }}
{{- end }}
{{- with .Values.extraEnv }}
{{- toYaml . | nindent 0 }}
{{- end }}
{{- end -}}
