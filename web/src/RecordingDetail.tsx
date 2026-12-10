import { useEffect, useRef, useState } from "react"
import { Link, useLoaderData, useLocation, useNavigate, useRevalidator } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api, ApiError } from "./api"
import type { RecordingExport, RecordingJob } from "./api"
import { formatDuration, formatElapsed, formatNumber, formatTime } from "./format"
import { visit } from "./navigation"
import { RecordingGaps } from "./RecordingGaps"
import { RecordingDocuments } from "./RecordingDocuments"
import { StatusBadge } from "./Recordings"

export function loadRecording({ params, request }: LoaderFunctionArgs) {
  return api.recording(params.id!, request.signal)
}

/** Statuses shown while the bot is still capturing or reconnecting. */
const activeStatusLabels: Record<string, string> = {
  RECORDING: "録音中",
  RECONNECTING: "再接続中",
  CONNECTING: "接続中",
}

/** Statuses shown while the server finalizes the file and runs the post-processing pipeline. */
const processingStatusLabels: Record<string, string> = {
  FINALIZING: "仕上げ中",
  PROCESSING: "処理中",
}

type TrackProgress = { advanced: boolean | null; lastAdvancedAt: number | null }

/**
 * Matches the Prometheus rule `VorelisSessionsStuckProcessing`: a recording that has been in
 * post-processing for this long with no job left to run is not progressing on its own.
 */
export const stuckProcessingMillis = 15 * 60_000

/** Returns to the list the user came from, falling back to Recordings. */
function sourceBreadcrumb(search: string) {
  const params = new URLSearchParams(search)
  const from = params.get("from")
  params.delete("from")
  if (from === "transcripts") {
    return { to: { pathname: "/transcripts", search: params.toString() }, label: "Transcripts" }
  }
  if (from === "live") {
    params.delete("offset")
    return { to: { pathname: "/live", search: params.toString() }, label: "Live sessions" }
  }
  return { to: { pathname: "/recordings", search: params.toString() }, label: "Recordings" }
}

