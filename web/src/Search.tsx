import { useState } from "react"
import type { FormEvent, ReactNode } from "react"
import { Link, useLoaderData, useNavigate, useNavigation, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api } from "./api"
import type { SearchResponse, SummarySearchResponse } from "./api"
import { formatClock, formatNumber } from "./format"
import { PageHeading } from "./PageHeading"

export const searchMaxLength = 100
const searchLimit = 50

export type SearchScope = "transcripts" | "summaries"

export function parseSearchScope(raw: string | null): SearchScope {
  return raw === "summaries" ? "summaries" : "transcripts"
}

export type SearchQueryError = "empty" | "too_long"

const queryErrorMessages: Record<SearchQueryError, string> = {
  empty: "検索語を1文字以上入力してください。",
  too_long: `検索語は${searchMaxLength}文字以内で入力してください。`,
}

// Length is counted in code points so that a surrogate pair counts as one character.
export function parseSearchQuery(raw: string): { query: string } | { error: SearchQueryError } {
  const query = raw.trim()
  const length = Array.from(query).length
  if (length === 0) return { error: "empty" }
  if (length > searchMaxLength) return { error: "too_long" }
  return { query }
}

function escapeRegExp(value: string) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")
}

// Splits text into plain strings and <mark> elements; never interprets the text as HTML.
export function Highlight({ text, query }: { text: string; query: string }) {
  const pattern = new RegExp(escapeRegExp(query), "giu")
  const parts: ReactNode[] = []
  let last = 0
  for (const match of text.matchAll(pattern)) {
    const start = match.index ?? 0
    if (start > last) parts.push(text.slice(last, start))
    parts.push(<mark key={start}>{match[0]}</mark>)
    last = start + match[0].length
  }
  if (last < text.length) parts.push(text.slice(last))
  return <>{parts}</>
}

export async function loadSearch({ request }: LoaderFunctionArgs) {
  const { searchParams } = new URL(request.url)
  const { guilds } = await api.me(request.signal)
  const requestedGuild = searchParams.get("guildId")
  const guildId = guilds.find((guild) => guild.id === requestedGuild)?.id ?? guilds[0]?.id ?? ""
  const scope = parseSearchScope(searchParams.get("type"))
  const raw = searchParams.get("q") ?? ""
  const parsed = parseSearchQuery(raw)
  const requestedOffset = Number(searchParams.get("offset"))
  const offset = Number.isSafeInteger(requestedOffset) && requestedOffset > 0 &&
    requestedOffset <= Number.MAX_SAFE_INTEGER - searchLimit && requestedOffset % searchLimit === 0
    ? requestedOffset
    : 0
  if (!guildId) return { guilds, guildId, scope, raw, offset, queryError: null, response: null }
  if ("error" in parsed) return { guilds, guildId, scope, raw, offset, queryError: parsed.error, response: null }

  const response = scope === "summaries"
    ? await api.searchSummaries(guildId, parsed.query, searchLimit, offset, request.signal)
    : await api.search(guildId, parsed.query, searchLimit, offset, request.signal)
  return { guilds, guildId, scope, raw, offset, queryError: null, response }
}

function searchParamsFor(guildId: string, query: string, offset: number, scope: SearchScope) {
  const params: Record<string, string> = { guildId }
  if (query) params.q = query
  if (offset) params.offset = String(offset)
  if (scope === "summaries") params.type = "summaries"
  return params
}

export function SearchBox({ guildId, scope = "transcripts", initialValue = "" }: { guildId: string; scope?: SearchScope; initialValue?: string }) {
  const navigate = useNavigate()
  const [value, setValue] = useState(initialValue)
  const [queryError, setQueryError] = useState<SearchQueryError | null>(null)

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const parsed = parseSearchQuery(value)
    if ("error" in parsed) {
      setQueryError(parsed.error)
      return
    }
    setQueryError(null)
    navigate({ pathname: "/search", search: new URLSearchParams(searchParamsFor(guildId, parsed.query, 0, scope)).toString() })
  }

  return (
    <form className="search-box" role="search" aria-label="録音の全文検索" onSubmit={submit} noValidate>
      <label>
        検索語
        <input
          type="search"
          name="q"
          value={value}
          onChange={(event) => setValue(event.target.value)}
          aria-invalid={queryError ? true : undefined}
          aria-describedby={queryError ? "search-query-error" : undefined}
        />
      </label>
      <button className="primary" type="submit">検索</button>
      {queryError && (
        <p id="search-query-error" className="search-error" role="alert">{queryErrorMessages[queryError]}</p>
      )}
    </form>
  )
}

