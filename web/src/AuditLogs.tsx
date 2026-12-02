import { useLoaderData, useNavigation, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { useState } from "react"
import { api, ApiError } from "./api"
import { detailEntries, detailSummary } from "./auditDetails"
import { formatNumber, formatTime } from "./format"
import { PageHeading } from "./PageHeading"

const pageSize = 50
const actionPattern = /^[a-z0-9_.]{1,64}$/

function parseDate(value: string | null) {
  const time = value ? Date.parse(value) : NaN
  return Number.isNaN(time) ? undefined : new Date(time).toISOString()
}

export async function loadAuditLogs({ request }: LoaderFunctionArgs) {
  const { searchParams } = new URL(request.url)
  const { guilds, manageGuildIds = [] } = await api.me(request.signal)
  const manageable = guilds.filter((guild) => manageGuildIds.includes(guild.id))
  const requestedGuild = searchParams.get("guildId")
  const guildId = manageable.find((guild) => guild.id === requestedGuild)?.id ?? manageable[0]?.id
  const action = searchParams.get("action")?.trim() ?? ""
  const filters = {
    action: actionPattern.test(action) ? action : "",
    from: parseDate(searchParams.get("from")) ?? "",
    to: parseDate(searchParams.get("to")) ?? "",
  }
  const requestedOffset = Number(searchParams.get("offset"))
  const offset = requestedGuild === guildId && Number.isSafeInteger(requestedOffset) && requestedOffset > 0 &&
    requestedOffset <= Number.MAX_SAFE_INTEGER - pageSize && requestedOffset % pageSize === 0
    ? requestedOffset
    : 0
  if (!guildId) return { manageable, guildId, offset, filters, entries: [], denied: false }

  try {
    const entries = await api.auditLogs(
      guildId,
      { limit: pageSize + 1, offset, action: filters.action, from: filters.from, to: filters.to },
      request.signal,
    )
    return { manageable, guildId, offset, filters, entries, denied: false }
  } catch (error) {
    if (error instanceof ApiError && error.status === 403) {
      return { manageable, guildId, offset, filters, entries: [], denied: true }
    }
    throw error
  }
}

function toLocalInput(iso: string) {
  if (!iso) return ""
  const date = new Date(iso)
  const pad = (n: number) => String(n).padStart(2, "0")
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`
}

function Details({ details }: { details: Record<string, unknown> }) {
  const entries = detailEntries(details)
  if (!entries.length) return <>—</>
  return (
    <details className="audit-details">
      <summary>{detailSummary(entries)}</summary>
      <dl>
        {entries.map(({ key, value }, index) => (
          <div key={`${index}-${key}`}><dt>{key}</dt><dd>{value}</dd></div>
        ))}
      </dl>
    </details>
  )
}

export function AuditLogs() {
  const { manageable, guildId, offset, filters, entries, denied } = useLoaderData<typeof loadAuditLogs>()
  const [, setSearchParams] = useSearchParams()
  const { state } = useNavigation()
  const [formError, setFormError] = useState("")
  const page = entries.slice(0, pageSize)

  function search(next: { guildId: string; offset?: number; action?: string; from?: string; to?: string }) {
    const params = new URLSearchParams({ guildId: next.guildId })
    if (next.action) params.set("action", next.action)
    if (next.from) params.set("from", next.from)
    if (next.to) params.set("to", next.to)
    if (next.offset) params.set("offset", String(next.offset))
    setSearchParams(params)
  }

  function submit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!guildId) return
    const data = new FormData(event.currentTarget)
    const action = String(data.get("action") ?? "").trim()
    const from = parseDate(String(data.get("from") ?? "")) ?? ""
    const to = parseDate(String(data.get("to") ?? "")) ?? ""
    if (action && !actionPattern.test(action)) return setFormError("action は英小文字・数字・_・. のみ、64文字以内で入力してください。")
    if (from && to && from >= to) return setFormError("期間の開始は終了より前にしてください。")
    setFormError("")
    search({ guildId, action, from, to })
  }

  return (
    <>
      <PageHeading title="Audit Logs" description="録音・権限・ポリシー操作の履歴を新しい順に表示します。">
        {guildId && (
          <label className="guild-picker">
            Guild
            <select value={guildId} onChange={(event) => { setFormError(""); search({ guildId: event.target.value }) }}>
              {manageable.map((guild) => <option key={guild.id} value={guild.id}>{guild.name || guild.discordId}</option>)}
            </select>
          </label>
        )}
      </PageHeading>
      {guildId && (
        <form className="panel audit-filters" aria-label="監査ログの絞り込み" onSubmit={submit}
          key={`${guildId}|${filters.action}|${filters.from}|${filters.to}`}>
          <label>action
            <input name="action" defaultValue={filters.action} placeholder="consent.（末尾 . で前方一致）" maxLength={64} />
          </label>
          <label>開始
            <input name="from" type="datetime-local" defaultValue={toLocalInput(filters.from)} />
          </label>
          <label>終了
            <input name="to" type="datetime-local" defaultValue={toLocalInput(filters.to)} />
          </label>
          <button type="submit" className="primary">絞り込む</button>
          {formError && <p className="error" role="alert">{formError}</p>}
        </form>
      )}
      <section className="panel" aria-label="監査ログ一覧" aria-busy={state === "loading"}>
        {!guildId ? (
          <p className="message" role="status">監査ログを閲覧できる Guild がありません（サーバー管理権限が必要です）。</p>
        ) : denied ? (
          <p className="message error" role="alert">この Guild の監査ログを閲覧する権限がありません。</p>
        ) : page.length ? (
          <div className="table-scroll" role="region" aria-label="監査ログ一覧" tabIndex={0}>
            <table>
              <thead>
                <tr><th>時刻</th><th>action</th><th>実行者</th><th>詳細</th></tr>
              </thead>
              <tbody>
                {page.map((entry) => (
                  <tr key={entry.id}>
                    <td data-label="時刻">{formatTime(entry.createdAt)}</td>
                    <th scope="row">{entry.action}</th>
                    <td data-label="実行者">{entry.actorUserId ?? "システム"}</td>
                    <td data-label="詳細"><Details details={entry.details} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="message" role="status">該当する監査ログはありません。</p>
        )}
        {guildId && !denied && (offset > 0 || entries.length > pageSize) && (
          <nav className="pagination" aria-label="監査ログのページ">
            <button type="button" disabled={!offset || state !== "idle"}
              onClick={() => search({ guildId, ...filters, offset: offset - pageSize })}>前へ</button>
            <span>ページ {formatNumber(offset / pageSize + 1)}</span>
            <button type="button" disabled={entries.length <= pageSize || state !== "idle"}
              onClick={() => search({ guildId, ...filters, offset: offset + pageSize })}>次へ</button>
          </nav>
        )}
      </section>
    </>
  )
}
