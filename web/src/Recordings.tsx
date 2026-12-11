import { useEffect, useState } from "react"
import { Link, useLoaderData, useNavigation, useRevalidator, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api } from "./api"
import { formatDuration, formatElapsed, formatNumber, formatTime } from "./format"
import { PageHeading } from "./PageHeading"
import { SearchBox } from "./Search"

const pageSize = 20
const activeStatuses = new Set(["RECORDING", "RECONNECTING", "CONNECTING"])
// Rows that will change on their own; while any is visible the list refetches so the
// status and computed duration stay current without a manual reload.
const pendingStatuses = new Set([...activeStatuses, "FINALIZING", "PROCESSING"])

type RecordingFilter = { label: string; status?: string[]; stuck?: boolean; silent?: boolean; failedJobs?: boolean }

// Status groups exposed as filter chips. "all" must stay first so it is the default.
const recordingFilters = {
  all: { label: "すべて" },
  completed: { label: "完了", status: ["COMPLETED"] },
  live: { label: "録音中", status: ["RECORDING", "RECONNECTING", "CONNECTING"] },
  processing: { label: "処理中", status: ["FINALIZING", "PROCESSING"] },
  // Post-processing that stopped progressing: needs an operator to requeue the job.
  stuck: { label: "処理が止まった", stuck: true },
  // Completed but no audio was stored despite received tracks: the capture was lost.
  silent: { label: "無音", silent: true },
  // Terminal but a pipeline job failed permanently: an artifact may be missing.
  failedJobs: { label: "工程失敗", failedJobs: true },
  failed: { label: "失敗", status: ["FAILED"] },
} satisfies Record<string, RecordingFilter>

type FilterKey = keyof typeof recordingFilters

function isFilterKey(value: string | null): value is FilterKey {
  return value !== null && Object.prototype.hasOwnProperty.call(recordingFilters, value)
}

export async function loadRecordings({ request }: LoaderFunctionArgs) {
  const { searchParams } = new URL(request.url)
  const { guilds } = await api.me(request.signal)
  const requestedGuild = searchParams.get("guildId")
  const guildId = guilds.find((guild) => guild.id === requestedGuild)?.id ?? guilds[0]?.id
  const requestedFilter = searchParams.get("status")
  const filterKey = isFilterKey(requestedFilter) ? requestedFilter : "all"
  const filter: RecordingFilter = recordingFilters[filterKey]
  const requestedOffset = Number(searchParams.get("offset"))
  const offset = requestedGuild === guildId && Number.isSafeInteger(requestedOffset) &&
    requestedOffset > 0 && requestedOffset <= Number.MAX_SAFE_INTEGER - pageSize && requestedOffset % pageSize === 0
    ? requestedOffset
    : 0

  const [recordings, channels] = guildId
    ? await Promise.all([
        filter.status || filter.stuck || filter.silent || filter.failedJobs
          ? api.recordings(guildId, pageSize + 1, offset, request.signal, { status: filter.status, stuck: filter.stuck, silent: filter.silent, failedJobs: filter.failedJobs })
          : api.recordings(guildId, pageSize + 1, offset, request.signal),
        api.channels(guildId, request.signal),
      ])
    : [[], []]
  return { guilds, guildId, offset, filterKey, recordings, channels }
}

function recordingSearch(guildId: string, offset: number, filterKey: FilterKey = "all") {
  const search = new URLSearchParams({ guildId })
  if (filterKey !== "all") search.set("status", filterKey)
  if (offset) search.set("offset", String(offset))
  return search
}

// Japanese labels for the raw API status values. Unknown values fall through unchanged so a
// newly added server status still renders instead of disappearing.
const statusLabels: Record<string, string> = {
  IDLE: "待機",
  CONNECTING: "接続中",
  RECORDING: "録音中",
  RECONNECTING: "再接続中",
  FINALIZING: "仕上げ中",
  PROCESSING: "処理中",
  COMPLETED: "完了",
  FAILED: "失敗",
}

/** Shows the status in Japanese while keeping the raw value in the tooltip for support/debugging. */
export function StatusBadge({ status }: { status: string }) {
  const label = statusLabels[status] ?? status
  return <span className="badge" data-status={status} title={label === status ? undefined : status}>{label}</span>
}

