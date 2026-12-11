const apiBase = (import.meta.env.VITE_API_BASE_URL ?? "").replace(/\/+$/, "")

export interface Guild {
  id: string
  discordId: string
  name: string
}

export interface AuditLogEntry {
  id: string
  action: string
  actorUserId: string | null
  details: Record<string, unknown>
  createdAt: string
}

export interface AuditLogQuery {
  limit: number
  offset: number
  action?: string
  from?: string
  to?: string
}

export interface RecordingSummary {
  id: string
  channelId: string
  status: string
  startedAt: string | null
  endedAt: string | null
  participantCount: number
  /** Post-processing stopped progressing: no job left to run, so it needs operator attention. */
  stuck?: boolean
  /** Still marked live but no bot process holds the channel lease: it will never resume. */
  orphaned?: boolean
  /** Completed but no audio segment was stored despite received tracks: the audio was lost. */
  silent?: boolean
  /** Terminal but a pipeline job failed permanently: an artifact may be missing. */
  failedJobs?: boolean
}

export interface LiveSession {
  id: string
  guildId: string
  guildName: string
  channelId: string
  channelName: string
  status: string
  startedAt: string | null
  /** Still marked live but no bot process holds the channel lease: it will never resume. */
  orphaned?: boolean
}

/** Post-processing that stopped progressing; the sidebar uses it to flag stalled recordings. */
export interface StuckSession {
  id: string
  guildId: string
  guildName: string
  channelId: string
  channelName: string
  status: string
  endedAt: string | null
}

export interface RecordingExport {
  id: string
  trackId: string | null
  format: string
  bytes: number
  createdAt: string
}

export interface RecordingGap {
  id: string
  /** null for a session-level gap that cannot be tied to a speaker. */
  trackId: string | null
  startMillis: number
  endMillis: number
  reason: string
}

export interface GapSummary {
  count: number
  totalMillis: number
  longestMillis: number
}

export interface RecordingJob {
  type: string
  status: string
  attempts: number
  maxAttempts: number
  runAt: string
  failed: boolean
}

export interface RecordingDetail extends Omit<RecordingSummary, "channelId" | "participantCount"> {
  channel: { id: string; discordId: string; name: string }
  participants: { id: string; userId: string; joinedAt: string; leftAt: string | null }[]
  tracks: { id: string; userId: string; ssrc: number; lastSeqNo: number | null; displayName?: string | null }[]
  segmentCount: number
  exports: RecordingExport[]
  gaps: RecordingGap[]
  gapSummary: GapSummary
  jobs?: RecordingJob[]
}

export interface Transcript {
  language: string | null
  model: string | null
  text: string | null
  durationSeconds: number | null
  segments: { startMillis: number; endMillis: number; text: string; userId?: string | null }[]
  userNames?: Record<string, string>
}

export interface MeetingSummary {
  model: string | null
  markdown: string
  createdAt: string
}

export interface ChatMessage {
  id: string
  messageId: string
  userId: string
  displayName: string | null
  offsetMillis: number
  text: string
  createdAt: string
}

export interface ServerSettings {
  version: string
  retention: { enabled: boolean; days: number; sweepSeconds: number }
  stt: { enabled: boolean }
  summary: { enabled: boolean }
  webhook: { configured: boolean }
  metrics: { enabled: boolean }
  /** null = not set in the API's environment; the bot applies its own default. */
  recording: { segmentSeconds: number | null; reconnectAttempts: number | null; gapMinMillis: number | null }
}

export interface SearchResult {
  recordingId: string
  transcriptId: string
  segmentId: string
  startMillis: number
  endMillis: number
  text: string
  userId: string | null
}

export interface SearchResponse {
  query: string
  results: SearchResult[]
}

export interface SummarySearchResult {
  recordingId: string
  transcriptId: string
  summaryId: string
  excerpt: string
  model: string | null
  createdAt: string
}

export interface SummarySearchResponse {
  query: string
  results: SummarySearchResult[]
}

export interface PolicySettings {
  enabled: boolean
  targetChannels: string[]
  minimumMembers: number
  startDelaySeconds: number
  stopDelaySeconds: number
  excludedChannels: string[]
  excludedUsers: string[]
  allowedRoleIds: string[]
  maximumDurationSeconds: number | null
}

export interface Policies {
  guildId: string
  configured: boolean
  default: PolicySettings
  overrides: {
    channelId: string
    discordChannelId: string
    overrides: Partial<PolicySettings>
    settings: PolicySettings
  }[]
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly fields: Record<string, string> = {},
  ) {
    super(message)
  }
}

async function fail(response: Response): Promise<never> {
  const body = await response.json().catch(() => null)
  throw new ApiError(
    response.status,
    body?.error?.code ?? "request_failed",
    body?.error?.message ?? `HTTP ${response.status}`,
    body?.error?.fields ?? {},
  )
}

async function put<T>(path: string, body: unknown): Promise<T> {
  const response = await fetch(apiBase + "/api/v1" + path, {
    method: "PUT",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  })
  return response.ok ? response.json() : fail(response)
}

async function post<T>(path: string): Promise<T> {
  const response = await fetch(apiBase + "/api/v1" + path, { method: "POST", credentials: "include" })
  return response.ok ? response.json() : fail(response)
}

