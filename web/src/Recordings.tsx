import { Link, useLoaderData, useNavigation, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api } from "./api"
import { formatDuration, formatNumber, formatTime } from "./format"
import { PageHeading } from "./PageHeading"
import { SearchBox } from "./Search"

const pageSize = 20

export async function loadRecordings({ request }: LoaderFunctionArgs) {
  const { searchParams } = new URL(request.url)
  const { guilds } = await api.me(request.signal)
  const requestedGuild = searchParams.get("guildId")
  const guildId = guilds.find((guild) => guild.id === requestedGuild)?.id ?? guilds[0]?.id
  const requestedOffset = Number(searchParams.get("offset"))
  const offset = requestedGuild === guildId && Number.isSafeInteger(requestedOffset) &&
    requestedOffset > 0 && requestedOffset <= Number.MAX_SAFE_INTEGER - pageSize && requestedOffset % pageSize === 0
    ? requestedOffset
    : 0

  const [recordings, channels] = guildId
    ? await Promise.all([
        api.recordings(guildId, pageSize + 1, offset, request.signal),
        api.channels(guildId, request.signal),
      ])
    : [[], []]
  return { guilds, guildId, offset, recordings, channels }
}

function recordingSearch(guildId: string, offset: number) {
  const search = new URLSearchParams({ guildId })
  if (offset) search.set("offset", String(offset))
  return search
}

export function StatusBadge({ status }: { status: string }) {
  return <span className="badge" data-status={status}>{status}</span>
}

export function Recordings() {
  const { guilds, guildId, offset, recordings, channels } = useLoaderData<typeof loadRecordings>()
  const [, setSearchParams] = useSearchParams()
  const { state } = useNavigation()
  const channelNames = new Map(channels.map(({ id, name }) => [id, name]))
  const page = recordings.slice(0, pageSize)

  return (
    <>
      <PageHeading title="Recordings" description="Guild の録音を新しい順に表示します。">
        {guildId && (
          <label className="guild-picker">
            Guild
            <select value={guildId} onChange={(event) => setSearchParams(recordingSearch(event.target.value, 0))}>
              {guilds.map((guild) => <option key={guild.id} value={guild.id}>{guild.name || guild.discordId}</option>)}
            </select>
          </label>
        )}
      </PageHeading>
      {guildId && <SearchBox guildId={guildId} />}
      <section className="panel" aria-label="録音一覧" aria-busy={state === "loading"}>
        {guildId && page.length ? (
          <div className="table-scroll" role="region" aria-label="録音一覧" tabIndex={0}>
            <table>
              <thead>
                <tr><th>チャンネル</th><th>開始時刻</th><th>長さ</th><th>状態</th><th>参加者数</th></tr>
              </thead>
              <tbody>
                {page.map((recording) => (
                  <tr key={recording.id}>
                    <th scope="row">
                      <Link to={{ pathname: `/recordings/${encodeURIComponent(recording.id)}`, search: recordingSearch(guildId, offset).toString() }}>
                        {channelNames.get(recording.channelId) || "不明なチャンネル"}
                      </Link>
                    </th>
                    <td data-label="開始時刻">{formatTime(recording.startedAt)}</td>
                    <td data-label="長さ">{formatDuration(recording.startedAt, recording.endedAt)}</td>
                    <td data-label="状態"><StatusBadge status={recording.status} /></td>
                    <td data-label="参加者数">{formatNumber(recording.participantCount)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="message" role="status">{guildId ? "録音はありません。" : "閲覧できる Guild がありません。"}</p>
        )}
        {guildId && (offset > 0 || recordings.length > pageSize) && (
          <nav className="pagination" aria-label="録音一覧のページ">
            <button type="button" disabled={!offset || state !== "idle"}
              onClick={() => setSearchParams(recordingSearch(guildId, offset - pageSize))}>前へ</button>
            <span>ページ {formatNumber(offset / pageSize + 1)}</span>
            <button type="button" disabled={recordings.length <= pageSize || state !== "idle"}
              onClick={() => setSearchParams(recordingSearch(guildId, offset + pageSize))}>次へ</button>
          </nav>
        )}
      </section>
    </>
  )
}
