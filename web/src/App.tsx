import { useEffect, useState } from "react"
import type { ReactNode } from "react"
import {
  Link, Navigate, NavLink, Outlet, redirect, useLocation, useNavigation,
  useRouteError, useSearchParams,
} from "react-router"
import type { LoaderFunctionArgs, RouteObject } from "react-router"
import { api, ApiError, discordLoginUrl } from "./api"
import type { LiveSession, StuckSession } from "./api"
import { formatNumber } from "./format"
import { AuditLogs, loadAuditLogs } from "./AuditLogs"
import { ChannelsPage, loadChannels } from "./Channels"
import { LivePage, loadLive, loadTranscripts, TranscriptsPage } from "./LiveTranscripts"
import { loadRecordings, Recordings } from "./Recordings"
import { loadRecording, RecordingDetailPage } from "./RecordingDetail"
import { loadSearch, SearchPage } from "./Search"
import { loadSettings, SettingsPage } from "./Settings"
import { loginPath, visit } from "./navigation"

type IconName = "recordings" | "live" | "transcripts" | "search" | "channels" | "audit" | "settings" | "dashboards"

const navItems: { to: string; label: string; icon: IconName }[] = [
  { to: "/recordings", label: "Recordings", icon: "recordings" },
  { to: "/live", label: "Live sessions", icon: "live" },
  { to: "/transcripts", label: "Transcripts", icon: "transcripts" },
  { to: "/search", label: "Search", icon: "search" },
  { to: "/channels", label: "Channels", icon: "channels" },
  { to: "/audit-logs", label: "Audit Logs", icon: "audit" },
  { to: "/settings", label: "Settings", icon: "settings" },
]

const iconPaths: Record<IconName, ReactNode> = {
  recordings: <><rect x="3" y="4" width="18" height="16" rx="2" /><path d="M8 9h8M8 13h8M8 17h5" /></>,
  live: <path d="M3 12h2l2-6 3 12 3-9 2 6 2-3h4" />,
  transcripts: <><path d="M7 3h7l4 4v14H7z" /><path d="M14 3v5h4M10 12h6M10 16h6" /></>,
  search: <><circle cx="11" cy="11" r="6" /><path d="m20 20-4.2-4.2" /></>,
  channels: <path d="M9 4 7 20M17 4l-2 16M4 9h16M3 15h16" />,
  audit: <><path d="M12 3l7 3v5c0 4.5-2.8 8-7 10-4.2-2-7-5.5-7-10V6z" /><path d="m9 12 2 2 4-4" /></>,
  settings: <><circle cx="12" cy="12" r="3" /><path d="M12 2v3M12 19v3M2 12h3M19 12h3M4.9 4.9l2.1 2.1M17 17l2.1 2.1M19.1 4.9 17 7M7 17l-2.1 2.1" /></>,
  dashboards: <><path d="M3 3v18h18" /><path d="M7 16v-5M12 16V7M17 16V9" /></>,
}

function NavIcon({ name }: { name: IconName }) {
  return (
    <svg className="nav-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
      strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" focusable="false">
      {iconPaths[name]}
    </svg>
  )
}

const pageTitles: Record<string, string> = {
  "/recordings": "Recordings",
  "/live": "Live sessions",
  "/transcripts": "Transcripts",
  "/search": "検索",
  "/channels": "Channels",
  "/audit-logs": "Audit Logs",
  "/settings": "Settings",
}

