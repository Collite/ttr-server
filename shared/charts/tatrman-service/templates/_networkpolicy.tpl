{{/*
Who may reach the gRPC port. A module opts in with a one-line `templates/networkpolicy.yaml` that includes this, and
says in `networkPolicy.grpcFrom` which pods call it. OFF unless `networkPolicy.enabled` is set. It does something only
in a cluster that enforces network policies.

A port of `ports.extra` is not the gRPC port and has a list of its own, named after the port: a port `flight` reads
`networkPolicy.flightFrom`. The list has to be there, for a port that no rule names is shut to everybody; `[]` says
that this is meant.

The HTTP port stays open: probes, metrics and health boards come from outside the call path.
*/}}
{{- define "tatrman-service.grpcNetworkPolicy" -}}
{{- if and .Values.networkPolicy .Values.networkPolicy.enabled }}
{{- if not .Values.networkPolicy.grpcFrom }}
{{- fail (printf "%s: networkPolicy.grpcFrom is empty, which would admit every caller" (include "tatrman-service.fullname" .)) }}
{{- end }}
{{- range .Values.ports.extra }}
{{- if not (kindIs "slice" (get $.Values.networkPolicy (printf "%sFrom" .name))) }}
{{- fail (printf "%s: networkPolicy.%sFrom is not a list: port %s (%v) has no other rule. Name who may call it, or set [] for nobody" (include "tatrman-service.fullname" $) .name .name .port) }}
{{- end }}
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
    {{- range .Values.ports.extra }}
    {{- /* An empty list gets no rule at all: a rule with an empty `from` would admit everybody. */}}
    {{- $port := .port }}
    {{- with get $.Values.networkPolicy (printf "%sFrom" .name) }}
    - from:
        {{- toYaml . | nindent 8 }}
      ports:
        - { protocol: TCP, port: {{ $port }} }
    {{- end }}
    {{- end }}
    - ports:
        - { protocol: TCP, port: {{ .Values.ports.http }} }
{{- end }}
{{- end -}}
