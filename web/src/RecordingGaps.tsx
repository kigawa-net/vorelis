import type { GapSummary, RecordingDetail, RecordingGap } from "./api"
import { formatClock, formatNumber } from "./format"

/** Milliseconds as seconds with at most 3 decimals, so a 40 ms gap is not shown as 0. */
function seconds(millis: number) {
  return `${formatNumber(millis / 1000)} 秒`
}

/**
 * Lost-audio ranges of a recording. Only recorded data is shown: nothing is inferred or filled in,
 * and a gap without a track is labelled as session-level rather than guessed to belong to a speaker.
 */
export function RecordingGaps({ gaps, summary, tracks }: {
  gaps: RecordingGap[]
  summary: GapSummary
  tracks: RecordingDetail["tracks"]
}) {
  const speakers = new Map(tracks.map((track) => [track.id, track.userId]))

  return (
    <section className="panel detail-section" aria-labelledby="gaps-heading">
      <h2 id="gaps-heading">欠損</h2>
      {summary.count === 0 ? <p>欠損なし</p> : (
        <>
          <dl className="gap-summary">
            <div><dt>件数</dt><dd>{formatNumber(summary.count)} 件</dd></div>
            <div><dt>合計</dt><dd>{seconds(summary.totalMillis)}</dd></div>
            <div><dt>最長</dt><dd>{seconds(summary.longestMillis)}</dd></div>
          </dl>
          <details className="gap-details">
            <summary>欠損の一覧を表示</summary>
            <div className="gap-scroll" tabIndex={0} role="region" aria-label="欠損の一覧">
              <table>
                <thead>
                  <tr><th scope="col">開始</th><th scope="col">長さ</th><th scope="col">理由</th><th scope="col">対象</th></tr>
                </thead>
                <tbody>
                  {gaps.map((gap) => (
                    <tr key={gap.id}>
                      <td>{formatClock(gap.startMillis)}</td>
                      <td>{seconds(gap.endMillis - gap.startMillis)}</td>
                      <td>{gap.reason}</td>
                      <td>{gap.trackId === null ? "セッション全体" : `ユーザー ${speakers.get(gap.trackId) ?? "不明"}`}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </details>
        </>
      )}
    </section>
  )
}
