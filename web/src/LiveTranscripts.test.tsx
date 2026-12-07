import { act, cleanup, render, screen, within } from "@testing-library/react"
import { createMemoryRouter, RouterProvider } from "react-router"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { api } from "./api"
import type { RecordingDetail, RecordingSummary } from "./api"
import { routes } from "./App"
import { formatElapsed } from "./format"

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: { me: vi.fn(), channels: vi.fn(), recordings: vi.fn(), recording: vi.fn(), live: vi.fn(), stuck: vi.fn() },
}))

const guilds = [{ id: "g1", discordId: "1", name: "Guild 1" }]
const channels = [{ id: "ch-a", discordId: "201", name: "voice-a" }]
const live: RecordingSummary = {
  id: "r1", channelId: "ch-a", status: "RECORDING", startedAt: "2026-01-01T00:00:00Z", endedAt: null, participantCount: 3,
}
const done: RecordingSummary = {
  id: "r2", channelId: "ch-a", status: "COMPLETED", startedAt: "2026-01-01T00:00:00Z",
  endedAt: "2026-01-01T00:01:05Z", participantCount: 2,
}
const liveDetail: RecordingDetail = {
  id: "r1",
  channel: channels[0],
  status: "RECORDING",
  startedAt: live.startedAt,
  endedAt: null,
  participants: [],
  tracks: [{ id: "t1", userId: "u1", ssrc: 11, lastSeqNo: 120 }],
  segmentCount: 42,
  exports: [],
  gaps: [{ id: "g1", trackId: "t1", startMillis: 1000, endMillis: 1200, reason: "packet.loss" }],
  gapSummary: { count: 1, totalMillis: 200, longestMillis: 200 },
}
let router: ReturnType<typeof createMemoryRouter> | undefined

async function open(path: string) {
  router = createMemoryRouter(routes, { initialEntries: [path] })
  render(<RouterProvider router={router} />)
  await act(async () => { await vi.advanceTimersByTimeAsync(0) })
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["setInterval", "clearInterval", "Date"] })
  vi.setSystemTime(new Date("2026-01-01T00:00:10Z"))
  vi.resetAllMocks()
  vi.mocked(api.me).mockResolvedValue({ userId: "u", guilds, manageGuildIds: [] })
  vi.mocked(api.channels).mockResolvedValue(channels)
  vi.mocked(api.recordings).mockResolvedValue([live])
  vi.mocked(api.recording).mockResolvedValue(liveDetail)
  vi.mocked(api.live).mockResolvedValue([])
  vi.mocked(api.stuck).mockResolvedValue([])
})

afterEach(() => {
  cleanup()
  router?.dispose()
  router = undefined
  vi.useRealTimers()
})