function Shell() {
  const navigation = useNavigation()
  const { pathname, search } = useLocation()
  const guildId = new URLSearchParams(search).get("guildId")
  // Keep the selected Guild when switching sections so lists and search do not reset to another one.
  const navSearch = guildId ? new URLSearchParams({ guildId }).toString() : ""
  const [liveCount, setLiveCount] = useState(0)
  const [stuckSessions, setStuckSessions] = useState<StuckSession[]>([])
  const [orphanedLive, setOrphanedLive] = useState<LiveSession[]>([])
  // Dashboard（Grafana）は Guild 管理者のみ開ける。権限の判定は API 側でも行うので、
  // ここではナビに出すかどうかだけを見る（失敗してもナビ全体は壊さない）。
  const [canManage, setCanManage] = useState(false)

  useEffect(() => {
    let cancelled = false
    const controller = new AbortController()
    void (async () => {
      try {
        const me = await api.me(controller.signal)
        if (!cancelled) setCanManage((me.manageGuildIds ?? []).length > 0)
      } catch {
        if (!cancelled) setCanManage(false)
      }
    })()
    return () => {
      cancelled = true
      controller.abort()
    }
  }, [])

  // /live は Live 画面がタイトルを出すので、Shell 側は触らない。
  useEffect(() => {
    if (pathname === "/live") return
    const label = pathname.startsWith("/recordings/") ? "録音詳細" : pageTitles[pathname]
    const base = label ? `${label} · Vorelis` : "Vorelis · 録音アーカイブ"
    const stuck = stuckSessions.length > 0 ? `${formatNumber(stuckSessions.length)} 処理停止` : null
    const orphaned = orphanedLive.length > 0 ? `${formatNumber(orphanedLive.length)} 保持なし` : null
    const warning = [stuck, orphaned].filter((part) => part != null).join("・")
    document.title = warning ? `⚠ ${warning} · ${base}` : base
  }, [pathname, stuckSessions.length, orphanedLive.length])

  // Counts next to "Live sessions" and the stall banner are best-effort: a failure (or a session
  // ending mid-request) must never break navigation.
  useEffect(() => {
    let cancelled = false
    async function refresh() {
      const controller = new AbortController()
      const [live, stuck] = await Promise.allSettled([
        api.live(controller.signal),
        api.stuck(controller.signal),
      ])
      if (cancelled) return
      const sessions = live.status === "fulfilled" && Array.isArray(live.value) ? live.value : []
      setLiveCount(sessions.length)
      setOrphanedLive(sessions.filter((session) => session.orphaned))
      setStuckSessions(stuck.status === "fulfilled" && Array.isArray(stuck.value) ? stuck.value : [])
    }
    void refresh()
    const poll = setInterval(() => { void refresh() }, 30_000)
    return () => {
      cancelled = true
      clearInterval(poll)
    }
  }, [pathname])

  // Guild 別の件数（初出順）。停滞が複数 Guild にまたがっても 1 件目だけに誘導しない。
  // Grafana dashboard for the anomaly row (stuck/orphaned panels). Managers only, like the nav link.
  const dashboardHref = "/grafana/d/vorelis-overview"

  const stuckByGuild = (() => {
    const groups = new Map<string, { guildId: string; guildName: string; count: number }>()
    for (const session of stuckSessions) {
      const existing = groups.get(session.guildId)
      if (existing) existing.count += 1
      else groups.set(session.guildId, { guildId: session.guildId, guildName: session.guildName, count: 1 })
    }
    return [...groups.values()]
  })()

  const orphanedByGuild = (() => {
    const groups = new Map<string, { guildId: string; guildName: string; count: number }>()
    for (const session of orphanedLive) {
      const existing = groups.get(session.guildId)
      if (existing) existing.count += 1
      else groups.set(session.guildId, { guildId: session.guildId, guildName: session.guildName, count: 1 })
    }
    return [...groups.values()]
  })()

  return (
    <div className="shell">
      <a className="skip-link" href="#main-content">本文へスキップ</a>
      <aside className="sidebar">
        <Link className="brand" to="/recordings" aria-label="Vorelis ホーム">
          <span className="brand-mark" aria-hidden="true">V</span>
          <span className="brand-copy">
            <span className="brand-name">Vorelis</span>
            <span className="brand-tagline">録音アーカイブ</span>
          </span>
        </Link>
        <nav aria-label="メインメニュー">
          <p className="nav-heading">メニュー</p>
          <ul className="nav-list">
            {navItems.map((item) => (
              <li key={item.to}>
                <NavLink to={{ pathname: item.to, search: navSearch }}
                  aria-label={item.to === "/live" && liveCount > 0
                    ? `${item.label}（録音中 ${liveCount} 件）`
                    : item.to === "/recordings" && stuckSessions.length > 0
                      ? `${item.label}（処理停止 ${stuckSessions.length} 件）`
                      : undefined}>
                  <NavIcon name={item.icon} />
                  <span>{item.label}</span>
                  {item.to === "/live" && liveCount > 0 && (
                    <span className="nav-badge" aria-hidden="true">{liveCount}</span>
                  )}
                  {item.to === "/recordings" && stuckSessions.length > 0 && (
                    <span className="nav-badge" aria-hidden="true">{formatNumber(stuckSessions.length)}</span>
                  )}
                </NavLink>
              </li>
            ))}
            {canManage && (
              <li>
                <a href="/grafana/">
                  <NavIcon name="dashboards" />
                  <span>Dashboard</span>
                </a>
              </li>
            )}
          </ul>
        </nav>
      </aside>
      <main id="main-content" className="workspace" tabIndex={-1}>
        <div className="navigation-status" role="status" aria-live="polite">
          {navigation.state === "loading" && (
            <>
              <span className="spinner" aria-hidden="true" />
              読み込み中…
            </>
          )}
        </div>
        {stuckSessions.length > 0 && (
          <div className="live-banner warning" role="alert">
            <span className="live-dot" aria-hidden="true" />
            <strong>処理が止まった録音が {formatNumber(stuckSessions.length)} 件</strong>
            <span>後処理が進んでいません。録音を再投入するか、原因を確認してください。</span>
            <ul className="live-banner-sessions">
              {stuckByGuild.slice(0, 3).map(({ guildId, guildName, count }) => (
                <li key={guildId}>
                  <Link to={{
                    pathname: "/recordings",
                    search: new URLSearchParams({ guildId, status: "stuck" }).toString(),
                  }}>
                    {guildName}（{formatNumber(count)} 件）
                  </Link>
                </li>
              ))}
              {stuckByGuild.length > 3 && (
                <li>ほか {formatNumber(stuckByGuild.length - 3)} Guild</li>
              )}
            </ul>
            {canManage && (
              <a className="live-banner-link" href={dashboardHref}>Dashboard で確認</a>
            )}
          </div>
        )}
        {orphanedLive.length > 0 && (
          <div className="live-banner warning" role="alert">
            <span className="live-dot" aria-hidden="true" />
            <strong>保持者のいない録音中セッションが {formatNumber(orphanedLive.length)} 件</strong>
            <span>ボットが保持しておらず、自然回復しません。Live sessions で停止＋保持なしを確認してください。</span>
            <ul className="live-banner-sessions">
              {orphanedByGuild.slice(0, 3).map(({ guildId, guildName, count }) => (
                <li key={guildId}>
                  <Link to={{
                    pathname: "/live",
                    search: new URLSearchParams({ guildId }).toString(),
                  }}>
                    {guildName}（{formatNumber(count)} 件）
                  </Link>
                </li>
              ))}
              {orphanedByGuild.length > 3 && (
                <li>ほか {formatNumber(orphanedByGuild.length - 3)} Guild</li>
              )}
            </ul>
            {canManage && (
              <a className="live-banner-link" href={dashboardHref}>Dashboard で確認</a>
            )}
          </div>
        )}
        <Outlet />
      </main>
    </div>
  )
}

