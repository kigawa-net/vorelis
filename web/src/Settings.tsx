import { Link, useLoaderData } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { api } from "./api"
import { PageHeading } from "./PageHeading"

export const runbookUrl = "https://github.com/kigawa-net/vorelis/blob/main/docs/operations/first-connection.md"

export function loadSettings({ request }: LoaderFunctionArgs) {
  return api.settings(request.signal)
}

const onOff = (on: boolean, yes = "有効", no = "無効") => (
  <strong className={on ? "status-on" : "status-off"}>{on ? yes : no}</strong>
)
const unset = (value: number | null, unit: string) =>
  value === null ? <span>未指定（bot の既定値）</span> : <strong>{value.toLocaleString()} {unit}</strong>

export function SettingsPage() {
  const s = useLoaderData<typeof loadSettings>() as Awaited<ReturnType<typeof loadSettings>>
  return (
    <section>
      <PageHeading title="Settings" description="API プロセスの設定を表示します（読み取り専用）。" />
      <p className="panel policy-note" role="note">
        これらの値は環境変数で設定され、この画面からは変更できません。
        表示は API プロセスの環境変数に基づきます。bot / worker の環境変数が異なる場合、実際の動作とは一致しないことがあります。
        録音ポリシーは <Link to="/channels">Channels</Link> 画面で編集できます。
        設定方法は <a href={runbookUrl} target="_blank" rel="noreferrer">運用手順書（docs/operations/first-connection.md）</a> を参照してください。
      </p>
      <div className="settings-grid">
        <article className="panel" aria-label="バージョン">
          <h2>バージョン</h2>
          <p><strong>{s.version}</strong></p>
        </article>
        <article className="panel" aria-label="保持期間">
          <h2>保持期間</h2>
          <p>{onOff(s.retention.enabled)}</p>
          {s.retention.enabled
            ? <p>{s.retention.days} 日を過ぎた録音を削除（{s.retention.sweepSeconds} 秒ごとに確認）</p>
            : <p>自動削除は行いません。</p>}
        </article>
        <article className="panel" aria-label="文字起こし">
          <h2>文字起こし</h2>
          <p>{onOff(s.stt.enabled)}</p>
        </article>
        <article className="panel" aria-label="議事録">
          <h2>議事録</h2>
          <p>{onOff(s.summary.enabled)}</p>
        </article>
        <article className="panel" aria-label="Webhook">
          <h2>Webhook</h2>
          <p>{onOff(s.webhook.configured, "設定済み", "未設定")}</p>
        </article>
        <article className="panel" aria-label="メトリクス">
          <h2>メトリクス</h2>
          <p>{onOff(s.metrics.enabled)}</p>
        </article>
        <article className="panel" aria-label="録音">
          <h2>録音</h2>
          <dl>
            <dt>セグメント長</dt><dd>{unset(s.recording.segmentSeconds, "秒")}</dd>
            <dt>再接続の試行回数</dt><dd>{unset(s.recording.reconnectAttempts, "回")}</dd>
            <dt>欠損として記録する最小長</dt><dd>{unset(s.recording.gapMinMillis, "ミリ秒")}</dd>
          </dl>
        </article>
      </div>
    </section>
  )
}