export function RecordingDetailPage() {
  const recording = useLoaderData<typeof loadRecording>()
  const { search } = useLocation()
  const breadcrumb = sourceBreadcrumb(search)
  const revalidator = useRevalidator()
  const activeLabel = activeStatusLabels[recording.status]
  const processingLabel = processingStatusLabels[recording.status]
  // Both capture and post-processing are non-terminal: keep polling until the recording settles.
  const pending = activeLabel != null || processingLabel != null
  const [now, setNow] = useState(() => Date.now())
  const [updatedAt, setUpdatedAt] = useState(() => Date.now())
  // Compare lastSeqNo between refreshes so a live recording shows which tracks still arrive.
  const previousSequences = useRef(new Map<string, number | null>())
  const lastAdvancedAt = useRef(new Map<string, number>())
  const [trackProgress, setTrackProgress] = useState<Map<string, TrackProgress>>(() => new Map())

  useEffect(() => {
    setUpdatedAt(Date.now())
  }, [recording])

  useEffect(() => {
    if (!activeLabel) {
      previousSequences.current = new Map()
      lastAdvancedAt.current = new Map()
      setTrackProgress(new Map())
      return
    }
    const previous = previousSequences.current
    const nextSequences = new Map<string, number | null>()
    const nextProgress = new Map<string, TrackProgress>()
    for (const track of recording.tracks) {
      const before = previous.get(track.id)
      const advanced = before === undefined ? null
        : track.lastSeqNo != null && before != null && track.lastSeqNo > before
      if (advanced) lastAdvancedAt.current.set(track.id, Date.now())
      nextSequences.set(track.id, track.lastSeqNo ?? null)
      nextProgress.set(track.id, {
        advanced,
        lastAdvancedAt: lastAdvancedAt.current.get(track.id) ?? null,
      })
    }
    previousSequences.current = nextSequences
    setTrackProgress(nextProgress)
  }, [recording, activeLabel])

  const retryPending = (recording.jobs ?? []).some((job) => job.status === "PENDING" && job.attempts > 0)
  const processingJobs = recording.jobs ?? []
  const jobActive = processingJobs.some((job) => job.status === "PENDING" || job.status === "RUNNING")
  const jobFailed = processingJobs.some((job) => job.failed)
  // No job is left to run while the session still says "processing": it will not finish by itself.
  const stuck = processingLabel != null && recording.endedAt != null && processingJobs.length > 0 &&
    !jobActive && !jobFailed && now - Date.parse(recording.endedAt) > stuckProcessingMillis

  useEffect(() => {
    // Tick for elapsed time during capture, the stuck threshold, and retry countdowns.
    if (!activeLabel && !processingLabel && !retryPending) return
    const tick = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(tick)
  }, [activeLabel, processingLabel, retryPending])

  useEffect(() => {
    if (!pending) return
    const poll = setInterval(() => { void revalidator.revalidate() }, 10_000)
    return () => clearInterval(poll)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pending, revalidator.revalidate])

  // Prefer the Discord display name captured at recording time; fall back to the raw ID.
  const displayNames = new Map<string, string>()
  const trackNames = new Map<string, string>()
  for (const track of recording.tracks) {
    if (track.displayName) displayNames.set(track.userId, track.displayName)
    trackNames.set(track.id, track.displayName || `ユーザー ${track.userId}`)
  }

  // The API only requeues post-processing or completed recordings (409 otherwise): a FAILED
  // session with failed jobs can never be requeued, so do not offer the button there.
  const canRequeue = (stuck || jobFailed) &&
    (recording.status === "FINALIZING" || recording.status === "PROCESSING" || recording.status === "COMPLETED")
  const [requeueing, setRequeueing] = useState(false)
  const [requeueMessage, setRequeueMessage] = useState("")

  // Orphaned live sessions never leave RECORDING on their own (no bot holds the lease).
  const canFinish = activeLabel != null && recording.orphaned === true
  const [finishing, setFinishing] = useState(false)
  const [finishMessage, setFinishMessage] = useState("")

  async function finish() {
    setFinishing(true)
    setFinishMessage("")
    try {
      await api.finishRecording(recording.id)
      setFinishMessage("後処理を開始しました。仕上げが終わると自動で表示されます。")
      await revalidator.revalidate()
    } catch (error) {
      setFinishMessage(error instanceof ApiError && error.status === 409
        ? "後処理を開始できません。ボットが復帰したか、ジョブが動いている可能性があります。"
        : "後処理の開始に失敗しました。時間をおいて再試行してください。")
    } finally {
      setFinishing(false)
    }
  }

  async function requeue() {
    setRequeueing(true)
    setRequeueMessage("")
    try {
      const result = await api.requeueRecording(recording.id)
      setRequeueMessage(`再投入しました（${result.queued.map((type) => jobLabels[type] ?? type).join("、")}）`)
      await revalidator.revalidate()
    } catch (error) {
      setRequeueMessage(error instanceof ApiError && error.status === 409
        ? "再投入できるジョブがありません。処理が進んでいるか、失敗した工程が無い可能性があります。"
        : "再投入に失敗しました。時間をおいて再試行してください。")
    } finally {
      setRequeueing(false)
    }
  }

  const stalledTrackCount = activeLabel
    ? recording.tracks.filter((track) => trackProgress.get(track.id)?.advanced === false).length
    : 0

  return (
    <>
      <nav className="breadcrumbs" aria-label="パンくず">
        <Link to={breadcrumb.to}>{breadcrumb.label}</Link>
        <span aria-hidden="true">/</span>
        <span aria-current="page">{recording.channel.name}</span>
      </nav>
      {activeLabel && (
        <div className="live-banner" role="status" aria-live="polite">
          <span className="live-dot" aria-hidden="true" />
          <strong>{activeLabel}</strong>
          <span>経過 {formatElapsed(recording.startedAt, now)}</span>
          <span className="live-updated">最終更新 {new Date(updatedAt).toLocaleTimeString()}</span>
        </div>
      )}
      {canFinish && (
        <div className="live-banner warning" role="alert">
          <span className="live-dot" aria-hidden="true" />
          <strong>保持者がいません</strong>
          <span>ボットがこの録音を保持しておらず、自然回復しません。後処理を開始すると仕上げに進みます。</span>
        </div>
      )}
      {(canFinish || finishMessage) && (
        <div className="requeue-bar" role="group" aria-label="後処理の開始">
          {canFinish && (
            <button type="button" className="primary" disabled={finishing} onClick={() => void finish()}>
              {finishing ? "開始中…" : "後処理を開始"}
            </button>
          )}
          <span role="status">{finishMessage}</span>
        </div>
      )}
      {processingLabel && (
        <div className="live-banner processing" role="status" aria-live="polite">
          <span className="live-dot" aria-hidden="true" />
          <strong>{processingLabel}</strong>
          <span>音声の書き出しと文字起こしを進めています。完了すると自動で表示されます。</span>
          <span className="live-updated">最終更新 {new Date(updatedAt).toLocaleTimeString()}</span>
        </div>
      )}
      {recording.silent && (
        <div className="live-banner warning" role="alert">
          <span className="live-dot" aria-hidden="true" />
          <strong>音声が残っていません</strong>
          <span>
            参加者の音声が届いていたのに、セグメントが1件も保存されませんでした。
            運用手順（docs/operations/monitoring.md）の「無音のまま完了した録音」を参照してください。
          </span>
        </div>
      )}
      {stuck && (
        <div className="live-banner warning" role="alert">
          <span className="live-dot" aria-hidden="true" />
          <strong>処理が止まっています</strong>
          <span>
            終了から {formatNumber(Math.floor((now - Date.parse(recording.endedAt!)) / 60_000))} 分経過しましたが、
            実行中のジョブがありません。運用手順（docs/operations/monitoring.md）の「処理中のまま止まった録音」を参照してください。
          </span>
        </div>
      )}
      {(canRequeue || requeueMessage) && (
        <div className="requeue-bar" role="group" aria-label="処理の再投入">
          {canRequeue && (
            <button type="button" className="primary" disabled={requeueing} onClick={() => void requeue()}>
              {requeueing ? "再投入中…" : "処理を再投入"}
            </button>
          )}
          <span role="status">{requeueMessage}</span>
        </div>
      )}
      {activeLabel && stalledTrackCount > 0 && (
        <div className="live-banner warning" role="alert">
          <span className="live-dot" aria-hidden="true" />
          <strong>{formatNumber(stalledTrackCount)} トラック</strong>で音声の受信が止まっています
        </div>
      )}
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
              {recording.participants.map(({ id, userId, joinedAt, leftAt }) => {
                const displayName = displayNames.get(userId)
                return (
                  <li key={id}>
                    <strong>{displayName ?? userId}</strong>
                    <span>
                      {displayName && `ID ${userId} · `}
                      参加 {formatTime(joinedAt)} / 退出 {formatTime(leftAt)}
                    </span>
                  </li>
                )
              })}
            </ul>
          ) : <p>参加者は記録されていません。</p>}
        </section>
        <section className="panel detail-section">
          <h2>トラック</h2>
          {recording.tracks.length ? (
            <ul className="detail-list">
              {recording.tracks.map(({ id, userId, ssrc, lastSeqNo, displayName }) => {
                const progress = trackProgress.get(id)
                const liveStatus = !activeLabel || progress == null ? null
                  : progress.advanced === null ? "計測中"
                  : lastSeqNo == null ? "未受信"
                    : progress.advanced ? "受信中"
                      : progress.lastAdvancedAt == null ? "停止"
                        : `停止（最終受信 ${formatNumber(Math.max(0, Math.floor((now - progress.lastAdvancedAt) / 1000)))} 秒前）`
                const liveClass = lastSeqNo == null ? ""
                  : progress?.advanced === false ? "stopped" : progress?.advanced ? "receiving" : ""
                return (
                  <li key={id}>
                    <strong>{displayName || `ユーザー ${userId}`}</strong>
                    <span>
                      ID {userId} · トラック {id} · SSRC {ssrc} · 最終シーケンス番号 {lastSeqNo ?? "—"}
                      {liveStatus && (
                        <> · <span className={`live-track-status ${liveClass}`}>{liveStatus}</span></>
                      )}
                    </span>
                  </li>
                )
              })}
            </ul>
          ) : <p>トラックはありません。</p>}
        </section>
      </div>
      <RecordingGaps gaps={recording.gaps} summary={recording.gapSummary} tracks={recording.tracks} />
      {recording.jobs && recording.jobs.length > 0 && <JobPipeline jobs={recording.jobs} now={now} />}
      <section className="panel detail-section">
        <h2>エクスポート</h2>
        {recording.exports.length ? (
          <ul className="detail-list">
            {recording.exports.map((item) => (
              <ExportItem key={`${recording.id}/${item.id}`} recordingId={recording.id} item={item}
                trackName={item.trackId ? trackNames.get(item.trackId) : undefined} />
            ))}
          </ul>
        ) : <p>エクスポートはありません。</p>}
      </section>
      {/* Remount when the status changes so documents are fetched again once processing completes.
          Keep polling through finalizing/processing so transcripts appear without a reload. */}
      <RecordingDocuments key={`${recording.id}-${recording.status}`} recordingId={recording.id} live={pending} />
      <DeleteRecording recordingId={recording.id} channelName={recording.channel.name}
        status={recording.status} backTo={breadcrumb.to} />
    </>
  )
}

