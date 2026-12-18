{{/*
Charon's contributions to the tatrman-service volume hooks. ⚑ These are the ITEM-level
hooks (`extraVolumes` / `extraVolumeMounts`): the library owns the `volumes:` /
`volumeMounts:` keys and composes every contributor under them, because a define name is
global to an umbrella render and a whole-block override silently erased the other chart's
volumes the moment a second chart needed one (RV-P3.3). Emit list items at the library's
indent — 8 spaces for volumes, 12 for volumeMounts — and nothing else.

Two independent, off-by-default features share these hooks, so the items are emitted when
EITHER is on:

  1. connections — the named-connection registry ConfigMap mounted read-only at
     connections.mountPath, gated on connections.configMapName. The ConfigMap is created
     by the deploying context (olymp), not templated here — its content carries ${ENV}
     credential tokens and is environment-specific.

  2. pluginDir (CH-D8 / CH-P3 T2b) — the platform secret-resolver adapter, mounted at
     runtime so the open image stays free of cz.tatrman bytes. An initContainer copies
     the adapter's jar(s) out of a platform-published image (pluginDir.image) into a
     shared emptyDir, which the main container reads as CHARON_PLUGIN_DIR. Optionally a
     secret volume (the FileSecretStore material) and a refs ConfigMap ride alongside.
     Gated on pluginDir.image; empty ⇒ no initContainer, no mount, env-default resolver.
     The initContainer itself is the library's (`tatrman-service.initContainers` composes
     it): this chart must not redefine that name, because a define is global to an umbrella
     render and the redefinition would replace the block for every subchart. Only the volume
     and mount it uses, `charon-plugins`, are declared here.
*/}}
{{- define "tatrman-service.extraVolumeMounts" -}}
{{- $conn := and .Values.connections .Values.connections.configMapName }}
{{- $plugin := and .Values.pluginDir .Values.pluginDir.image }}
{{- if or $conn $plugin }}
{{- if $conn }}
            - name: connections
              mountPath: {{ .Values.connections.mountPath }}
              readOnly: true
{{- end }}
{{- if $plugin }}
{{- with .Values.pluginDir }}
            - name: charon-plugins
              mountPath: {{ .mountPath }}
              readOnly: true
{{- if .secrets.secretName }}
            - name: charon-secret-mount
              mountPath: {{ .secrets.mountPath }}
              readOnly: true
{{- end }}
{{- if .refs.configMapName }}
            - name: charon-conn-refs
              mountPath: {{ .refs.mountPath }}
              readOnly: true
{{- end }}
{{- end }}
{{- end }}
{{- end }}
{{- end -}}
{{- define "tatrman-service.extraVolumes" -}}
{{- $conn := and .Values.connections .Values.connections.configMapName }}
{{- $plugin := and .Values.pluginDir .Values.pluginDir.image }}
{{- if or $conn $plugin }}
{{- if $conn }}
        - name: connections
          configMap:
            name: {{ .Values.connections.configMapName }}
{{- end }}
{{- if $plugin }}
{{- with .Values.pluginDir }}
        - name: charon-plugins
          emptyDir: {}
{{- if .secrets.secretName }}
        - name: charon-secret-mount
          secret:
            secretName: {{ .secrets.secretName }}
{{- end }}
{{- if .refs.configMapName }}
        - name: charon-conn-refs
          configMap:
            name: {{ .refs.configMapName }}
{{- end }}
{{- end }}
{{- end }}
{{- end }}
{{- end -}}