export function Recordings() {
  const { guilds, guildId, offset, filterKey, recordings, channels } = useLoaderData<typeof loadRecordings>()
  const [, setSearchParams] = useSearchParams()
  const { state } = useNavigation()
  const channelNames = new Map(channels.map(({ id, name }) => [id, name]))
  const page = recordings.slice(0, pageSize)
  const [now, setNow] = useState(() => Date.now())
  const revalidator = useRevalidator()
  const hasActive = page.some((recording) => activeStatuses.has(recording.status))
  const hasPending = page.some((recording) => pendingStatuses.has(recording.status))

  useEffect(() => {
    if (!hasActive) return
    const tick = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(tick)
  }, [hasActive])

  // Keep the list in sync with the server while a recording is still capturing or processing.
  // Skip the tick during in-app navigation so a manual page/filter change is not raced.
  useEffect(() => {
    if (!hasPending || state !== "idle") return
    const poll = setInterval(() => { void revalidator.revalidate() }, 10_000)
    return () => clearInterval(poll)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [hasPending, state, revalidator.revalidate])

  return (
    <>
      <PageHeading title="Recordings" description="Guild の録音を新しい順に表示します。録音中のものは経過時間を表示します。">
        {guildId && (
          <label className="guild-picker">
            Guild
            <select value={guildId}
              onChange={(event) => setSearchParams(recordingSearch(event.target.value, 0, filterKey))}>
              {guilds.map((guild) => <option key={guild.id} value={guild.id}>{guild.name || guild.discordId}</option>)}
            </select>
          </label>
        )}
      </PageHeading>
      {guildId && <SearchBox guildId={guildId} />}
      {guildId && (
        <nav className="filter-chips" aria-label="録音の状態で絞り込む">
          {(Object.keys(recordingFilters) as FilterKey[]).map((key) => (
            <button key={key} type="button" aria-pressed={filterKey === key} disabled={state !== "idle"}
              onClick={() => setSearchParams(recordingSearch(guildId, 0, key))}>
              {recordingFilters[key].label}
            </button>
          ))}
        </nav>
      )}
      <section className="panel" aria-label="録音一覧" aria-busy={state === "loading"}>
        {guildId && page.length ? (
          <div className="table-scroll" role="region" aria-label="録音一覧" tabIndex={0}>
            <table>
              <thead>
                <tr><th>チャンネル</th><th>開始時刻</th><th>長さ</th><th>状態</th><th>参加者数</th></tr>
              </thead>
              <tbody>
                {page.map((recording) => (
                  <tr key={recording.id} className={recording.stuck || recording.failedJobs ? "live-row-warning" : undefined}>
                    <th scope="row">
                      <Link to={{ pathname: `/recordings/${encodeURIComponent(recording.id)}`, search: recordingSearch(guildId, offset, filterKey).toString() }}>
                        {channelNames.get(recording.channelId) || "不明なチャンネル"}
                      </Link>
                    </th>
                    <td data-label="開始時刻">{formatTime(recording.startedAt)}</td>
                    <td data-label="長さ">
                      {activeStatuses.has(recording.status)
                        ? formatElapsed(recording.startedAt, now)
                        : formatDuration(recording.startedAt, recording.endedAt)}
                    </td>
                    <td data-label="状態">
                      <StatusBadge status={recording.status} />
                      {recording.stuck && (
                        <span className="stuck-badge" title="後処理のジョブが尽きています">停滞</span>
                      )}
                      {recording.silent && (
                        <span className="stuck-badge" title="音声セグメントが保存されませんでした">無音</span>
                      )}
                      {recording.failedJobs && (
                        <span className="stuck-badge" title="恒久失敗した工程があります">工程失敗</span>
                      )}
                    </td>
                    <td data-label="参加者数">{formatNumber(recording.participantCount)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <>
            <p className="message" role="status">
              {guildId
                ? filterKey === "all" ? "録音はありません。" : "条件に一致する録音はありません。"
                : "閲覧できる Guild がありません。"}
            </p>
            {guildId && filterKey !== "all" && (
              <div className="empty-action">
                <button type="button" onClick={() => setSearchParams(recordingSearch(guildId, 0))}>
                  すべて表示
                </button>
              </div>
            )}
          </>
        )}
        {guildId && (offset > 0 || recordings.length > pageSize) && (
          <nav className="pagination" aria-label="録音一覧のページ">
            <button type="button" disabled={!offset || state !== "idle"}
              onClick={() => setSearchParams(recordingSearch(guildId, offset - pageSize, filterKey))}>前へ</button>
            <span>ページ {formatNumber(offset / pageSize + 1)}</span>
            <button type="button" disabled={recordings.length <= pageSize || state !== "idle"}
              onClick={() => setSearchParams(recordingSearch(guildId, offset + pageSize, filterKey))}>次へ</button>
          </nav>
        )}
      </section>
    </>
  )
}