const jobLabels: Record<string, string> = {
  FINALIZE_RECORDING: "録音の確定",
  MIX_AUDIO: "音声のミックス",
  TRANSCRIBE_AUDIO: "文字起こし",
  GENERATE_SUMMARY: "議事録の生成",
}

/**
 * One row per job type: a recording can be processed more than once (retry, per-track STT), and the
 * pipeline reads better as 確定 → ミックス → 文字起こし → 議事録. The worst state wins so a failed
 * re-run is not hidden behind a completed one.
 */
function collapseJobs(jobs: RecordingJob[]): RecordingJob[] {
  const rank = (job: RecordingJob) => job.failed ? 3
    : job.status === "RUNNING" ? 2
      : job.status === "PENDING" ? 1 : 0
  const byType = new Map<string, RecordingJob>()
  for (const job of jobs) {
    const seen = byType.get(job.type)
    if (seen == null || rank(job) > rank(seen)) byType.set(job.type, job)
  }
  return [...byType.values()]
}

/** The post-processing pipeline of one recording, so a stuck stage is visible without DB access. */
function JobPipeline({ jobs, now }: { jobs: RecordingJob[]; now: number }) {
  const stages = collapseJobs(jobs)
  return (
    <section className="panel detail-section" aria-label="処理の進行状況">
      <h2>処理の進行状況</h2>
      <ol className="job-list">
        {stages.map((job) => {
          const state = job.failed ? "failed"
            : job.status === "COMPLETED" ? "done"
              : job.status === "RUNNING" ? "running" : "pending"
          return (
            <li key={job.type} className={`job ${state}`}>
              <span className="job-name">{jobLabels[job.type] ?? job.type}</span>
              <span className="job-state">
                {state === "done" ? "完了"
                  : state === "running" ? "実行中"
                    : state === "failed" ? `失敗（${formatNumber(job.attempts)}/${formatNumber(job.maxAttempts)} 回）`
                      : job.attempts > 0
                        ? `再試行待ち（${formatNumber(job.attempts)}/${formatNumber(job.maxAttempts)} 回・${formatNumber(Math.max(0, Math.floor((Date.parse(job.runAt) - now) / 1000)))} 秒後）`
                        : "待機中"}
              </span>
            </li>
          )
        })}
      </ol>
      {stages.some((job) => job.failed) && (
        <p className="error" role="alert">
          失敗した工程があります。上の「処理を再投入」から再実行するか、運用手順（docs/operations/monitoring.md）を参照してください。
        </p>
      )}
    </section>
  )
}

