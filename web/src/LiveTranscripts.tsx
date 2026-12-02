import { useEffect, useState } from "react"
import { Link, useLoaderData, useNavigation, useRevalidator, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api } from "./api"
import { formatDuration, formatElapsed, formatNumber, formatTime } from "./format"
import { PageHeading } from "./PageHeading"
import { StatusBadge } from "./Recordings"

export const liveStatuses = ["RECORDING", "RECONNECTING", "CONNECTING"]
export const liveRefreshMillis = 10_000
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
  // The list endpoint is summary-only; fetch details for the (few) active sessions so the page can
  // show live progress (segments, tracks, gaps). A session may finish between the two calls.
  const details = await Promise.all(
    list.recordings.map((recording) => api.recording(recording.id, request.signal).catch(() => null)),
  )
  return { ...list, details }
}
export const loadTranscripts = ({ request }: LoaderFunctionArgs) =>
  loadList(request, { hasTranscript: true }, transcriptPageSize + 1, transcriptPageSize)

function transcriptSearch(guildId: string, offset: number) {
  const params = new URLSearchParams({ guildId })
  if (offset) params.set("offset", String(offset))
  return params
}

function transcriptRecordingSearch(guildId: string, offset: number) {
  const params = transcriptSearch(guildId, offset)
  params.set("from", "transcripts")
  return params
}

function GuildPicker({ guilds, guildId }: { guilds: { id: string; name: string; discordId: string }[]; guildId: string }) {
  const [, setSearchParams] = useSearchParams()
  return (
    <label className="guild-picker">
      Guild
      <select value={guildId} onChange={(event) => setSearchParams({ guildId: event.target.value })}>
        {guilds.map((guild) => <option key={guild.id} value={guild.id}>{guild.name || guild.discordId}</option>)}
      </select>
    </label>
  )
}

export function LivePage() {
  const { guilds, guildId, recordings, channels, details } = useLoaderData<typeof loadLive>()
  const revalidator = useRevalidator()
  const [now, setNow] = useState(() => Date.now())
  const [updatedAt, setUpdatedAt] = useState(() => Date.now())
  const channelNames = new Map(channels.map(({ id, name }) => [id, name]))
  const detailById = new Map(details.flatMap((detail) => detail ? [[detail.id, detail] as const] : []))

  useEffect(() => {
    setUpdatedAt(Date.now())
  }, [recordings])

  useEffect(() => {
    const tick = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(tick)
  }, [])
  useEffect(() => {
    const poll = setInterval(() => { void revalidator.revalidate() }, liveRefreshMillis)
    return () => clearInterval(poll)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [revalidator.revalidate])

  return (
    <>
      <PageHeading title="Live sessions" description="現在録音中・接続中のセッションです。10 秒ごとに自動更新します。">
        {guildId && <GuildPicker guilds={guilds} guildId={guildId} />}
        <span className="live-updated">最終更新 {new Date(updatedAt).toLocaleTimeString()}</span>
        <button type="button" onClick={() => { setNow(Date.now()); void revalidator.revalidate() }}
          disabled={revalidator.state === "loading"}>更新</button>
      </PageHeading>
      <section className="panel" aria-label="録音中のセッション" aria-busy={revalidator.state === "loading"}>
        {guildId && recordings.length ? (
          <div className="table-scroll" role="region" aria-label="録音中のセッション" tabIndex={0}>
            <table>
              <thead>
                <tr>
                  <th>チャンネル</th><th>状態</th><th>開始時刻</th><th>経過時間</th><th>参加者数</th>
                  <th>セグメント</th><th>トラック</th><th>欠損</th>
                </tr>
              </thead>
              <tbody>
                {recordings.map((recording) => {
                  const detail = detailById.get(recording.id)
                  return (
                    <tr key={recording.id}>
                      <th scope="row">
                        <Link to={{
                          pathname: `/recordings/${encodeURIComponent(recording.id)}`,
                          search: new URLSearchParams({ guildId, from: "live" }).toString(),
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
                      <td data-label="欠損">{detail ? `${formatNumber(detail.gapSummary.count)} 件` : "—"}</td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="message" role="status">{guildId ? "録音中のセッションはありません" : "閲覧できる Guild がありません。"}</p>
        )}
      </section>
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
