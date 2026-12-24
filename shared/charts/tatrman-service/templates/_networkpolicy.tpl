{{/*
Who may reach the gRPC port. A module opts in with a one-line `templates/networkpolicy.yaml` that includes this, and
says in `networkPolicy.grpcFrom` which pods call it. OFF unless `networkPolicy.enabled` is set. It does something only
in a cluster that enforces network policies.

The HTTP port stays open: probes, metrics and health boards come from outside the call path.
*/}}
{{- define "tatrman-service.grpcNetworkPolicy" -}}
{{- if and .Values.networkPolicy .Values.networkPolicy.enabled }}
{{- if not .Values.networkPolicy.grpcFrom }}
{{- fail (printf "%s: networkPolicy.grpcFrom is empty, which would admit every caller" (include "tatrman-service.fullname" .)) }}
{{- end }}
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: {{ include "tatrman-service.fullname" . }}
  labels:
    {{- include "tatrman-service.labels" . | nindent 4 }}
spec:
  podSelector:
    matchLabels:
      {{- include "tatrman-service.selectorLabels" . | nindent 6 }}
  policyTypes: [Ingress]
  ingress:
    - from:
        {{- toYaml .Values.networkPolicy.grpcFrom | nindent 8 }}
      ports:
        - { protocol: TCP, port: {{ .Values.ports.grpc }} }
    - ports:
        - { protocol: TCP, port: {{ .Values.ports.http }} }
{{- end }}
{{- end -}}
