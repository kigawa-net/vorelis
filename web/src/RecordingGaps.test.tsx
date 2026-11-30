import { cleanup, render, screen, within } from "@testing-library/react"
import { afterEach, describe, expect, it } from "vitest"
import type { RecordingGap } from "./api"
import { RecordingGaps } from "./RecordingGaps"

const tracks = [{ id: "track-1", userId: "400", ssrc: 1, lastSeqNo: null }]
const gaps: RecordingGap[] = [
  { id: "g1", trackId: "track-1", startMillis: 65_000, endMillis: 65_040, reason: "packet.loss" },
  { id: "g2", trackId: null, startMillis: 5_000, endMillis: 7_500, reason: "voice.disconnected" },
  { id: "g3", trackId: "missing", startMillis: 3_600_000, endMillis: 3_601_000, reason: "unknown" },
]

afterEach(cleanup)

describe("RecordingGaps", () => {
  it("says there is no gap when the count is 0 and shows no list", () => {
    render(<RecordingGaps gaps={[]} summary={{ count: 0, totalMillis: 0, longestMillis: 0 }} tracks={tracks} />)
    expect(screen.getByRole("heading", { name: "欠損" })).toBeTruthy()
    expect(screen.getByText("欠損なし")).toBeTruthy()
    expect(screen.queryByRole("table", { hidden: true })).toBeNull()
  })

  it("shows the summary as given by the API", () => {
    render(<RecordingGaps gaps={gaps} summary={{ count: 3, totalMillis: 3_540, longestMillis: 2_500 }} tracks={tracks} />)
    const summary = screen.getByText("件数").closest("dl")!
    expect(summary.textContent).toBe("件数3 件合計3.54 秒最長2.5 秒")
    expect(screen.queryByText("欠損なし")).toBeNull()
  })

  it("lists start as mm:ss, length in seconds, reason and the speaker", () => {
    render(<RecordingGaps gaps={gaps} summary={{ count: 3, totalMillis: 3_540, longestMillis: 2_500 }} tracks={tracks} />)
    const rows = within(screen.getByRole("region", { name: "欠損の一覧", hidden: true })).getAllByRole("row", { hidden: true }).slice(1)
    const cells = rows.map((row) => within(row).getAllByRole("cell", { hidden: true }).map((cell) => cell.textContent))
    expect(cells).toEqual([
      ["01:05", "0.04 秒", "packet.loss", "ユーザー 400"],
      ["00:05", "2.5 秒", "voice.disconnected", "セッション全体"],
      ["60:00", "1 秒", "unknown", "ユーザー 不明"],
    ])
  })

  it("keeps a long list inside a scroll area and collapsed by default", () => {
    const many = Array.from({ length: 200 }, (_, i): RecordingGap => ({
      id: `g${i}`, trackId: null, startMillis: i * 1000, endMillis: i * 1000 + 100, reason: "voice.disconnected",
    }))
    const { container } = render(<RecordingGaps gaps={many} summary={{ count: 200, totalMillis: 20_000, longestMillis: 100 }} tracks={[]} />)
    expect(container.querySelector("details")?.hasAttribute("open")).toBe(false)
    expect(container.querySelector("details .gap-scroll")).not.toBeNull()
  })
})
