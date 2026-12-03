import { useEffect, useState } from "react"
import type { ReactNode } from "react"
import { api, ApiError } from "./api"
import type { ChatMessage, Transcript } from "./api"
import { formatNumber } from "./format"
import { MinutesMarkdown } from "./MinutesMarkdown"

type DocumentState<T> =
  | { status: "loading" | "missing" | "error" }
  | { status: "ready"; data: T }

export function RecordingDocuments({ recordingId, live = false }: { recordingId: string; live?: boolean }) {
  return (
    <>
      <RecordingDocument title="文字起こし" recordingId={recordingId} load={api.transcript} live={live}>
        {(transcript) => <TranscriptContent transcript={transcript} />}
      </RecordingDocument>
      <RecordingDocument title="議事録" recordingId={recordingId} load={api.summary} live={live}>
        {({ markdown }) => (
          <>
            <div className="document-actions">
              <CopyButton label="Markdown をコピー" text={markdown} />
            </div>
            <div className="document-scroll minutes" role="region" aria-label="議事録本文" tabIndex={0}>
              <MinutesMarkdown markdown={markdown} />
            </div>
          </>
        )}
      </RecordingDocument>
      <RecordingDocument title="テキストチャット" recordingId={recordingId} load={api.chat} live={live}>
        {(messages) => <ChatContent messages={messages} />}
      </RecordingDocument>
    </>
  )
}

function RecordingDocument<T>({ title, recordingId, load, children, live = false }: {
  title: string
  recordingId: string
  load: (id: string, signal: AbortSignal) => Promise<T>
  children: (data: T) => ReactNode
  live?: boolean
}) {
  const [attempt, setAttempt] = useState(0)
  const [state, setState] = useState<DocumentState<T>>({ status: "loading" })

  useEffect(() => {
    const controller = new AbortController()
    async function request(signal: AbortSignal) {
      try {
        const data = await load(recordingId, signal)
        if (!signal.aborted) setState({ status: "ready", data })
      } catch (error) {
        if (signal.aborted) return
        setState({ status: error instanceof ApiError && error.status === 404 ? "missing" : "error" })
      }
    }
    void request(controller.signal)
    if (!live) return () => controller.abort()
    // 録音中は 10 秒ごとに再取得し、暫定の文字起こし・議事録を追う。アンマウントで止める。
    const poll = setInterval(() => {
      const pollController = new AbortController()
      void request(pollController.signal)
    }, 10_000)
    return () => {
      controller.abort()
      clearInterval(poll)
    }
  }, [recordingId, load, attempt, live])

  function retry() {
    setState({ status: "loading" })
    setAttempt((previous) => previous + 1)
  }

  return (
    <details className="panel detail-section recording-document" open>
      <summary><h2>{title}</h2></summary>
      {state.status === "loading" && <p role="status">{title}を読み込み中…</p>}
      {state.status === "missing" && <p>{title}はまだありません。</p>}
      {state.status === "error" && (
        <div className="document-actions">
          <span className="error" role="alert">{title}を読み込めませんでした。</span>
          <button type="button" onClick={retry}>再試行</button>
        </div>
      )}
      {state.status === "ready" && children(state.data)}
    </details>
  )
}

function formatOffset(millis: number) {
  const seconds = Math.floor(millis / 1000)
  return `${String(Math.floor(seconds / 60)).padStart(2, "0")}:${String(seconds % 60).padStart(2, "0")}`
}

/** Uses the recorded Discord display name when available; otherwise labels by the last four characters of the user ID. */
function speakerLabel(userId: string, userNames?: Record<string, string>) {
  return userNames?.[userId] ?? `ユーザー ${userId.slice(-4)}`
}

