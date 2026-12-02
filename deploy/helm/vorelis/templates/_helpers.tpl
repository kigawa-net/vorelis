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

{{/*
One recording bot Deployment. A Discord bot account can be connected to only one voice channel per guild, so
multiple simultaneous channels need multiple accounts and therefore multiple Deployments (ADR 0035).

Arguments:
  root      the top-level context ($)
  name      Deployment name suffix (for example "bot" or "bot-2")
  component app.kubernetes.io/component label; must be unique per bot because it is part of the selector
  bot       merged bot values (see values.yaml bot / bot.additional)
*/}}
{{- define "vorelis.botDeployment" -}}
{{- $root := .root -}}
{{- $bot := .bot -}}
{{- $labels := dict "release" $root.Release.Name "component" .component -}}
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ $root.Release.Name }}-{{ .name }}
  labels:
    {{- include "vorelis.selectorLabels" $labels | nindent 4 }}
    vorelis.kigawa.net/role: bot
spec:
  replicas: 1
  strategy:
    type: Recreate
  selector:
    matchLabels:
      {{- include "vorelis.selectorLabels" $labels | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "vorelis.selectorLabels" $labels | nindent 8 }}
        vorelis.kigawa.net/role: bot
      annotations:
        checksum/config: {{ include (print $root.Template.BasePath "/configmap.yaml") $root | sha256sum }}
    spec:
      {{- with $root.Values.imagePullSecrets }}
      imagePullSecrets:
        {{- toYaml . | nindent 8 }}
      {{- end }}
      {{- with $root.Values.serviceAccountName }}
      serviceAccountName: {{ . | quote }}
      {{- end }}
      nodeSelector:
        kubernetes.io/os: linux
        kubernetes.io/arch: amd64
      {{- if eq $root.Values.spool.accessMode "ReadWriteOnce" }}
      affinity:
        nodeAffinity:
          requiredDuringSchedulingIgnoredDuringExecution:
            nodeSelectorTerms:
              - matchExpressions:
                  - key: kubernetes.io/hostname
                    operator: In
                    values:
                      - {{ required "spool.nodeHostname is required with ReadWriteOnce" $root.Values.spool.nodeHostname | quote }}
      {{- end }}
      securityContext:
        runAsNonRoot: true
        runAsUser: 10001
        runAsGroup: 10001
        seccompProfile:
          type: RuntimeDefault
        fsGroup: 10001
        fsGroupChangePolicy: OnRootMismatch
      terminationGracePeriodSeconds: 45
      containers:
        - name: bot
          image: {{ $bot.image | quote }}
          imagePullPolicy: {{ $root.Values.imagePullPolicy }}
          securityContext:
            allowPrivilegeEscalation: false
            capabilities:
              drop: [ALL]
          envFrom:
            - configMapRef:
                name: {{ $root.Release.Name }}-config
          env:
            {{- include "vorelis.secretEnv" (dict "name" (required "secrets.database is required" $root.Values.secrets.database) "keys" (list "VORELIS_DB_PASSWORD")) | nindent 12 }}
            {{- include "vorelis.secretEnv" (dict "name" (required (printf "VORELIS_TOKEN Secret is required for bot %s" .name) $bot.secretName) "keys" (list "VORELIS_TOKEN")) | nindent 12 }}
            - name: VORELIS_GUILD_ID
              value: {{ $bot.guildId | quote }}
            - name: VORELIS_CHANNEL_ID
              value: {{ $bot.channelId | quote }}
            - name: VORELIS_AUTO_START
              value: {{ $bot.autoStart | quote }}
            - name: VORELIS_SEGMENT_SECONDS
              value: {{ $bot.segmentSeconds | quote }}
            - name: VORELIS_RECONNECT_ATTEMPTS
              value: {{ $bot.reconnectAttempts | quote }}
            - name: VORELIS_RECONNECT_INITIAL_MS
              value: {{ $bot.reconnectInitialMs | quote }}
            - name: VORELIS_LEASE_TTL_SECONDS
              value: {{ $bot.leaseTtlSeconds | quote }}
            - name: VORELIS_INSTANCE_ID
              value: {{ $bot.instanceId | quote }}
            {{- if $root.Values.otel.endpoint }}
            - name: VORELIS_OTEL_ENDPOINT
              value: {{ $root.Values.otel.endpoint | quote }}
            - name: VORELIS_OTEL_SAMPLE_RATIO
              value: {{ $root.Values.otel.sampleRatio | quote }}
            {{- end }}
            {{- if $root.Values.metrics.enabled }}
            {{- include "vorelis.secretEnv" (dict "name" (required "secrets.metrics is required when metrics.enabled" $root.Values.secrets.metrics) "keys" (list "VORELIS_METRICS_TOKEN")) | nindent 12 }}
            {{- end }}
          {{- if $root.Values.metrics.enabled }}
          ports:
            - name: metrics
              containerPort: {{ $root.Values.metrics.port }}
          {{- end }}
          volumeMounts:
            - name: spool
              mountPath: /app/spool
      volumes:
        - name: spool
          persistentVolumeClaim:
            claimName: {{ $root.Release.Name }}-spool
{{- end }}
