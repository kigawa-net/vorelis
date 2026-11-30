import { useEffect, useRef, useState } from "react"
import { Link, useLoaderData, useLocation, useNavigate } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api, ApiError } from "./api"
import type { RecordingExport } from "./api"
import { formatDuration, formatNumber, formatTime } from "./format"
import { loginPath, visit } from "./navigation"
import { RecordingGaps } from "./RecordingGaps"
import { RecordingDocuments } from "./RecordingDocuments"
import { StatusBadge } from "./Recordings"

export function loadRecording({ params, request }: LoaderFunctionArgs) {
  return api.recording(params.id!, request.signal)
}

export function RecordingDetailPage() {
  const recording = useLoaderData<typeof loadRecording>()
  const { search } = useLocation()

  return (
    <>
      <nav className="breadcrumbs" aria-label="パンくず">
        <Link to={{ pathname: "/recordings", search }}>Recordings</Link>
        <span aria-hidden="true">/</span>
        <span aria-current="page">{recording.channel.name}</span>
      </nav>
      <header className="page-heading">
        <h1>{recording.channel.name}</h1>
        <StatusBadge status={recording.status} />
      </header>
      <dl className="panel metadata">
        <div><dt>開始時刻</dt><dd>{formatTime(recording.startedAt)}</dd></div>
        <div><dt>終了時刻</dt><dd>{formatTime(recording.endedAt)}</dd></div>
        <div><dt>長さ</dt><dd>{formatDuration(recording.startedAt, recording.endedAt)}</dd></div>
        <div><dt>セグメント数</dt><dd>{formatNumber(recording.segmentCount)}</dd></div>
      </dl>
      <div className="detail-grid">
        <section className="panel detail-section">
          <h2>参加者</h2>
          {recording.participants.length ? (
            <ul className="detail-list">
              {recording.participants.map(({ id, userId, joinedAt, leftAt }) => (
                <li key={id}>
                  <strong>{userId}</strong>
                  <span>参加 {formatTime(joinedAt)} / 退出 {formatTime(leftAt)}</span>
                </li>
              ))}
            </ul>
          ) : <p>参加者は記録されていません。</p>}
        </section>
        <section className="panel detail-section">
          <h2>トラック</h2>
          {recording.tracks.length ? (
            <ul className="detail-list">
              {recording.tracks.map(({ id, userId, ssrc, lastSeqNo }) => (
                <li key={id}>
                  <strong>{id}</strong>
                  <span>ユーザー {userId} · SSRC {ssrc} · 最終シーケンス番号 {lastSeqNo ?? "—"}</span>
                </li>
              ))}
            </ul>
          ) : <p>トラックはありません。</p>}
        </section>
      </div>
      <RecordingGaps gaps={recording.gaps} summary={recording.gapSummary} tracks={recording.tracks} />
      <section className="panel detail-section">
        <h2>エクスポート</h2>
        {recording.exports.length ? (
          <ul className="detail-list">
            {recording.exports.map((item) => (
              <ExportItem key={`${recording.id}/${item.id}`} recordingId={recording.id} item={item} />
            ))}
          </ul>
        ) : <p>エクスポートはありません。</p>}
      </section>
      <RecordingDocuments key={recording.id} recordingId={recording.id} />
    </>
  )
}

function ExportItem({ recordingId, item }: { recordingId: string; item: RecordingExport }) {
  const navigate = useNavigate()
  const { pathname, search } = useLocation()
  const [message, setMessage] = useState("")
  const [audioUrl, setAudioUrl] = useState<string>()
  const [pending, setPending] = useState(false)
  const request = useRef<AbortController | null>(null)

  useEffect(() => () => request.current?.abort(), [])

  async function openExport(disposition: "inline" | "attachment") {
    if (request.current) return
    const controller = new AbortController()
    request.current = controller
    setMessage("")
    setPending(true)
    if (disposition === "inline") setAudioUrl(undefined)
    try {
      const { url } = await api.exportUrl(recordingId, item.id, disposition, controller.signal)
      if (controller.signal.aborted) return
      if (!/^https?:$/.test(new URL(url).protocol)) throw new Error("Invalid media URL")
      if (disposition === "attachment") visit(url)
      else setAudioUrl(url)
    } catch (error) {
      if (controller.signal.aborted) return
      if (error instanceof ApiError && error.status === 401) {
        void navigate(loginPath(pathname + search), { replace: true })
      } else {
        setMessage("エクスポートの URL を取得できませんでした。")
      }
    } finally {
      request.current = null
      if (!controller.signal.aborted) setPending(false)
    }
  }

  return (
    <li>
      <div className="export-header">
        <div>
          <strong>{item.format.toUpperCase()} · {item.trackId ? `トラック ${item.trackId}` : "ミックス"}</strong>
          <span>{formatNumber(item.bytes)} バイト · {formatTime(item.createdAt)}</span>
        </div>
        <div className="export-actions">
          <button type="button" disabled={pending} onClick={() => void openExport("inline")}>再生を準備</button>
          <button className="primary" type="button" disabled={pending}
            onClick={() => void openExport("attachment")}>ダウンロード</button>
        </div>
      </div>
      <div role="status" aria-live="polite">{pending ? "URL を取得中…" : ""}</div>
      {audioUrl && (
        <audio controls preload="none" src={audioUrl} aria-label={`${item.format} の音声`}
          onError={() => setMessage("音声を再生できませんでした。再生を準備し直してください。")} />
      )}
      {message && <p className="error" role="alert" aria-live="assertive">{message}</p>}
    </li>
  )
}
