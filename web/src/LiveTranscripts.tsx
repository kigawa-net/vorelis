import { Fragment, useEffect, useRef, useState } from "react"
import { Link, useLoaderData, useNavigation, useRevalidator, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api } from "./api"
import { formatClock, formatDuration, formatElapsed, formatNumber, formatTime } from "./format"
import { PageHeading } from "./PageHeading"
import { StatusBadge } from "./Recordings"

export const liveStatuses = ["RECORDING", "RECONNECTING", "CONNECTING"]
export const liveRefreshMillis = 10_000
const gapReasonLabels: Record<string, string> = {
  "packet.loss": "パケットロス",
  "voice.disconnected": "接続断",
}

type TrackProgress = { advanced: boolean | null; lastAdvancedAt: number | null }
const liveLimit = 100
export const transcriptPageSize = 20

async function loadList(
  request: Request,
  filter: { status?: string[]; hasTranscript?: boolean },
  limit: number,
  pageSize: number,
) {
  const { searchParams } = new URL(request.url)
  const requestedGuild = searchParams.get("guildId")
  const { guilds } = await api.me(request.signal)
  const guildId = guilds.find((guild) => guild.id === requestedGuild)?.id ?? guilds[0]?.id
  const requestedOffset = Number(searchParams.get("offset"))
  const offset = pageSize > 0 && requestedGuild === guildId && Number.isSafeInteger(requestedOffset) &&
    requestedOffset > 0 && requestedOffset <= Number.MAX_SAFE_INTEGER - pageSize &&
    requestedOffset % pageSize === 0
    ? requestedOffset
    : 0
  const [recordings, channels] = guildId
    ? await Promise.all([
        api.recordings(guildId, limit, offset, request.signal, filter),
        api.channels(guildId, request.signal),
      ])
    : [[], []]
  return { guilds, guildId, offset, recordings, channels }
}

export const loadLive = async ({ request }: LoaderFunctionArgs) => {
  const list = await loadList(request, { status: liveStatuses }, liveLimit, 0)
  const stalledOnly = new URL(request.url).searchParams.get("stalled") === "1"
  // The list endpoint is summary-only; fetch details for the (few) active sessions so the page can
  // show live progress (segments, tracks, gaps). A session may finish between the two calls.
  const [details, live, stuck] = await Promise.all([
    Promise.all(
      list.recordings.map((recording) => api.recording(recording.id, request.signal).catch(() => null)),
    ),
    // The overviews of other guilds and stalled post-processing are a nicety;
    // never fail the page because of them.
    api.live(request.signal).catch(() => []),
    api.stuck(request.signal).catch(() => []),
  ])
  return { ...list, details, live, stuck, stalledOnly }
}
export const loadTranscripts = ({ request }: LoaderFunctionArgs) =>
  loadList(request, { hasTranscript: true }, transcriptPageSize + 1, transcriptPageSize)

function transcriptSearch(guildId: string, offset: number) {
  const params = new URLSearchParams({ guildId })
  if (offset) params.set("offset", String(offset))
  return params
}

function liveSearch(guildId: string, stalledOnly: boolean) {
  const params = new URLSearchParams({ guildId })
  if (stalledOnly) params.set("stalled", "1")
  return params
}

function transcriptRecordingSearch(guildId: string, offset: number) {
  const params = transcriptSearch(guildId, offset)
  params.set("from", "transcripts")
  return params
}

function GuildPicker({ guilds, guildId, keep = [] }: {
  guilds: { id: string; name: string; discordId: string }[]
  guildId: string
  keep?: string[]
}) {
  const [params, setSearchParams] = useSearchParams()
  return (
    <label className="guild-picker">
      Guild
      <select value={guildId} onChange={(event) => {
        const next = new URLSearchParams({ guildId: event.target.value })
        for (const key of keep) {
          const value = params.get(key)
          if (value != null) next.set(key, value)
        }
        setSearchParams(next)
      }}>
        {guilds.map((guild) => <option key={guild.id} value={guild.id}>{guild.name || guild.discordId}</option>)}
      </select>
    </label>
  )
}

