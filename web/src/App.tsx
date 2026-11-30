import {
  Link, Navigate, NavLink, Outlet, redirect, useLocation, useNavigation,
  useRouteError, useSearchParams,
} from "react-router"
import type { LoaderFunctionArgs, RouteObject } from "react-router"
import { ApiError, discordLoginUrl } from "./api"
import { AuditLogs, loadAuditLogs } from "./AuditLogs"
import { ChannelsPage, loadChannels } from "./Channels"
import { LivePage, loadLive, loadTranscripts, TranscriptsPage } from "./LiveTranscripts"
import { loadRecordings, Recordings } from "./Recordings"
import { loadRecording, RecordingDetailPage } from "./RecordingDetail"
import { loadSearch, SearchPage } from "./Search"
import { loadSettings, SettingsPage } from "./Settings"
import { loginPath, visit } from "./navigation"

function Shell() {
  const navigation = useNavigation()
  return (
    <div className="shell">
      <aside className="sidebar">
        <div className="brand">Vorelis</div>
        <nav aria-label="メインメニュー">
          <ul className="nav-list">
            <li><NavLink to="/recordings">Recordings</NavLink></li>
            <li><NavLink to="/live">Live sessions</NavLink></li>
            <li><NavLink to="/transcripts">Transcripts</NavLink></li>
            <li><NavLink to="/channels">Channels</NavLink></li>
            <li><NavLink to="/audit-logs">Audit Logs</NavLink></li>
            <li><NavLink to="/settings">Settings</NavLink></li>
          </ul>
        </nav>
      </aside>
      <main className="workspace">
        <div className="navigation-status" role="status" aria-live="polite">
          {navigation.state === "loading" ? "読み込み中…" : ""}
        </div>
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
