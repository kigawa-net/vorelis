{{- define "vorelis.selectorLabels" -}}
app.kubernetes.io/name: vorelis
app.kubernetes.io/instance: {{ .release }}
app.kubernetes.io/component: {{ .component }}
{{- end }}

{{- define "vorelis.secretEnv" -}}
{{- range .keys }}
- name: {{ . }}
  valueFrom:
    secretKeyRef:
      name: {{ $.name | quote }}
      key: {{ . }}
{{- end }}
{{- end }}