function SearchResults({ guildId, query, response }: { guildId: string; query: string; response: SearchResponse }) {
  if (!response.results.length) {
    return <p className="message" role="status">検索結果はありません。</p>
  }
  return (
    <div className="table-scroll" role="region" aria-label="検索結果" tabIndex={0}>
      <table>
        <thead>
          <tr><th>時刻</th><th>発言</th><th>話者</th><th>録音</th></tr>
        </thead>
        <tbody>
          {response.results.map((result) => (
            <tr key={result.segmentId}>
              <td data-label="時刻">{formatClock(result.startMillis)}</td>
              <td className="search-excerpt" data-label="発言"><Highlight text={result.text} query={query} /></td>
              <td data-label="話者">{result.userId ?? "—"}</td>
              <td data-label="録音">
                <Link to={{
                  pathname: `/recordings/${encodeURIComponent(result.recordingId)}`,
                  search: new URLSearchParams({ guildId }).toString(),
                }}>録音詳細</Link>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

function SummarySearchResults({ guildId, query, response }: { guildId: string; query: string; response: SummarySearchResponse }) {
  if (!response.results.length) {
    return <p className="message" role="status">検索結果はありません。</p>
  }
  return (
    <div className="table-scroll" role="region" aria-label="議事録の検索結果" tabIndex={0}>
      <table>
        <thead>
          <tr><th>抜粋</th><th>モデル</th><th>作成日</th><th>録音</th></tr>
        </thead>
        <tbody>
          {response.results.map((result) => (
            <tr key={result.summaryId}>
              <td className="search-excerpt" data-label="抜粋"><Highlight text={result.excerpt} query={query} /></td>
              <td data-label="モデル">{result.model ?? "—"}</td>
              <td data-label="作成日">{result.createdAt}</td>
              <td data-label="録音">
                <Link to={{
                  pathname: `/recordings/${encodeURIComponent(result.recordingId)}`,
                  search: new URLSearchParams({ guildId }).toString(),
                }}>録音詳細</Link>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export function SearchPage() {
  const { guilds, guildId, scope, raw, offset, queryError, response } = useLoaderData<typeof loadSearch>()
  const { state } = useNavigation()
  const [, setSearchParams] = useSearchParams()
  const loading = state === "loading"
  const query = response?.query ?? raw.trim()
  const isSummaries = scope === "summaries"

  let body
  if (!guildId) {
    body = <p className="panel message" role="status">閲覧できる Guild がありません。</p>
  } else if (!query) {
    body = <p className="panel message" role="status">検索語を入力してください。</p>
  } else if (queryError) {
    body = <p className="panel message error" role="alert">{queryErrorMessages[queryError]}</p>
  } else if (loading) {
    body = <p className="panel message" role="status" aria-live="polite">読み込み中…</p>
  } else if (response) {
    body = (
      <section className="panel" aria-label="検索結果">
        <p className="message" role="status">{formatNumber(response.results.length)} 件</p>
        {isSummaries
          ? <SummarySearchResults guildId={guildId} query={query} response={response as SummarySearchResponse} />
          : <SearchResults guildId={guildId} query={query} response={response as SearchResponse} />}
        {(response.results.length > 0 || offset > 0) && (
          <nav className="pagination" aria-label="検索結果のページ">
            <button type="button" disabled={!offset || loading}
              onClick={() => setSearchParams(searchParamsFor(guildId, query, offset - searchLimit, scope))}>前へ</button>
            <span>ページ {formatNumber(offset / searchLimit + 1)}</span>
            <button type="button" disabled={response.results.length < searchLimit || loading}
              onClick={() => setSearchParams(searchParamsFor(guildId, query, offset + searchLimit, scope))}>次へ</button>
          </nav>
        )}
      </section>
    )
  }

  function switchScope(next: SearchScope) {
    setSearchParams(searchParamsFor(guildId, query, 0, next))
  }

  return (
    <>
      <nav className="breadcrumbs" aria-label="パンくず">
        <Link to={{ pathname: "/recordings", search: guildId ? new URLSearchParams({ guildId }).toString() : "" }}>Recordings</Link>
        <span aria-hidden="true">/</span>
        <span aria-current="page">検索</span>
      </nav>
      <PageHeading title="検索" description="文字起こしと議事録を検索します。">
        {guilds.length > 0 && (
          <label className="guild-picker">
            Guild
            <select
              value={guildId}
              onChange={(event) => setSearchParams(searchParamsFor(event.target.value, query, 0, scope))}
            >
              {guilds.map((guild) => <option key={guild.id} value={guild.id}>{guild.name || guild.discordId}</option>)}
            </select>
          </label>
        )}
      </PageHeading>
      <div className="filter-chips" role="group" aria-label="検索対象">
        <button type="button" aria-pressed={!isSummaries} disabled={loading}
          onClick={() => switchScope("transcripts")}>文字起こし</button>
        <button type="button" aria-pressed={isSummaries} disabled={loading}
          onClick={() => switchScope("summaries")}>議事録</button>
      </div>
      {guildId && <SearchBox guildId={guildId} scope={scope} initialValue={query} />}
      {body}
    </>
  )
}
