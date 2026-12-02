import { useEffect, useState } from "react"
import { Link, useLoaderData, useNavigation, useRevalidator, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api } from "./api"
import { formatDuration, formatElapsed, formatNumber, formatTime } from "./format"
import { PageHeading } from "./PageHeading"
import { StatusBadge } from "./Recordings"

export const liveStatuses = ["RECORDING", "RECONNECTING", "CONNECTING"]
export const liveRefreshMillis = 10_000
const limit = 100

async function loadList(request: Request, filter: { status?: string[]; hasTranscript?: boolean }) {
  const requestedGuild = new URL(request.url).searchParams.get("guildId")
  const { guilds } = await api.me(request.signal)
  const guildId = guilds.find((guild) => guild.id === requestedGuild)?.id ?? guilds[0]?.id
  const [recordings, channels] = guildId
    ? await Promise.all([
        api.recordings(guildId, limit, 0, request.signal, filter),
        api.channels(guildId, request.signal),
      ])
    : [[], []]
  return { guilds, guildId, recordings, channels }
}

export const loadLive = ({ request }: LoaderFunctionArgs) => loadList(request, { status: liveStatuses })
export const loadTranscripts = ({ request }: LoaderFunctionArgs) => loadList(request, { hasTranscript: true })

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
  const { guilds, guildId, recordings, channels } = useLoaderData<typeof loadLive>()
  const revalidator = useRevalidator()
  const [now, setNow] = useState(() => Date.now())
  const channelNames = new Map(channels.map(({ id, name }) => [id, name]))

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
        <button type="button" onClick={() => { setNow(Date.now()); void revalidator.revalidate() }}
          disabled={revalidator.state === "loading"}>更新</button>
      </PageHeading>
      <section className="panel" aria-label="録音中のセッション" aria-busy={revalidator.state === "loading"}>
        {guildId && recordings.length ? (
          <div className="table-scroll" role="region" aria-label="録音中のセッション" tabIndex={0}>
            <table>
              <thead>
                <tr><th>チャンネル</th><th>状態</th><th>開始時刻</th><th>経過時間</th><th>参加者数</th></tr>
              </thead>
              <tbody>
                {recordings.map((recording) => (
                  <tr key={recording.id}>
                    <th scope="row">
                      <Link to={`/recordings/${encodeURIComponent(recording.id)}`}>
                        {channelNames.get(recording.channelId) || "不明なチャンネル"}
                      </Link>
                    </th>
                    <td data-label="状態"><StatusBadge status={recording.status} /></td>
                    <td data-label="開始時刻">{formatTime(recording.startedAt)}</td>
                    <td data-label="経過時間">{formatElapsed(recording.startedAt, now)}</td>
                    <td data-label="参加者数">{formatNumber(recording.participantCount)}</td>
                  </tr>
                ))}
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
  const { guilds, guildId, recordings, channels } = useLoaderData<typeof loadTranscripts>()
  const { state } = useNavigation()
  const channelNames = new Map(channels.map(({ id, name }) => [id, name]))

  return (
    <>
      <PageHeading title="Transcripts" description="文字起こしが作成された録音の一覧です。">
        {guildId && <GuildPicker guilds={guilds} guildId={guildId} />}
      </PageHeading>
      <section className="panel" aria-label="文字起こし一覧" aria-busy={state === "loading"}>
        {guildId && recordings.length ? (
          <div className="table-scroll" role="region" aria-label="文字起こし一覧" tabIndex={0}>
            <table>
              <thead>
                <tr><th>録音</th><th>チャンネル</th><th>開始時刻</th><th>長さ</th></tr>
              </thead>
              <tbody>
                {recordings.map((recording) => (
                  <tr key={recording.id}>
                    <th scope="row">
                      <Link to={`/recordings/${encodeURIComponent(recording.id)}`}>録音詳細</Link>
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
      </section>
    </>
  )
}