function TranscriptContent({ transcript }: { transcript: Transcript }) {
  const { language, model, durationSeconds, segments, text, userNames } = transcript
  const [query, setQuery] = useState("")
  const keyword = query.trim().toLowerCase()
  const matchingSegments = segments
    .map((segment, index) => ({ ...segment, index }))
    .filter((segment) => !keyword || segment.text.toLowerCase().includes(keyword))
  const fullText = text ?? segments.map((segment) => segment.text).join("\n")

  return (
    <>
      <dl className="metadata transcript-metadata">
        <div><dt>言語</dt><dd>{language ?? "—"}</dd></div>
        <div><dt>モデル</dt><dd>{model ?? "—"}</dd></div>
        <div><dt>長さ</dt><dd>{durationSeconds == null ? "—" : `${formatNumber(durationSeconds)} 秒`}</dd></div>
      </dl>
      <div className="document-actions">
        <CopyButton label="全文をコピー" text={fullText} />
        {segments.length > 0 && (
          <label className="segment-search">
            セグメントを検索
            <input type="search" value={query} onChange={(event) => setQuery(event.target.value)} />
          </label>
        )}
      </div>
      {matchingSegments.length > 0 ? (
        <div className="document-scroll" role="region" aria-label="文字起こしのセグメント" tabIndex={0}>
          <ul className="detail-list transcript-list">
            {matchingSegments.map(({ index, startMillis, endMillis, text, userId }) => (
              <li key={index}>
                <span className="segment-time">{formatOffset(startMillis)} – {formatOffset(endMillis)}</span>
                {userId && <span className="segment-speaker">{speakerLabel(userId, userNames)}</span>}
                <span className="segment-text">{text}</span>
              </li>
            ))}
          </ul>
        </div>
      ) : segments.length > 0 ? (
        <p role="status">一致するセグメントはありません。</p>
      ) : text ? (
        <div className="document-scroll segment-text" role="region" aria-label="文字起こし本文" tabIndex={0}>
          {text}
        </div>
      ) : <p>セグメントはありません。</p>}
    </>
  )
}

function ChatContent({ messages }: { messages: ChatMessage[] }) {
  const [query, setQuery] = useState("")
  const keyword = query.trim().toLowerCase()
  const matching = messages.filter((message) => !keyword || message.text.toLowerCase().includes(keyword))
  const fullText = messages.map((message) => `[${formatOffset(message.offsetMillis)}] ${message.displayName ?? `ユーザー ${message.userId.slice(-4)}`}: ${message.text}`).join("\n")

  return (
    <>
      <div className="document-actions">
        <CopyButton label="全文をコピー" text={fullText} />
        {messages.length > 0 && (
          <label className="segment-search">
            チャットを検索
            <input type="search" value={query} onChange={(event) => setQuery(event.target.value)} />
          </label>
        )}
      </div>
      {matching.length > 0 ? (
        <div className="document-scroll" role="region" aria-label="テキストチャットの投稿" tabIndex={0}>
          <ul className="detail-list transcript-list">
            {matching.map(({ id, offsetMillis, text, userId, displayName }) => (
              <li key={id}>
                <span className="segment-time">{formatOffset(offsetMillis)}</span>
                <span className="segment-speaker">{displayName ?? `ユーザー ${userId.slice(-4)}`}</span>
                <span className="segment-text">{text}</span>
              </li>
            ))}
          </ul>
        </div>
      ) : messages.length > 0 ? (
        <p role="status">一致する投稿はありません。</p>
      ) : <p>投稿はありません。</p>}
    </>
  )
}

function CopyButton({ label, text }: { label: string; text: string }) {
  const [result, setResult] = useState<"idle" | "copied" | "error">("idle")

  async function copy() {
    setResult("idle")
    try {
      await navigator.clipboard.writeText(text)
      setResult("copied")
    } catch {
      setResult("error")
    }
  }

  return (
    <div className="copy-action">
      <button type="button" disabled={!text} onClick={() => void copy()}>{label}</button>
      {result === "copied" && <span role="status">コピーしました。</span>}
      {result === "error" && <span className="error" role="alert">コピーできませんでした。</span>}
    </div>
  )
}