function Login() {
  const [params] = useSearchParams()
  const target = params.get("returnTo")
  const returnTo = target && /^\/(?![\/\\])/.test(target) && !/[\\\u0000-\u0020]/.test(target) && target.length <= 1024
    ? target
    : "/recordings"
  return (
    <main className="login">
      <section className="login-card" aria-labelledby="login-title">
        <span className="login-mark" aria-hidden="true">V</span>
        <h1 id="login-title">Vorelis</h1>
        <p>録音を閲覧するにはログインしてください。</p>
        <button className="primary" type="button" onClick={() => visit(discordLoginUrl(returnTo))}>
          Discord でログイン
        </button>
      </section>
    </main>
  )
}

function Loading() {
  return <p className="panel message" role="status" aria-live="polite">読み込み中…</p>
}

function LoadError() {
  const error = useRouteError()
  const { pathname } = useLocation()
  return (
    <section>
      <h1>
        {pathname === "/recordings" ? "Recordings"
          : pathname === "/audit-logs" ? "Audit Logs"
            : pathname === "/settings" ? "Settings"
            : pathname === "/channels" ? "Channels"
            : pathname === "/live" ? "Live sessions"
            : pathname === "/transcripts" ? "Transcripts"
            : pathname === "/search" ? "検索"
              : "録音詳細"}
      </h1>
      <p className="panel message error" role="alert" aria-live="assertive">
        {error instanceof ApiError && error.status === 404
          ? "録音または関連するデータが見つかりません。"
          : error instanceof ApiError && error.status === 403
            ? "このデータを閲覧する権限がありません。"
            : "データの読み込みに失敗しました。"}
      </p>
      <Link to="/recordings">録音一覧へ</Link>
    </section>
  )
}

function requireSession<T>(load: (args: LoaderFunctionArgs) => Promise<T>) {
  return async (args: LoaderFunctionArgs) => {
    try {
      return await load(args)
    } catch (error) {
      if (error instanceof ApiError && error.status === 401) {
        const { pathname, search } = new URL(args.request.url)
        throw redirect(loginPath(pathname + search))
      }
      throw error
    }
  }
}

export const routes: RouteObject[] = [
  { path: "/login", element: <Login /> },
  {
    path: "/",
    element: <Shell />,
    children: [
      { index: true, element: <Navigate to="/recordings" replace /> },
      {
        path: "recordings",
        element: <Recordings />,
        loader: requireSession(loadRecordings),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      {
        path: "recordings/:id",
        element: <RecordingDetailPage />,
        loader: requireSession(loadRecording),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      {
        path: "search",
        element: <SearchPage />,
        loader: requireSession(loadSearch),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      {
        path: "audit-logs",
        element: <AuditLogs />,
        loader: requireSession(loadAuditLogs),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      {
        path: "settings",
        element: <SettingsPage />,
        loader: requireSession(loadSettings),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      {
        path: "channels",
        element: <ChannelsPage />,
        loader: requireSession(loadChannels),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      {
        path: "live",
        element: <LivePage />,
        loader: requireSession(loadLive),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      {
        path: "transcripts",
        element: <TranscriptsPage />,
        loader: requireSession(loadTranscripts),
        errorElement: <LoadError />,
        hydrateFallbackElement: <Loading />,
      },
      { path: "*", element: <Navigate to="/recordings" replace /> },
    ],
  },
]