export function LivePage() {
  const { guilds, guildId, recordings, channels, details, stalledOnly, live, stuck } = useLoaderData<typeof loadLive>()
  const [, setSearchParams] = useSearchParams()
  const revalidator = useRevalidator()
  const [now, setNow] = useState(() => Date.now())
  const [updatedAt, setUpdatedAt] = useState(() => Date.now())
  const channelNames = new Map(channels.map(({ id, name }) => [id, name]))
  const detailById = new Map(details.flatMap((detail) => detail ? [[detail.id, detail] as const] : []))
  // Track lastSeqNo between refreshes to tell "受信中" from "停止".
  const previousSequences = useRef(new Map<string, number | null>())
  const lastAdvancedAt = useRef(new Map<string, number>())
  const lastCheckedAt = useRef(0)
  const trackProgressRef = useRef(new Map<string, TrackProgress>())
  const [trackProgress, setTrackProgress] = useState(new Map<string, TrackProgress>())
  const [openId, setOpenId] = useState<string | null>(null)

  useEffect(() => {
    setUpdatedAt(Date.now())
  }, [recordings])

  useEffect(() => {
    const previous = previousSequences.current
    const priorProgress = trackProgressRef.current
    const checkedAt = Date.now()
    // Extra fetches from a filter change or manual refresh must not count as a missed interval.
    const due = checkedAt - lastCheckedAt.current >= liveRefreshMillis * 0.8
    const nextSequences = new Map<string, number | null>()
    const nextProgress = new Map<string, TrackProgress>()
    for (const detail of details) {
      if (!detail) continue
      for (const track of detail.tracks) {
        const key = `${detail.id}:${track.id}`
        const before = previous.get(key)
        const advanced = before === undefined ? null
          : track.lastSeqNo != null && before != null && track.lastSeqNo > before
        if (advanced) lastAdvancedAt.current.set(key, checkedAt)
        nextSequences.set(key, track.lastSeqNo)
        if (!due && before !== undefined && advanced !== true) {
          nextProgress.set(key, priorProgress.get(key) ?? {
            advanced: null,
            lastAdvancedAt: lastAdvancedAt.current.get(key) ?? null,
          })
        } else {
          nextProgress.set(key, { advanced, lastAdvancedAt: lastAdvancedAt.current.get(key) ?? null })
        }
      }
    }
    lastCheckedAt.current = checkedAt
    previousSequences.current = nextSequences
    trackProgressRef.current = nextProgress
    setTrackProgress(nextProgress)
  }, [details])

  useEffect(() => {
    const tick = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(tick)
  }, [])
  useEffect(() => {
    const poll = setInterval(() => { void revalidator.revalidate() }, liveRefreshMillis)
    return () => clearInterval(poll)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [revalidator.revalidate])

  const isStalled = (recording: { id: string }) => {
    const detail = detailById.get(recording.id)
    return detail?.tracks.some(
      (track) => trackProgress.get(`${recording.id}:${track.id}`)?.advanced === false,
    ) ?? false
  }
  const trackSummary = (recordingId: string) => {
    const detail = detailById.get(recordingId)
    if (!detail || detail.tracks.length === 0) return null
    let receiving = 0
    let stopped = 0
    let measuring = 0
    let oldestStall: number | null = null
    for (const track of detail.tracks) {
      const progress = trackProgress.get(`${recordingId}:${track.id}`)
      if (progress == null || progress.advanced === null) {
        measuring++
        continue
      }
      if (progress.advanced) {
        receiving++
        continue
      }
      stopped++
      if (progress.lastAdvancedAt != null) {
        oldestStall = oldestStall === null
          ? progress.lastAdvancedAt
          : Math.min(oldestStall, progress.lastAdvancedAt)
      }
    }
    return { total: detail.tracks.length, receiving, stopped, measuring, oldestStall }
  }
  const stalledRecordings = recordings.filter(isStalled)
  const stalledCount = stalledRecordings.length
  const orphanedCount = recordings.filter((recording) => recording.orphaned).length
  const visibleRecordings = stalledOnly ? stalledRecordings : recordings
  // Sessions running in a guild the user is not currently viewing; they would otherwise be invisible.
  const elsewhere = live.filter((session) => session.guildId !== guildId)
  const liveRecordingSearch = (id: string) => new URLSearchParams({
    guildId: id,
    from: "live",
    ...(stalledOnly ? { stalled: "1" } : {}),
  }).toString()

  // Surface stalls and stuck post-processing in the tab title so they are visible while another
  // tab is in front. "停止" is a stalled live reception on this page; "処理停止" is post-processing
  // that stopped progressing (same term as the Shell banner on other pages).
  const stuckCount = stuck.length
  useEffect(() => {
    const stalled = stalledCount > 0 ? `${formatNumber(stalledCount)} 停止` : null
    const processing = stuckCount > 0 ? `${formatNumber(stuckCount)} 処理停止` : null
    const warning = [stalled, processing].filter((part) => part != null).join("・")
    document.title = warning ? `⚠ ${warning} · Live sessions · Vorelis` : "Live sessions · Vorelis"
  }, [stalledCount, stuckCount])

  return (
    <>
      <PageHeading title="Live sessions" description="現在録音中・接続中のセッションです。10 秒ごとに自動更新します。">
        {guildId && <GuildPicker guilds={guilds} guildId={guildId} keep={["stalled"]} />}
        <span className="live-updated">最終更新 {new Date(updatedAt).toLocaleTimeString()}</span>
        <button type="button" onClick={() => { setNow(Date.now()); void revalidator.revalidate() }}
          disabled={revalidator.state === "loading"}>更新</button>
      </PageHeading>
      {stalledCount > 0 && (
        <div className="live-banner warning" role="alert">
          <span className="live-dot" aria-hidden="true" />
          <strong>{formatNumber(stalledCount)} セッション</strong>で音声の受信が止まっています
          {orphanedCount > 0 && (
            <span>ボットが保持していない録音が {formatNumber(orphanedCount)} 件あります（自然回復しません）</span>
          )}
          <ul className="live-banner-sessions">
            {stalledRecordings.slice(0, 3).map((recording) => {
              const summary = trackSummary(recording.id)
              const stoppedSeconds = summary?.oldestStall != null
                ? Math.max(0, Math.floor((now - summary.oldestStall) / 1000))
                : null
              return (
                <li key={recording.id}>
                  <Link to={{
                    pathname: `/recordings/${encodeURIComponent(recording.id)}`,
                    search: liveRecordingSearch(guildId).toString(),
                  }}>
                    {channelNames.get(recording.channelId) || "不明なチャンネル"}
                  </Link>
                  {stoppedSeconds != null
                    ? `（停止 ${formatNumber(stoppedSeconds)} 秒前から）`
                    : "（停止中）"}
                  {recording.orphaned ? "（保持なし）" : ""}
                </li>
              )
            })}
            {stalledRecordings.length > 3 && (
              <li>ほか {formatNumber(stalledRecordings.length - 3)} セッション</li>
            )}
          </ul>
        </div>
      )}
      {elsewhere.length > 0 && (
        <div className="live-banner" role="status">
          <span className="live-dot" aria-hidden="true" />
          他の Guild で <strong>{formatNumber(elsewhere.length)} 件</strong>録音中です
          <ul className="live-banner-sessions">
            {elsewhere.slice(0, 3).map((session) => (
              <li key={session.id}>
                <Link to={{ pathname: "/live", search: new URLSearchParams({ guildId: session.guildId }).toString() }}>
                  {session.guildName} / {session.channelName}
                </Link>
                {session.orphaned ? "（保持なし）" : ""}
              </li>
            ))}
            {elsewhere.length > 3 && <li>ほか {formatNumber(elsewhere.length - 3)} 件</li>}
          </ul>
        </div>
      )}
      {guildId && recordings.length > 0 && (
        <nav className="filter-chips" aria-label="セッションの受信状態で絞り込む">
          <button type="button" aria-pressed={!stalledOnly} onClick={() => setSearchParams(liveSearch(guildId, false))}>すべて</button>
          <button type="button" aria-pressed={stalledOnly} onClick={() => setSearchParams(liveSearch(guildId, true))}>
            受信停止のみ{stalledCount > 0 ? `（${formatNumber(stalledCount)}）` : ""}
          </button>
        </nav>
      )}
      <section className="panel" aria-label="録音中のセッション" aria-busy={revalidator.state === "loading"}>
        {guildId && visibleRecordings.length ? (
          <div className="table-scroll" role="region" aria-label="録音中のセッション" tabIndex={0}>
            <table>
              <thead>
                <tr>
                  <th>チャンネル</th><th>状態</th><th>開始時刻</th><th>経過時間</th><th>参加者数</th>
                  <th>セグメント</th><th>トラック</th><th>受信状況</th><th>欠損</th><th>内訳</th>
                </tr>
              </thead>
              <tbody>
                {visibleRecordings.map((recording) => {
                  const detail = detailById.get(recording.id)
                  const stalled = detail?.tracks.some(
                    (track) => trackProgress.get(`${recording.id}:${track.id}`)?.advanced === false,
                  )
                  const summary = trackSummary(recording.id)
                  return (
                    <Fragment key={recording.id}>
                      <tr className={stalled ? "live-row-warning" : undefined}>
                        <th scope="row">
                          <Link to={{
                            pathname: `/recordings/${encodeURIComponent(recording.id)}`,
                            search: liveRecordingSearch(guildId).toString(),
                          }}>
                            {channelNames.get(recording.channelId) || "不明なチャンネル"}
                          </Link>
                        </th>
                        <td data-label="状態"><StatusBadge status={recording.status} /></td>
                        <td data-label="開始時刻">{formatTime(recording.startedAt)}</td>
                        <td data-label="経過時間">{formatElapsed(recording.startedAt, now)}</td>
                        <td data-label="参加者数">{formatNumber(recording.participantCount)}</td>
                        <td data-label="セグメント">{detail ? formatNumber(detail.segmentCount) : "—"}</td>
                        <td data-label="トラック">{detail ? formatNumber(detail.tracks.length) : "—"}</td>
                        <td data-label="受信状況">
                          {summary == null ? "—"
                            : summary.measuring === summary.total ? "計測中"
                              : (
                                <>
                                  <span className={summary.stopped ? "live-track-status stopped" : "live-track-status receiving"}>
                                    {summary.stopped ? "停止" : "受信"}{" "}
                                    {formatNumber(summary.stopped || summary.receiving)}/{formatNumber(summary.total)}
                                  </span>
                                  {summary.oldestStall != null && (
                                    <span className="live-stall-age">
                                      （{formatNumber(Math.max(0, Math.floor((now - summary.oldestStall) / 1000)))} 秒前から）
                                    </span>
                                  )}
                                </>
                              )}
                          {recording.orphaned && (
                            <span className="live-stall-age">（保持なし）</span>
                          )}
                        </td>
                        <td data-label="欠損">{detail ? `${formatNumber(detail.gapSummary.count)} 件` : "—"}</td>
                        <td data-label="内訳">
                          {detail ? (
                            <button type="button" className="live-detail-toggle"
                              aria-expanded={openId === recording.id}
                              onClick={() => setOpenId(openId === recording.id ? null : recording.id)}>
                              内訳
                            </button>
                          ) : "—"}
                        </td>
                      </tr>
                      {openId === recording.id && detail && (
                        <tr className="live-detail-row">
                          <td colSpan={10}>
                            <div className="live-detail-grid">
                              <section>
                                <h3>トラック</h3>
                                {detail.tracks.length ? (
                                  <ul className="detail-list">
                                    {detail.tracks.map((track) => {
                                      const progress = trackProgress.get(`${recording.id}:${track.id}`)
                                      const status = progress == null || progress.advanced === null ? "計測中"
                                        : track.lastSeqNo == null ? "未受信"
                                          : progress.advanced ? "受信中"
                                            : progress.lastAdvancedAt == null ? "停止"
                                              : `停止（最終受信 ${formatNumber(Math.max(0, Math.floor((now - progress.lastAdvancedAt) / 1000)))} 秒前）`
                                      const className = track.lastSeqNo == null ? ""
                                        : progress?.advanced === false ? "stopped" : progress?.advanced ? "receiving" : ""
                                      return (
                                        <li key={track.id}>
                                          <strong>{track.displayName || `ユーザー ${track.userId}`}</strong>
                                          <span>
                                            最終シーケンス {track.lastSeqNo ?? "—"} ·{" "}
                                            <span className={`live-track-status ${className}`}>{status}</span>
                                            {" "}· SSRC {track.ssrc}
                                          </span>
                                        </li>
                                      )
                                    })}
                                  </ul>
                                ) : <p>トラックはありません。</p>}
                              </section>
                              <section>
                                <h3>直近の欠損</h3>
                                {detail.gaps.length ? (
                                  <ul className="detail-list">
                                    {detail.gaps.slice(-3).reverse().map((gap) => (
                                      <li key={gap.id}>
                                        <strong>
                                          {formatClock(gap.startMillis)} ·{" "}
                                          {formatNumber((gap.endMillis - gap.startMillis) / 1000)} 秒
                                        </strong>
                                        <span>
                                          {gapReasonLabels[gap.reason] ?? gap.reason}
                                          {gap.trackId === null ? "（セッション全体）" : ""}
                                        </span>
                                      </li>
                                    ))}
                                  </ul>
                                ) : <p>欠損なし</p>}
                              </section>
                            </div>
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  )
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="message" role="status">
            {guildId
              ? stalledOnly && recordings.length ? "受信が止まっているセッションはありません" : "録音中のセッションはありません"
              : "閲覧できる Guild がありません。"}
          </p>
        )}
      </section>
      <p className="live-note">
        「受信中／停止」は 10 秒ごとの最終シーケンス番号の比較による目安です。
      </p>
    </>
  )
}

export function TranscriptsPage() {
  const { guilds, guildId, offset, recordings, channels } = useLoaderData<typeof loadTranscripts>()
  const { state } = useNavigation()
  const [, setSearchParams] = useSearchParams()
  const channelNames = new Map(channels.map(({ id, name }) => [id, name]))
  const page = recordings.slice(0, transcriptPageSize)

  return (
    <>
      <PageHeading title="Transcripts" description="文字起こしが作成された録音の一覧です。">
        {guildId && <GuildPicker guilds={guilds} guildId={guildId} />}
      </PageHeading>
      <section className="panel" aria-label="文字起こし一覧" aria-busy={state === "loading"}>
        {guildId && page.length ? (
          <div className="table-scroll" role="region" aria-label="文字起こし一覧" tabIndex={0}>
            <table>
              <thead>
                <tr><th>録音</th><th>チャンネル</th><th>開始時刻</th><th>長さ</th></tr>
              </thead>
              <tbody>
                {page.map((recording) => (
                  <tr key={recording.id}>
                    <th scope="row">
                      <Link to={{
                        pathname: `/recordings/${encodeURIComponent(recording.id)}`,
                        search: transcriptRecordingSearch(guildId, offset).toString(),
                      }}>録音詳細</Link>
                    </th>
                    <td data-label="チャンネル">{channelNames.get(recording.channelId) || "不明なチャンネル"}</td>
                    <td data-label="開始時刻">{formatTime(recording.startedAt)}</td>
                    <td data-label="長さ">{formatDuration(recording.startedAt, recording.endedAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="message" role="status">{guildId ? "文字起こしはまだありません" : "閲覧できる Guild がありません。"}</p>
        )}
        {guildId && (offset > 0 || recordings.length > transcriptPageSize) && (
          <nav className="pagination" aria-label="文字起こし一覧のページ">
            <button type="button" disabled={!offset || state !== "idle"}
              onClick={() => setSearchParams(transcriptSearch(guildId, offset - transcriptPageSize))}>前へ</button>
            <span>ページ {formatNumber(offset / transcriptPageSize + 1)}</span>
            <button type="button" disabled={recordings.length <= transcriptPageSize || state !== "idle"}
              onClick={() => setSearchParams(transcriptSearch(guildId, offset + transcriptPageSize))}>次へ</button>
          </nav>
        )}
      </section>
    </>
  )
}