async function get<T>(path: string, signal: AbortSignal): Promise<T> {
  const response = await fetch(apiBase + "/api/v1" + path, { credentials: "include", signal })
  return response.ok ? response.json() : fail(response)
}

async function del<T>(path: string): Promise<T> {
  const response = await fetch(apiBase + "/api/v1" + path, { method: "DELETE", credentials: "include" })
  return response.ok ? response.json() : fail(response)
}

export const api = {
  settings: (signal: AbortSignal) => get<ServerSettings>("/settings", signal),
  live: (signal: AbortSignal) => get<LiveSession[]>("/live", signal),
  stuck: (signal: AbortSignal) => get<StuckSession[]>("/stuck", signal),
  me: (signal: AbortSignal) => get<{ userId: string; guilds: Guild[]; manageGuildIds?: string[] }>("/me", signal),
  auditLogs: (guildId: string, { limit, offset, action, from, to }: AuditLogQuery, signal: AbortSignal) => {
    const query = new URLSearchParams({ limit: String(limit), offset: String(offset) })
    if (action) query.set("action", action)
    if (from) query.set("from", from)
    if (to) query.set("to", to)
    return get<AuditLogEntry[]>(`/guilds/${encodeURIComponent(guildId)}/audit-logs?${query}`, signal)
  },
  policies: (guildId: string, signal: AbortSignal) =>
    get<Policies>(`/guilds/${encodeURIComponent(guildId)}/policies`, signal),
  savePolicy: (guildId: string, channelId: string | null, settings: Partial<PolicySettings>) =>
    put<Policies>(`/guilds/${encodeURIComponent(guildId)}/policies`, channelId ? { channelId, settings } : { settings }),
  channels: (guildId: string, signal: AbortSignal) =>
    get<RecordingDetail["channel"][]>(`/guilds/${encodeURIComponent(guildId)}/channels`, signal),
  recordings: (
    guildId: string, limit: number, offset: number, signal: AbortSignal,
    filter: { status?: string[]; hasTranscript?: boolean; stuck?: boolean; silent?: boolean; failedJobs?: boolean } = {},
  ) => {
    const query = new URLSearchParams({ guildId, limit: String(limit), offset: String(offset) })
    if (filter.status?.length) query.set("status", filter.status.join(","))
    if (filter.hasTranscript !== undefined) query.set("hasTranscript", String(filter.hasTranscript))
    if (filter.stuck) query.set("stuck", "true")
    if (filter.silent) query.set("silent", "true")
    if (filter.failedJobs) query.set("failedJobs", "true")
    return get<RecordingSummary[]>(`/recordings?${query}`, signal)
  },
  search: (guildId: string, q: string, limit: number, offset: number, signal: AbortSignal) => {
    const query = new URLSearchParams({ guildId, q, limit: String(limit), offset: String(offset) })
    return get<SearchResponse>(`/search?${query}`, signal)
  },
  searchSummaries: (guildId: string, q: string, limit: number, offset: number, signal: AbortSignal) => {
    const query = new URLSearchParams({ guildId, q, limit: String(limit), offset: String(offset) })
    return get<SummarySearchResponse>(`/search/summaries?${query}`, signal)
  },
  recording: (id: string, signal: AbortSignal) =>
    get<RecordingDetail>(`/recordings/${encodeURIComponent(id)}`, signal),
  /** Requests deletion; the server answers 202 and a worker removes audio and rows asynchronously. */
  deleteRecording: (id: string) =>
    del<{ status: string }>(`/recordings/${encodeURIComponent(id)}`),
  /** Puts a stalled or failed post-processing job back on the queue; 409 when there is nothing to requeue. */
  requeueRecording: (id: string) =>
    post<{ status: string; queued: string[] }>(`/recordings/${encodeURIComponent(id)}/requeue`),
  /** Starts post-processing for an orphaned live session (no lease holder); 409 when not orphaned or jobs run. */
  finishRecording: (id: string) =>
    post<{ status: string }>(`/recordings/${encodeURIComponent(id)}/finish`),
  transcript: (id: string, signal: AbortSignal) =>
    get<Transcript>(`/recordings/${encodeURIComponent(id)}/transcript`, signal),
  summary: (id: string, signal: AbortSignal) =>
    get<MeetingSummary>(`/recordings/${encodeURIComponent(id)}/summary`, signal),
  chat: (id: string, signal: AbortSignal) =>
    get<ChatMessage[]>(`/recordings/${encodeURIComponent(id)}/chat`, signal),
  exportUrl: (recordingId: string, exportId: string, disposition: "inline" | "attachment", signal: AbortSignal) =>
    get<{ url: string; expiresInSeconds: number }>(
      `/recordings/${encodeURIComponent(recordingId)}/exports/${encodeURIComponent(exportId)}/download?disposition=${disposition}`,
      signal,
    ),
  /** 同一オリジンで API が S3 のオブジェクトを中継する URL（Cookie 認証）。 */
  exportContentUrl: (recordingId: string, exportId: string, download = false) =>
    `${apiBase}/api/v1/recordings/${encodeURIComponent(recordingId)}/exports/${encodeURIComponent(exportId)}/content${download ? "?download=1" : ""}`,
}

export function discordLoginUrl(returnTo: string) {
  return `${apiBase}/api/v1/auth/discord/login?${new URLSearchParams({ redirect: returnTo })}`
}