describe("Live sessions", () => {
  it("lists live sessions with badge, elapsed time ticking every second, and filters by status", async () => {
    await open("/live")
    expect(api.recordings).toHaveBeenCalledWith("g1", 100, 0, expect.any(AbortSignal), {
      status: ["RECORDING", "RECONNECTING", "CONNECTING"],
    })
    expect(api.recording).toHaveBeenCalledWith("r1", expect.any(AbortSignal))
    const row = screen.getByRole("row", { name: /voice-a/ })
    expect(within(row).getByText("録音中").getAttribute("data-status")).toBe("RECORDING")
    expect(row.textContent).toContain("0:10")
    expect(row.textContent).toContain("3")
    expect(within(row).getByText("42")).toBeTruthy()
    expect(within(row).getByText("1 件")).toBeTruthy()
    await act(async () => { await vi.advanceTimersByTimeAsync(1000) })
    expect(screen.getByRole("row", { name: /voice-a/ }).textContent).toContain("0:11")
    expect(api.recordings).toHaveBeenCalledTimes(1)
  })

  it("expands a session and shows track progress and recent gaps", async () => {
    vi.mocked(api.recording)
      .mockResolvedValueOnce(liveDetail)
      .mockResolvedValueOnce({ ...liveDetail, tracks: [{ ...liveDetail.tracks[0], lastSeqNo: 130 }] })
    await open("/live")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    await act(async () => {
      screen.getByRole("button", { name: "内訳" }).click()
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getByText(/最終シーケンス 130/)).toBeTruthy()
    expect(screen.getByText("受信中")).toBeTruthy()
    expect(screen.getByText("パケットロス")).toBeTruthy()
    expect(screen.getByRole("row", { name: /voice-a/ }).textContent).toContain("受信 1/1")
  })

  it("marks a session when a track stops receiving", async () => {
    await open("/live")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    const row = screen.getByRole("row", { name: /voice-a/ })
    expect(row.className).toBe("live-row-warning")
    expect(row.textContent).toContain("停止 1/1")
    const alert = screen.getByRole("alert")
    expect(alert.textContent).toContain("1 セッション")
    expect(within(alert).getByRole("link", { name: "voice-a" }).getAttribute("href"))
      .toBe("/recordings/r1?guildId=g1&from=live")
    expect(alert.textContent).toContain("停止中")
    await act(async () => {
      screen.getByRole("button", { name: "内訳" }).click()
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getByText("停止")).toBeTruthy()
  })

  it("shows how long the oldest track has been stopped", async () => {
    vi.mocked(api.recording)
      .mockResolvedValueOnce(liveDetail)
      .mockResolvedValueOnce({ ...liveDetail, tracks: [{ ...liveDetail.tracks[0], lastSeqNo: 130 }] })
      .mockResolvedValue({ ...liveDetail, tracks: [{ ...liveDetail.tracks[0], lastSeqNo: 130 }] })
    await open("/live")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    await act(async () => { await vi.advanceTimersByTimeAsync(5_000) })
    const row = screen.getByRole("row", { name: /voice-a/ })
    expect(row.textContent).toContain("停止 1/1")
    expect(row.textContent).toMatch(/秒前から/)
    expect(screen.getByRole("alert").textContent).toMatch(/秒前から/)
  })

  it("filters the list down to sessions with stopped tracks and keeps the filter in the URL", async () => {
    await open("/live")
    await act(async () => {
      screen.getByRole("button", { name: /受信停止のみ/ }).click()
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(router?.state.location.search).toBe("?guildId=g1&stalled=1")
    expect(screen.getByText("受信が止まっているセッションはありません")).toBeTruthy()
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    const row = screen.getByRole("row", { name: /voice-a/ })
    expect(within(row).getByRole("link", { name: "voice-a" }).getAttribute("href"))
      .toBe("/recordings/r1?guildId=g1&from=live&stalled=1")
    expect(screen.queryByText("受信が止まっているセッションはありません")).toBeNull()
  })

  it("ignores unchanged sequences from an immediate manual refresh", async () => {
    await open("/live")
    await act(async () => {
      screen.getByRole("button", { name: "更新" }).click()
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(api.recording).toHaveBeenCalledTimes(2)
    expect(screen.queryByRole("alert")).toBeNull()
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(screen.getByRole("alert")).toBeTruthy()
  })

  it("surfaces stalls in the tab title and clears them when tracks resume", async () => {
    let call = 0
    vi.mocked(api.recording).mockImplementation(async () => {
      call++
      const lastSeqNo = call === 1 ? 120 : call === 2 ? 130 : call === 3 ? 130 : 140
      return { ...liveDetail, tracks: [{ ...liveDetail.tracks[0], lastSeqNo }] }
    })
    await open("/live")
    expect(document.title).toBe("Live sessions · Vorelis")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(document.title).toBe("Live sessions · Vorelis")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(document.title).toContain("1 停止")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(document.title).toBe("Live sessions · Vorelis")
  })

  it("surfaces stuck post-processing in the tab title, combined with reception stalls", async () => {
    vi.mocked(api.stuck).mockResolvedValue([
      {
        id: "r9", guildId: "g1", guildName: "Guild 1", channelId: "ch-a", channelName: "voice-a",
        status: "PROCESSING", endedAt: "2026-01-01T00:00:00Z",
      },
      {
        id: "r10", guildId: "g1", guildName: "Guild 1", channelId: "ch-a", channelName: "voice-a",
        status: "FINALIZING", endedAt: "2026-01-01T00:00:00Z",
      },
    ])
    await open("/live")
    expect(document.title).toBe("⚠ 2 処理停止 · Live sessions · Vorelis")
    // A reception stall appears alongside, with its own term.
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(document.title).toBe("⚠ 1 停止・2 処理停止 · Live sessions · Vorelis")
  })

  it("marks sessions with no bot holding them as unrecoverable", async () => {
    vi.mocked(api.recordings).mockResolvedValue([{ ...live, orphaned: true }])
    await open("/live")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    const row = screen.getByRole("row", { name: /voice-a/ })
    expect(row.textContent).toContain("保持なし")
    const alert = screen.getByRole("alert")
    expect(alert.textContent).toContain("ボットが保持していない録音が 1 件あります")
    expect(within(alert).getByText(/保持なし/).textContent).toContain("（保持なし）")
  })

  it("points at sessions running in another guild", async () => {
    vi.mocked(api.live).mockResolvedValue([{
      id: "r9", guildId: "g2", guildName: "Guild 2", channelId: "ch-b", channelName: "voice-b",
      status: "RECORDING", startedAt: "2026-01-01T00:00:00Z",
    }])
    await open("/live")
    expect(screen.getByText(/他の Guild で/).textContent).toContain("1 件")
    expect(screen.getByRole("link", { name: "Guild 2 / voice-b" }).getAttribute("href"))
      .toBe("/live?guildId=g2")
  })

  it("polls every 10 seconds, refreshes manually, and stops polling after unmount", async () => {
    await open("/live")
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(api.recordings).toHaveBeenCalledTimes(2)
    await act(async () => { screen.getByRole("button", { name: "更新" }).click(); await vi.advanceTimersByTimeAsync(0) })
    expect(api.recordings).toHaveBeenCalledTimes(3)
    cleanup()
    await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
    expect(api.recordings).toHaveBeenCalledTimes(3)
  })

  it("stops polling when navigating away", async () => {
    await open("/live")
    await act(async () => { await router!.navigate("/transcripts"); await vi.advanceTimersByTimeAsync(0) })
    const calls = vi.mocked(api.recordings).mock.calls.length
    await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
    expect(api.recordings).toHaveBeenCalledTimes(calls)
  })

  it("shows the empty state", async () => {
    vi.mocked(api.recordings).mockResolvedValue([])
    await open("/live")
    expect(screen.getByText("録音中のセッションはありません")).toBeTruthy()
  })

  it("never shows negative elapsed time", () => {
    expect(formatElapsed("2026-01-01T00:00:10Z", Date.parse("2026-01-01T00:00:00Z"))).toBe("0:00")
    expect(formatElapsed("2026-01-01T00:00:00Z", Date.parse("2026-01-01T01:02:03Z"))).toBe("1:02:03")
    expect(formatElapsed(null, 0)).toBe("—")
    expect(formatElapsed("bad", 0)).toBe("—")
  })
})

describe("Transcripts", () => {
  it("lists recordings with transcripts, linking to the detail page", async () => {
    vi.mocked(api.recordings).mockResolvedValue([done])
    await open("/transcripts")
    expect(api.recordings).toHaveBeenCalledWith("g1", 21, 0, expect.any(AbortSignal), { hasTranscript: true })
    const row = screen.getByRole("row", { name: /voice-a/ })
    expect(row.textContent).toContain("1:05")
    expect(within(row).getByRole("link", { name: "録音詳細" }).getAttribute("href"))
      .toBe("/recordings/r2?guildId=g1&from=transcripts")
  })

  it("pages through recordings with transcripts", async () => {
    vi.mocked(api.recordings).mockResolvedValue(
      Array.from({ length: 21 }, (_, index) => ({ ...done, id: `r${index}` })),
    )
    await open("/transcripts")
    await act(async () => {
      screen.getByRole("button", { name: "次へ" }).click()
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(api.recordings).toHaveBeenLastCalledWith("g1", 21, 20, expect.any(AbortSignal), { hasTranscript: true })
    expect(router?.state.location.search).toBe("?guildId=g1&offset=20")
    expect(screen.getByText("ページ 2")).toBeTruthy()
  })

  it("shows the empty state", async () => {
    vi.mocked(api.recordings).mockResolvedValue([])
    await open("/transcripts")
    expect(screen.getByText("文字起こしはまだありません")).toBeTruthy()
  })
})