const deletableStatuses = new Set(["COMPLETED", "FAILED"])
/** Requests asynchronous deletion. The API refuses while a recording is still being captured or processed. */
function DeleteRecording({ recordingId, channelName, status, backTo }: {
  recordingId: string
  channelName: string
  status: string
  backTo: { pathname: string; search: string }
}) {
  const navigate = useNavigate()
  const [confirming, setConfirming] = useState(false)
  const [deleting, setDeleting] = useState(false)
  const [message, setMessage] = useState("")
  const deletable = deletableStatuses.has(status)

  async function remove() {
    setDeleting(true)
    setMessage("")
    try {
      await api.deleteRecording(recordingId)
      navigate(backTo, { replace: true })
    } catch (error) {
      const detail = error instanceof ApiError && error.status === 409
        ? "録音中・処理中のため削除できません。完了してから削除してください。"
        : "削除を受け付けられませんでした。時間をおいて再試行してください。"
      setMessage(detail)
      setConfirming(false)
      setDeleting(false)
    }
  }

  return (
    <section className="panel detail-section danger-zone" aria-label="録音の削除">
      <h2>録音の削除</h2>
      {!deletable && (
        <p>録音中・処理中のため削除できません。完了すると削除できるようになります。</p>
      )}
      {deletable && !confirming && (
        <button type="button" className="danger" onClick={() => { setConfirming(true); setMessage("") }}>
          この録音を削除…
        </button>
      )}
      {deletable && confirming && (
        <>
          <p className="danger-note" role="alert">
            「{channelName}」の音声・文字起こし・議事録・チャットを削除します。この操作は取り消せません。
          </p>
          <div className="delete-actions">
            <button type="button" className="danger" disabled={deleting} onClick={() => void remove()}>
              {deleting ? "削除を受け付けました…" : "削除する"}
            </button>
            <button type="button" disabled={deleting} onClick={() => setConfirming(false)}>やめる</button>
          </div>
        </>
      )}
      {message && <p className="error" role="alert">{message}</p>}
    </section>
  )
}

function ExportItem({ recordingId, item, trackName }: {
  recordingId: string
  item: RecordingExport
  trackName?: string
}) {
  const [message, setMessage] = useState("")
  const [audioUrl, setAudioUrl] = useState<string>()
  const pending = false

  // 署名付き URL はクラスタ内エンドポイントを指すことがあり、ブラウザから到達できない
  // （mixed content / DNS 解決不可）。API が中継する同一オリジンの URL を使う。
  function openExport(disposition: "inline" | "attachment") {
    setMessage("")
    const url = api.exportContentUrl(recordingId, item.id, disposition === "attachment")
    if (disposition === "attachment") visit(url)
    else setAudioUrl(url)
  }

  return (
    <li>
      <div className="export-header">
        <div>
          <strong>{item.format.toUpperCase()} · {item.trackId ? trackName ?? `トラック ${item.trackId}` : "ミックス"}</strong>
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
