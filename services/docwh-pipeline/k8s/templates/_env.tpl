{{/* docwh-pipeline container env: HTTP/GRPC ports + OTel + the two DBs' URLs (secretKeyRef) + the pack path
     (when a pack image is mounted, the same gate as the library chart's pack volume) + downstream/storage extraEnv. */}}
{{- define "docwh-pipeline.env" -}}
- name: DOCWH_PIPELINE_HTTP_PORT
  value: {{ .Values.ports.http | quote }}
- name: DOCWH_PIPELINE_GRPC_PORT
  value: {{ .Values.ports.grpc | quote }}
- name: OTEL_SERVICE_NAME
  value: {{ .Values.telemetry.serviceName | quote }}
- name: OTEL_ENABLED_DOCWH_PIPELINE
  value: {{ .Values.telemetry.enabled | quote }}
{{- if and .Values.telemetry.enabled .Values.telemetry.endpoint }}
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: {{ .Values.telemetry.endpoint | quote }}
{{- end }}
{{- with .Values.pipelineDb }}{{- if .urlSecret }}
- name: DOCWH_PIPELINE_PIPELINE_DB_URL
  valueFrom:
    secretKeyRef:
      name: {{ .urlSecret | quote }}
      key: {{ .urlKey | default "url" | quote }}
{{- end }}{{- end }}
{{- with .Values.catalogDb }}{{- if .urlSecret }}
- name: DOCWH_PIPELINE_CATALOG_DB_URL
  valueFrom:
    secretKeyRef:
      name: {{ .urlSecret | quote }}
      key: {{ .urlKey | default "url" | quote }}
{{- end }}{{- end }}
{{- if and .Values.pack .Values.pack.image }}
- name: DOCWH_PIPELINE_PACK_PATH
  value: {{ .Values.pack.path | quote }}
{{- end }}
{{- with .Values.extraEnv }}
{{- toYaml . | nindent 0 }}
{{- end }}
{{- end -}}
