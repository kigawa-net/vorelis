import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react"
import { createMemoryRouter, RouterProvider } from "react-router"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { api, ApiError } from "./api"
import type { RecordingDetail, RecordingSummary, Transcript } from "./api"
import { routes } from "./App"
import { visit } from "./navigation"

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: {
    me: vi.fn(),
    channels: vi.fn(),
    recordings: vi.fn(),
    live: vi.fn(),
    stuck: vi.fn(),
    recording: vi.fn(),
    transcript: vi.fn(),
    summary: vi.fn(),
    chat: vi.fn(),
    deleteRecording: vi.fn(),
    requeueRecording: vi.fn(),
    finishRecording: vi.fn(),
    exportContentUrl: (rid: string, eid: string, download = false) =>
      `/api/v1/recordings/${rid}/exports/${eid}/content${download ? "?download=1" : ""}`,
  },
}))
vi.mock("./navigation", async (importOriginal) => ({
  ...await importOriginal<typeof import("./navigation")>(),
  visit: vi.fn(),
}))

const guilds = [
  { id: "guild-one", discordId: "100", name: "第1 Guild" },
  { id: "guild-two", discordId: "200", name: "第2 Guild" },
]
const channel = { id: "channel-1", discordId: "300", name: "音声会議" }
const summary: RecordingSummary = {
  id: "recording-1",
  channelId: channel.id,
  status: "COMPLETED",
  startedAt: "2026-11-27T09:00:00Z",
  endedAt: "2026-11-27T09:03:35Z",
  participantCount: 7,
}
const detail: RecordingDetail = {
  id: summary.id,
  channel,
  status: summary.status,
  startedAt: summary.startedAt,
  endedAt: summary.endedAt,
  participants: [{ id: "participant-1", userId: "400", joinedAt: summary.startedAt!, leftAt: null }],
  tracks: [{ id: "track-1", userId: "400", ssrc: 25, lastSeqNo: 300 }],
  segmentCount: 2,
  exports: [{ id: "export-1", trackId: null, format: "ogg", bytes: 1024, createdAt: summary.endedAt! }],
  gaps: [],
  gapSummary: { count: 0, totalMillis: 0, longestMillis: 0 },
  jobs: [],
}
const contentPath = "/api/v1/recordings/recording-1/exports/export-1/content"
const transcript: Transcript = {
  language: "ja",
  model: "whisper",
  text: "議題を確認します。 Action item を決めます。",
  durationSeconds: 215,
  segments: [
    { startMillis: 0, endMillis: 4600, text: "議題を確認します。" },
    { startMillis: 61000, endMillis: 67000, text: "Action item を決めます。" },
  ],
}
const clipboardDescriptor = Object.getOwnPropertyDescriptor(navigator, "clipboard")
let router: ReturnType<typeof createMemoryRouter> | undefined

function open(path = "/") {
  router = createMemoryRouter(routes, { initialEntries: [path] })
  return render(<RouterProvider router={router} />)
}

beforeEach(() => {
  vi.resetAllMocks()
  vi.mocked(api.live).mockResolvedValue([])
  vi.mocked(api.stuck).mockResolvedValue([])
  vi.mocked(api.me).mockResolvedValue({ userId: "user-1", guilds })
  vi.mocked(api.channels).mockResolvedValue([channel])
  vi.mocked(api.recordings).mockResolvedValue([summary])
  vi.mocked(api.recording).mockResolvedValue(detail)
  vi.mocked(api.transcript).mockResolvedValue(transcript)
  vi.mocked(api.summary).mockResolvedValue({ model: "meeting-model", markdown: "議題を確認した。", createdAt: summary.endedAt! })
  vi.mocked(api.chat).mockResolvedValue([])
  vi.mocked(api.deleteRecording).mockResolvedValue({ status: "accepted" })
  vi.mocked(api.requeueRecording).mockResolvedValue({ status: "accepted", queued: ["MIX_AUDIO"] })
  vi.mocked(api.finishRecording).mockResolvedValue({ status: "accepted" })
})

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  router?.dispose()
  router = undefined
  if (clipboardDescriptor) Object.defineProperty(navigator, "clipboard", clipboardDescriptor)
  else Reflect.deleteProperty(navigator, "clipboard")
})

describe("Recordings", () => {
  it("shows the number of live sessions next to the Live sessions link", async () => {
    vi.mocked(api.live).mockResolvedValue([{
      id: "r1", guildId: "g1", guildName: "Guild 1", channelId: "ch-a", channelName: "voice-a",
      status: "RECORDING", startedAt: "2026-11-27T09:00:00Z",
    }, {
      id: "r2", guildId: "g2", guildName: "Guild 2", channelId: "ch-b", channelName: "voice-b",
      status: "RECORDING", startedAt: "2026-11-27T09:00:00Z",
    }])
    open("/")
    const link = await screen.findByRole("link", { name: /Live sessions/ })
    await waitFor(() => expect(link.textContent).toContain("2"))
    expect(link.getAttribute("aria-label")).toBe("Live sessions（録音中 2 件）")
  })

  it("warns about stalled recordings from any page and links to the filtered list", async () => {
    vi.mocked(api.stuck).mockResolvedValue([
      {
        id: "r9", guildId: "guild-two", guildName: "Guild 2", channelId: "ch-b", channelName: "voice-b",
        status: "PROCESSING", endedAt: "2026-11-27T08:00:00Z",
      },
      {
        id: "r10", guildId: "guild-two", guildName: "Guild 2", channelId: "ch-c", channelName: "voice-c",
        status: "FINALIZING", endedAt: "2026-11-27T07:00:00Z",
      },
      {
        id: "r11", guildId: "guild-one", guildName: "Guild 1", channelId: "ch-a", channelName: "voice-a",
        status: "PROCESSING", endedAt: "2026-11-27T06:00:00Z",
      },
    ])
    open("/transcripts")
    const banner = (await screen.findByText(/処理が止まった録音が/)).closest(".live-banner") as HTMLElement
    expect(banner.getAttribute("role")).toBe("alert")
    expect(within(banner).getByRole("link", { name: "Guild 2（2 件）" }).getAttribute("href"))
      .toBe("/recordings?guildId=guild-two&status=stuck")
    expect(within(banner).getByRole("link", { name: "Guild 1（1 件）" }).getAttribute("href"))
      .toBe("/recordings?guildId=guild-one&status=stuck")
    // Sidebar and tab title also flag the stall.
    const recordingsLink = await screen.findByRole("link", { name: /Recordings/ })
    expect(recordingsLink.getAttribute("aria-label")).toBe("Recordings（処理停止 3 件）")
    await waitFor(() => expect(document.title).toContain("3 処理停止"))
  })

  it("warns about orphaned live sessions from any page and links to the live list", async () => {
    vi.mocked(api.live).mockResolvedValue([
      {
        id: "r1", guildId: "guild-one", guildName: "Guild 1", channelId: "ch-a", channelName: "voice-a",
        status: "RECORDING", startedAt: "2026-11-27T09:00:00Z", orphaned: true,
      },
      {
        id: "r2", guildId: "guild-two", guildName: "Guild 2", channelId: "ch-b", channelName: "voice-b",
        status: "RECORDING", startedAt: "2026-11-27T09:00:00Z", orphaned: true,
      },
      {
        id: "r3", guildId: "guild-two", guildName: "Guild 2", channelId: "ch-c", channelName: "voice-c",
        status: "RECORDING", startedAt: "2026-11-27T09:00:00Z", orphaned: false,
      },
    ])
    open("/transcripts")
    const banner = (await screen.findByText(/保持者のいない録音中セッションが/)).closest(".live-banner") as HTMLElement
    expect(banner.getAttribute("role")).toBe("alert")
    expect(banner.textContent).toContain("2 件")
    expect(within(banner).getByRole("link", { name: "Guild 1（1 件）" }).getAttribute("href"))
      .toBe("/live?guildId=guild-one")
    expect(within(banner).getByRole("link", { name: "Guild 2（1 件）" }).getAttribute("href"))
      .toBe("/live?guildId=guild-two")
    await waitFor(() => expect(document.title).toContain("2 保持なし"))
  })

  it("combines stuck and orphaned counts in the tab title", async () => {
    vi.mocked(api.stuck).mockResolvedValue([{
      id: "r9", guildId: "guild-two", guildName: "Guild 2", channelId: "ch-b", channelName: "voice-b",
      status: "PROCESSING", endedAt: "2026-11-27T08:00:00Z",
    }])
    vi.mocked(api.live).mockResolvedValue([{
      id: "r1", guildId: "guild-one", guildName: "Guild 1", channelId: "ch-a", channelName: "voice-a",
      status: "RECORDING", startedAt: "2026-11-27T09:00:00Z", orphaned: true,
    }])
    open("/")
    await waitFor(() => expect(document.title).toContain("1 処理停止・1 保持なし"))
  })

  it("links guild managers from the stuck and orphaned banners to Grafana", async () => {
    vi.mocked(api.me).mockResolvedValue({ userId: "user-1", guilds, manageGuildIds: [guilds[0].id] })
    vi.mocked(api.stuck).mockResolvedValue([{
      id: "r9", guildId: "guild-two", guildName: "Guild 2", channelId: "ch-b", channelName: "voice-b",
      status: "PROCESSING", endedAt: "2026-11-27T08:00:00Z",
    }])
    vi.mocked(api.live).mockResolvedValue([{
      id: "r1", guildId: "guild-one", guildName: "Guild 1", channelId: "ch-a", channelName: "voice-a",
      status: "RECORDING", startedAt: "2026-11-27T09:00:00Z", orphaned: true,
    }])
    open("/transcripts")
    const stuckBanner = (await screen.findByText(/処理が止まった録音が/)).closest(".live-banner") as HTMLElement
    const orphanBanner = (await screen.findByText(/保持者のいない録音中セッションが/)).closest(".live-banner") as HTMLElement
    for (const banner of [stuckBanner, orphanBanner]) {
      expect(within(banner).getByRole("link", { name: "Dashboard で確認" }).getAttribute("href"))
        .toBe("/grafana/d/vorelis-overview")
    }
  })

  it("hides the Grafana banner links from non-managers", async () => {
    vi.mocked(api.stuck).mockResolvedValue([{
      id: "r9", guildId: "guild-two", guildName: "Guild 2", channelId: "ch-b", channelName: "voice-b",
      status: "PROCESSING", endedAt: "2026-11-27T08:00:00Z",
    }])
    open("/transcripts")
    await screen.findByText(/処理が止まった録音が/)
    expect(screen.queryByRole("link", { name: "Dashboard で確認" })).toBeNull()
  })

  it("keeps navigation working when the stalled overview cannot be loaded", async () => {
    vi.mocked(api.stuck).mockRejectedValue(new ApiError(500, "request_failed", "Server error"))
    open("/")
    expect(await screen.findByRole("heading", { name: "Recordings" })).toBeTruthy()
    expect(screen.queryByText(/処理が止まった録音が/)).toBeNull()
  })

  it("shows elapsed time for a recording in progress", async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date("2026-11-27T09:01:05Z"))
    vi.mocked(api.recordings).mockResolvedValue([{
      ...summary,
      status: "RECORDING",
      endedAt: null,
      startedAt: "2026-11-27T09:00:00Z",
    }])
    open("/")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    const row = screen.getByRole("row", { name: /音声会議/ })
    expect(row.textContent).toContain("1:05")
    await act(async () => { await vi.advanceTimersByTimeAsync(1000) })
    expect(screen.getByRole("row", { name: /音声会議/ }).textContent).toContain("1:06")
  })

  it("renders the list at the root, opens the detail and returns using the breadcrumb", async () => {
    open()
    const row = await screen.findByRole("row", { name: /音声会議/ })
    expect(within(row).getByText("3:35")).toBeTruthy()
    expect(within(row).getByText("完了").getAttribute("data-status")).toBe("COMPLETED")
    expect(within(row).getByText("7")).toBeTruthy()
    expect(within(row).getByText(new Intl.DateTimeFormat(undefined, {
      dateStyle: "medium", timeStyle: "medium",
    }).format(new Date(summary.startedAt!)))).toBeTruthy()
    expect(screen.queryByText("準備中")).toBeNull()
    expect(screen.getByRole("link", { name: "Live sessions" }).getAttribute("href")).toBe("/live")
    expect(screen.getByRole("link", { name: "Transcripts" }).getAttribute("href")).toBe("/transcripts")
    expect(screen.getByRole("link", { name: "Settings" }).getAttribute("href")).toBe("/settings")

    fireEvent.click(within(row).getByRole("link", { name: channel.name }))
    expect(await screen.findByRole("heading", { name: channel.name })).toBeTruthy()
    expect(screen.getByRole("heading", { name: "参加者" })).toBeTruthy()
    expect(screen.getByText("400")).toBeTruthy()
    expect(screen.getByText(/track-1/)).toBeTruthy()
    expect(router?.state.location.pathname).toBe("/recordings/recording-1")

    fireEvent.click(within(screen.getByRole("navigation", { name: "パンくず" })).getByRole("link"))
    expect(await screen.findByRole("heading", { name: "Recordings" })).toBeTruthy()
    expect(router?.state.location.search).toBe("?guildId=guild-one")
  })

  it("pages with the internal guild ID and starts at the first page when the guild changes", async () => {
    vi.mocked(api.recordings).mockResolvedValueOnce(
      Array.from({ length: 21 }, (_, index) => ({ ...summary, id: `recording-${index + 1}` })),
    )
    open("/recordings")
    const next = await screen.findByRole("button", { name: "次へ" })
    expect(screen.getAllByRole("row")).toHaveLength(21)
    expect(api.recordings).toHaveBeenLastCalledWith(guilds[0].id, 21, 0, expect.any(AbortSignal))

    fireEvent.click(next)
    expect(await screen.findByText("ページ 2")).toBeTruthy()
    expect(api.recordings).toHaveBeenLastCalledWith(guilds[0].id, 21, 20, expect.any(AbortSignal))

    fireEvent.change(screen.getByRole("combobox", { name: "Guild" }), { target: { value: guilds[1].id } })
    await waitFor(() => expect(router?.state.location.search).toBe("?guildId=guild-two"))
    expect(api.recordings).toHaveBeenLastCalledWith(guilds[1].id, 21, 0, expect.any(AbortSignal))
  })

  it("updates the document title for the current page", async () => {
    open("/recordings")
    await screen.findByRole("row", { name: /音声会議/ })
    expect(document.title).toBe("Recordings · Vorelis")
  })

  it("keeps the selected guild in the main navigation", async () => {
    open("/recordings?guildId=guild-two")
    await screen.findByRole("row", { name: /音声会議/ })
    expect(screen.getByRole("link", { name: "Live sessions" }).getAttribute("href")).toBe("/live?guildId=guild-two")
    expect(screen.getByRole("link", { name: "Search" }).getAttribute("href")).toBe("/search?guildId=guild-two")
  })

  it("hides the Dashboard link from users without manage permission", async () => {
    open("/recordings")
    await screen.findByRole("row", { name: /音声会議/ })
    expect(screen.queryByRole("link", { name: "Dashboard" })).toBeNull()
  })

  it("links guild managers to the Grafana dashboard", async () => {
    vi.mocked(api.me).mockResolvedValue({ userId: "user-1", guilds, manageGuildIds: [guilds[0].id] })
    open("/recordings")
    const link = await screen.findByRole("link", { name: "Dashboard" })
    expect(link.getAttribute("href")).toBe("/grafana/")
  })

  it("filters recordings by status and keeps the filter in the URL", async () => {
    open("/recordings?guildId=guild-one&status=failed")
    const failed = await screen.findByRole("button", { name: "失敗" })
    expect(failed.getAttribute("aria-pressed")).toBe("true")
    expect(api.recordings).toHaveBeenLastCalledWith(
      guilds[0].id, 21, 0, expect.any(AbortSignal), { status: ["FAILED"] },
    )

    fireEvent.click(screen.getByRole("button", { name: "完了" }))
    await waitFor(() => expect(router?.state.location.search).toBe("?guildId=guild-one&status=completed"))
    expect(api.recordings).toHaveBeenLastCalledWith(
      guilds[0].id, 21, 0, expect.any(AbortSignal), { status: ["COMPLETED"] },
    )
  })

  it("groups finalizing and processing recordings under the processing filter", async () => {
    open("/recordings?guildId=guild-one")
    const processing = await screen.findByRole("button", { name: "処理中" })
    fireEvent.click(processing)
    await waitFor(() => expect(router?.state.location.search).toBe("?guildId=guild-one&status=processing"))
    expect(api.recordings).toHaveBeenLastCalledWith(
      guilds[0].id, 21, 0, expect.any(AbortSignal), { status: ["FINALIZING", "PROCESSING"] },
    )
  })

  it("filters silent recordings and flags them in the list", async () => {
    vi.mocked(api.recordings).mockResolvedValue([{ ...summary, silent: true }])
    open("/recordings?guildId=guild-one")
    const row = await screen.findByRole("row", { name: /音声会議/ })
    expect(within(row).getByText("無音").getAttribute("title")).toContain("セグメント")
    fireEvent.click(screen.getByRole("button", { name: "無音" }))
    await waitFor(() => expect(router?.state.location.search).toBe("?guildId=guild-one&status=silent"))
    expect(api.recordings).toHaveBeenLastCalledWith(
      guilds[0].id, 21, 0, expect.any(AbortSignal), { status: undefined, stuck: undefined, silent: true },
    )
  })

  it("refetches the list while a recording is still processing", async () => {
    vi.useFakeTimers()
    vi.mocked(api.recordings).mockResolvedValue([{ ...summary, status: "PROCESSING", endedAt: null }])
    open("/recordings")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    const row = screen.getByRole("row", { name: /音声会議/ })
    expect(within(row).getByText("処理中").getAttribute("data-status")).toBe("PROCESSING")
    const calls = vi.mocked(api.recordings).mock.calls.length
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(vi.mocked(api.recordings).mock.calls.length).toBeGreaterThan(calls)
  })

  it("shows Japanese status labels and falls back to the raw status for unknown values", async () => {
    vi.mocked(api.recordings).mockResolvedValue([{ ...summary, status: "SOME_NEW_STATE" }])
    open("/recordings")
    const row = await screen.findByRole("row", { name: /音声会議/ })
    expect(within(row).getByText("SOME_NEW_STATE").getAttribute("data-status")).toBe("SOME_NEW_STATE")
  })

  it("filters to recordings whose processing stopped and marks them in the list", async () => {
    vi.mocked(api.recordings).mockResolvedValue([
      { ...summary, id: "stuck-1", status: "PROCESSING", endedAt: "2026-11-27T08:00:00Z", stuck: true },
    ])
    open("/recordings?guildId=guild-one&status=stuck")
    const chip = await screen.findByRole("button", { name: "処理が止まった" })
    expect(chip.getAttribute("aria-pressed")).toBe("true")
    expect(api.recordings).toHaveBeenLastCalledWith(
      guilds[0].id, 21, 0, expect.any(AbortSignal), { status: undefined, stuck: true },
    )
    const row = screen.getByRole("row", { name: /音声会議/ })
    expect(row.className).toBe("live-row-warning")
    expect(within(row).getByText("停滞").getAttribute("title"))
      .toBe("後処理のジョブが尽きています")
    expect(within(row).getByText("処理中").getAttribute("data-status")).toBe("PROCESSING")
  })

  it("filters to recordings with permanently failed jobs and marks them in the list", async () => {
    vi.mocked(api.recordings).mockResolvedValue([
      { ...summary, id: "incomplete-1", failedJobs: true },
    ])
    open("/recordings?guildId=guild-one&status=failedJobs")
    const chip = await screen.findByRole("button", { name: "工程失敗" })
    expect(chip.getAttribute("aria-pressed")).toBe("true")
    expect(api.recordings).toHaveBeenLastCalledWith(
      guilds[0].id, 21, 0, expect.any(AbortSignal), { status: undefined, stuck: undefined, failedJobs: true },
    )
    const row = screen.getByRole("row", { name: /音声会議/ })
    expect(row.className).toBe("live-row-warning")
    expect(within(row).getByText("工程失敗").getAttribute("title"))
      .toBe("恒久失敗した工程があります")
  })

  it("offers to clear the status filter when no recording matches", async () => {
    vi.mocked(api.recordings).mockResolvedValueOnce([])
    open("/recordings?guildId=guild-one&status=failed")
    expect(await screen.findByText("条件に一致する録音はありません。")).toBeTruthy()
    fireEvent.click(screen.getByRole("button", { name: "すべて表示" }))
    await waitFor(() => expect(router?.state.location.search).toBe("?guildId=guild-one"))
  })

  it("announces loading and the empty recording state", async () => {
    let finishLoading!: (recordings: RecordingSummary[]) => void
    vi.mocked(api.recordings).mockImplementation(() => new Promise((resolve) => { finishLoading = resolve }))
    open("/recordings")
    expect(screen.getByText("読み込み中…").getAttribute("aria-live")).toBe("polite")
    await waitFor(() => expect(api.recordings).toHaveBeenCalled())
    finishLoading([])
    expect(await screen.findByText("録音はありません。")).toBeTruthy()
  })

  it("announces when there are no authorized guilds without requesting recordings", async () => {
    vi.mocked(api.me).mockResolvedValue({ userId: "user-1", guilds: [] })
    open("/recordings")
    expect(await screen.findByText("閲覧できる Guild がありません。")).toBeTruthy()
    expect(api.recordings).not.toHaveBeenCalled()
  })

  it("announces a non-authentication error in the list", async () => {
    vi.mocked(api.recordings).mockRejectedValue(new ApiError(403, "forbidden", "Access denied"))
    open("/recordings")
    expect((await screen.findByRole("alert")).textContent).toContain("権限がありません")
  })

  it("redirects an expired list session to login and preserves the original path and query", async () => {
    vi.mocked(api.me).mockRejectedValue(new ApiError(401, "unauthorized", "A valid session is required"))
    const path = "/recordings?guildId=guild-two&offset=20"
    open(path)
    fireEvent.click(await screen.findByRole("button", { name: "Discord でログイン" }))
    expect(router?.state.location.pathname).toBe("/login")
    expect(new URLSearchParams(router?.state.location.search).get("returnTo")).toBe(path)
    const destination = new URL(vi.mocked(visit).mock.calls[0][0], "http://localhost")
    expect(destination.pathname).toBe("/api/v1/auth/discord/login")
    expect(destination.searchParams.get("redirect")).toBe(path)
  })
})

describe("Recording detail", () => {
  it("renders transcript metadata and time ranges, and filters segments by substring", async () => {
    open("/recordings/recording-1")
    expect(await screen.findByText("ja")).toBeTruthy()
    expect(screen.getByText("whisper")).toBeTruthy()
    expect(screen.getByText("215 秒")).toBeTruthy()
    const segments = within(screen.getByRole("region", { name: "文字起こしのセグメント" }))
    expect(segments.getByText("00:00 – 00:04").closest("li")?.textContent).toContain("議題を確認します。")
    expect(segments.getByText("01:01 – 01:07").closest("li")?.textContent).toContain("Action item")

    const search = screen.getByRole("searchbox", { name: "セグメントを検索" })
    fireEvent.change(search, { target: { value: "TION IT" } })
    expect(segments.getAllByRole("listitem")).toHaveLength(1)
    expect(segments.getByText("Action item を決めます。")).toBeTruthy()
    fireEvent.change(search, { target: { value: "該当なし" } })
    expect(screen.getByText("一致するセグメントはありません。").getAttribute("role")).toBe("status")
  })

  it("warns when a completed recording stored no audio", async () => {
    vi.mocked(api.recording).mockResolvedValue({ ...detail, silent: true })
    open("/recordings/recording-1")
    const banner = (await screen.findByText("音声が残っていません")).closest(".live-banner") as HTMLElement
    expect(banner.getAttribute("role")).toBe("alert")
    expect(banner.textContent).toContain("セグメントが1件も保存されませんでした")
  })

  it("shows a live banner for an in-progress recording", async () => {
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "RECORDING",
      endedAt: null,
    })
    open("/recordings/recording-1")
    const banner = (await screen.findByText(/最終更新/)).closest(".live-banner") as HTMLElement
    expect(within(banner).getByText("録音中")).toBeTruthy()
  })

  it("keeps polling a recording in processing and explains the wait", async () => {
    vi.useFakeTimers()
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: null,
    })
    open("/recordings/recording-1")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    const banner = screen.getByText(/完了すると自動で表示されます/).closest(".live-banner") as HTMLElement
    expect(within(banner).getByText("処理中")).toBeTruthy()
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(api.recording).toHaveBeenCalledTimes(2)
  })

  it("shows per-track reception state and warns when a live track stops", async () => {
    vi.useFakeTimers()
    vi.mocked(api.recording).mockImplementation(async () => ({
      ...detail,
      status: "RECORDING",
      endedAt: null,
    }))
    open("/recordings/recording-1")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    const banner = screen.getByText(/最終更新/).closest(".live-banner") as HTMLElement
    expect(within(banner).getByText("録音中")).toBeTruthy()
    expect(screen.getByText("録音中", { selector: ".badge" }).getAttribute("data-status")).toBe("RECORDING")
    expect(screen.getByText("計測中")).toBeTruthy()
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
    expect(api.recording).toHaveBeenCalledTimes(2)
    expect(screen.getByText("停止")).toBeTruthy()
    expect(screen.getByRole("alert").textContent).toContain("1 トラック")
  })

  it("requests deletion after confirmation and returns to the list", async () => {
    open("/recordings/recording-1?guildId=guild-one")
    fireEvent.click(await screen.findByRole("button", { name: "この録音を削除…" }))
    const confirm = screen.getByRole("alert")
    expect(confirm.textContent).toContain("取り消せません")
    fireEvent.click(screen.getByRole("button", { name: "削除する" }))
    await waitFor(() => expect(api.deleteRecording).toHaveBeenCalledWith("recording-1"))
    await waitFor(() => expect(router?.state.location.pathname).toBe("/recordings"))
    expect(router?.state.location.search).toBe("?guildId=guild-one")
  })

  it("cancels a deletion without calling the API", async () => {
    open("/recordings/recording-1")
    fireEvent.click(await screen.findByRole("button", { name: "この録音を削除…" }))
    fireEvent.click(screen.getByRole("button", { name: "やめる" }))
    expect(screen.queryByRole("button", { name: "削除する" })).toBeNull()
    expect(api.deleteRecording).not.toHaveBeenCalled()
  })

  it("explains why a recording still in progress cannot be deleted", async () => {
    vi.mocked(api.recording).mockResolvedValue({ ...detail, status: "PROCESSING", endedAt: null })
    open("/recordings/recording-1")
    const section = await screen.findByRole("region", { name: "録音の削除" })
    expect(section.textContent).toContain("録音中・処理中のため削除できません")
    expect(screen.queryByRole("button", { name: "この録音を削除…" })).toBeNull()
  })

  it("reports a conflicting delete without leaving the page", async () => {
    vi.mocked(api.deleteRecording).mockRejectedValue(new ApiError(409, "recording_in_progress", "Recording is still in progress"))
    open("/recordings/recording-1")
    fireEvent.click(await screen.findByRole("button", { name: "この録音を削除…" }))
    fireEvent.click(screen.getByRole("button", { name: "削除する" }))
    await waitFor(() => expect(screen.getAllByRole("alert").at(-1)?.textContent)
      .toContain("録音中・処理中のため削除できません"))
    expect(router?.state.location.pathname).toBe("/recordings/recording-1")
  })

  it("shows post-processing stages and calls out a failed stage", async () => {
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: null,
      jobs: [
        { type: "FINALIZE_RECORDING", status: "COMPLETED", attempts: 1, maxAttempts: 5, runAt: summary.endedAt!, failed: false },
        { type: "MIX_AUDIO", status: "RUNNING", attempts: 1, maxAttempts: 5, runAt: summary.endedAt!, failed: false },
        { type: "GENERATE_SUMMARY", status: "FAILED", attempts: 5, maxAttempts: 5, runAt: summary.endedAt!, failed: true },
      ],
    })
    open("/recordings/recording-1")
    const pipeline = await screen.findByRole("region", { name: "処理の進行状況" })
    expect(within(pipeline).getByText("録音の確定")).toBeTruthy()
    expect(within(pipeline).getByText("完了")).toBeTruthy()
    expect(within(pipeline).getByText("実行中")).toBeTruthy()
    expect(within(pipeline).getByText("失敗（5/5 回）")).toBeTruthy()
    expect(within(pipeline).getByRole("alert").textContent).toContain("失敗した工程があります")
  })

  it("shows a retry wait for a pending job and counts it down every second", async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date("2026-11-27T09:04:00Z"))
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: null,
      jobs: [{
        type: "MIX_AUDIO", status: "PENDING", attempts: 2, maxAttempts: 5,
        runAt: "2026-11-27T09:04:08Z", failed: false,
      }],
    })
    open("/recordings/recording-1")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    const pipeline = screen.getByRole("region", { name: "処理の進行状況" })
    expect(within(pipeline).getByText("再試行待ち（2/5 回・8 秒後）")).toBeTruthy()
    await act(async () => { await vi.advanceTimersByTimeAsync(3000) })
    expect(within(pipeline).getByText("再試行待ち（2/5 回・5 秒後）")).toBeTruthy()
  })

  it("warns when processing has finished its jobs but the session stays in processing", async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date("2026-11-27T10:00:00Z"))
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: "2026-11-27T09:03:35Z",
      jobs: [{ type: "MIX_AUDIO", status: "COMPLETED", attempts: 1, maxAttempts: 5, runAt: "2026-11-27T09:03:35Z", failed: false }],
    })
    open("/recordings/recording-1")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    const alert = screen.getByRole("alert")
    expect(alert.textContent).toContain("処理が止まっています")
    expect(alert.textContent).toContain("56 分経過")
  })

  it("does not warn while a job is still running or about to retry", async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date("2026-11-27T10:00:00Z"))
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: "2026-11-27T09:03:35Z",
      jobs: [{ type: "MIX_AUDIO", status: "PENDING", attempts: 2, maxAttempts: 5, runAt: "2026-11-27T11:00:00Z", failed: false }],
    })
    open("/recordings/recording-1")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    expect(screen.queryByText("処理が止まっています")).toBeNull()
  })

  it("does not warn before the 15 minute threshold or for a failed job", async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date("2026-11-27T09:10:00Z"))
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: "2026-11-27T09:03:35Z",
      jobs: [{ type: "MIX_AUDIO", status: "COMPLETED", attempts: 1, maxAttempts: 5, runAt: "2026-11-27T09:03:35Z", failed: false }],
    })
    open("/recordings/recording-1")
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    expect(screen.queryByText("処理が止まっています")).toBeNull()

    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: "2026-11-27T08:00:00Z",
      jobs: [{ type: "MIX_AUDIO", status: "FAILED", attempts: 5, maxAttempts: 5, runAt: "2026-11-27T08:00:00Z", failed: true }],
    })
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    expect(screen.queryByText("処理が止まっています")).toBeNull()
  })

  it("shows one row per stage even when a job type ran twice", async () => {
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      jobs: [
        { type: "TRANSCRIBE_AUDIO", status: "COMPLETED", attempts: 1, maxAttempts: 5, runAt: summary.endedAt!, failed: false },
        { type: "TRANSCRIBE_AUDIO", status: "PENDING", attempts: 3, maxAttempts: 5, runAt: summary.endedAt!, failed: false },
      ],
    })
    open("/recordings/recording-1")
    const pipeline = await screen.findByRole("region", { name: "処理の進行状況" })
    expect(within(pipeline).getAllByText("文字起こし")).toHaveLength(1)
    expect(within(pipeline).getByText(/再試行待ち（3\/5 回/)).toBeTruthy()
  })

  it("offers to requeue a failed stage and reports what was queued", async () => {
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: null,
      jobs: [{ type: "MIX_AUDIO", status: "FAILED", attempts: 5, maxAttempts: 5, runAt: summary.endedAt!, failed: true }],
    })
    open("/recordings/recording-1")
    const bar = await screen.findByRole("group", { name: "処理の再投入" })
    const button = within(bar).getByRole("button", { name: "処理を再投入" })
    fireEvent.click(button)
    await waitFor(() => expect(api.requeueRecording).toHaveBeenCalledWith("recording-1"))
    expect((await within(bar).findByRole("status")).textContent).toBe("再投入しました（音声のミックス）")
    expect(button.hasAttribute("disabled")).toBe(false)
  })

  it("reports a conflict instead of requeueing when there is nothing to do", async () => {
    vi.mocked(api.requeueRecording).mockRejectedValue(new ApiError(409, "nothing_to_requeue", "Nothing to requeue"))
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: null,
      jobs: [{ type: "MIX_AUDIO", status: "FAILED", attempts: 5, maxAttempts: 5, runAt: summary.endedAt!, failed: true }],
    })
    open("/recordings/recording-1")
    fireEvent.click(await screen.findByRole("button", { name: "処理を再投入" }))
    const bar = await screen.findByRole("group", { name: "処理の再投入" })
    await waitFor(() => expect(within(bar).getByRole("status").textContent)
      .toContain("再投入できるジョブがありません"))
    expect(router?.state.location.pathname).toBe("/recordings/recording-1")
  })

  it("does not offer a requeue while a job is still running", async () => {
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "PROCESSING",
      endedAt: null,
      jobs: [{ type: "MIX_AUDIO", status: "RUNNING", attempts: 1, maxAttempts: 5, runAt: summary.endedAt!, failed: false }],
    })
    open("/recordings/recording-1")
    await screen.findByRole("region", { name: "処理の進行状況" })
    expect(screen.queryByRole("group", { name: "処理の再投入" })).toBeNull()
  })

  it("does not offer a requeue for a failed session even when its jobs failed", async () => {
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      status: "FAILED",
      endedAt: summary.endedAt,
      jobs: [{ type: "MIX_AUDIO", status: "FAILED", attempts: 5, maxAttempts: 5, runAt: summary.endedAt!, failed: true }],
    })
    open("/recordings/recording-1")
    await screen.findByRole("heading", { name: channel.name })
    // The API answers 409 nothing_to_requeue for FAILED, so the button must not appear.
    expect(screen.queryByRole("group", { name: "処理の再投入" })).toBeNull()
  })

  it("omits the pipeline section when the server sends no jobs", async () => {
    open("/recordings/recording-1")
    await screen.findByRole("heading", { name: channel.name })
    expect(screen.queryByRole("region", { name: "処理の進行状況" })).toBeNull()
  })

  it("links back to the source list from the breadcrumb", async () => {
    open("/recordings/recording-1?guildId=guild-one&from=transcripts&offset=20")
    const nav = await screen.findByRole("navigation", { name: "パンくず" })
    expect(within(nav).getByRole("link", { name: "Transcripts" }).getAttribute("href"))
      .toBe("/transcripts?guildId=guild-one&offset=20")
  })

  it("shows the participant display name and keeps the user ID", async () => {
    vi.mocked(api.recording).mockResolvedValue({
      ...detail,
      tracks: [{ ...detail.tracks[0], displayName: "kigawa" }],
    })
    open("/recordings/recording-1")
    const heading = await screen.findByRole("heading", { name: "参加者" })
    const participants = within(heading.closest("section") as HTMLElement)
    expect(participants.getByText("kigawa")).toBeTruthy()
    expect(participants.getByText(/ID 400/)).toBeTruthy()
  })

  it("labels per-speaker segments by the last four digits of the user ID and leaves others unlabelled", async () => {
    vi.mocked(api.transcript).mockResolvedValue({
      ...transcript,
      segments: [
        { startMillis: 0, endMillis: 4600, text: "議題を確認します。", userId: "1234567890123456" },
        { startMillis: 61000, endMillis: 67000, text: "Action item を決めます。", userId: null },
      ],
    })
    open("/recordings/recording-1")
    const segments = within(await screen.findByRole("region", { name: "文字起こしのセグメント" }))
    expect(segments.getByText("ユーザー 3456").closest("li")?.textContent).toContain("議題を確認します。")
    expect(segments.getAllByText(/^ユーザー /)).toHaveLength(1)
  })

  it("shows the missing state for both document endpoints on 404", async () => {
    const missing = new ApiError(404, "not_found", "Resource not found")
    vi.mocked(api.transcript).mockRejectedValue(missing)
    vi.mocked(api.summary).mockRejectedValue(missing)
    vi.mocked(api.chat).mockResolvedValue([])
    open("/recordings/recording-1")
    expect(await screen.findByText("文字起こしはまだありません。")).toBeTruthy()
    expect(await screen.findByText("議事録はまだありません。")).toBeTruthy()
    expect(await screen.findByText("投稿はありません。")).toBeTruthy()
    expect(screen.queryByRole("button", { name: "再試行" })).toBeNull()
  })

  it("announces loading and retries just the failed document", async () => {
    let rejectTranscript!: (error: Error) => void
    vi.mocked(api.transcript).mockImplementationOnce(() => new Promise((_, reject) => { rejectTranscript = reject }))
    open("/recordings/recording-1")
    expect((await screen.findByText("文字起こしを読み込み中…")).getAttribute("role")).toBe("status")
    expect(await screen.findByText("議題を確認した。")).toBeTruthy()
    rejectTranscript(new ApiError(500, "request_failed", "Server error"))
    expect((await screen.findByRole("alert")).textContent).toBe("文字起こしを読み込めませんでした。")
    fireEvent.click(screen.getByRole("button", { name: "再試行" }))
    expect(await screen.findByText("議題を確認します。")).toBeTruthy()
    expect(api.transcript).toHaveBeenCalledTimes(2)
    expect(api.summary).toHaveBeenCalledTimes(1)
  })

  it("renders supported Markdown and keeps script tags and event attributes as text", async () => {
    const script = '<script>alert("xss")</script>'
    const html = '<button onclick="alert(1)">危険</button>'
    const markdown = ["# 決定事項", "", "- **担当者** と *期限*", "", script, html,
      "", "```html", '<img src=x onerror="alert(1)">', "```"].join("\n")
    vi.mocked(api.summary).mockResolvedValue({ model: null, markdown, createdAt: summary.endedAt! })
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText } })
    open("/recordings/recording-1")
    const minutes = await screen.findByRole("region", { name: "議事録本文" })
    expect(within(minutes).getByRole("heading", { name: "決定事項" })).toBeTruthy()
    expect(minutes.querySelector("li strong")?.textContent).toBe("担当者")
    expect(minutes.querySelector("li em")?.textContent).toBe("期限")
    expect(minutes.textContent).toContain(script)
    expect(minutes.textContent).toContain(html)
    expect(minutes.querySelector("pre code")?.textContent).toBe('<img src=x onerror="alert(1)">')
    expect(minutes.querySelector("script, button, img, [onclick], [onerror]")).toBeNull()

    fireEvent.click(screen.getByRole("button", { name: "Markdown をコピー" }))
    expect(await screen.findByText("コピーしました。")).toBeTruthy()
    expect(writeText).toHaveBeenCalledWith(markdown)
  })

  it("announces clipboard failure and sends the full transcript even after filtering", async () => {
    const writeText = vi.fn().mockRejectedValue(new Error("Clipboard denied"))
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText } })
    open("/recordings/recording-1")
    const search = await screen.findByRole("searchbox", { name: "セグメントを検索" })
    fireEvent.change(search, { target: { value: "Action" } })
    const copyButtons = screen.getAllByRole("button", { name: "全文をコピー" })
    fireEvent.click(copyButtons[0])
    expect((await screen.findByRole("alert")).textContent).toBe("コピーできませんでした。")
    expect(writeText).toHaveBeenCalledWith(transcript.text)
  })

  it("renders text chat posted during the recording", async () => {
    vi.mocked(api.chat).mockResolvedValue([
      { id: "chat-1", messageId: "9001", userId: "400", displayName: "たなか", offsetMillis: 61_000, text: "資料を貼ります", createdAt: summary.endedAt! },
      { id: "chat-2", messageId: "9002", userId: "401", displayName: null, offsetMillis: 62_000, text: "確認しました", createdAt: summary.endedAt! },
    ])
    open("/recordings/recording-1")
    const region = await screen.findByRole("region", { name: "テキストチャットの投稿" })
    expect(within(region).getByText("たなか")).toBeTruthy()
    expect(within(region).getByText("資料を貼ります")).toBeTruthy()
    expect(within(region).getByText("ユーザー 401")).toBeTruthy()
  })

  it("navigates to the API content URL for download", async () => {
    open("/recordings/recording-1")
    fireEvent.click(await screen.findByRole("button", { name: "ダウンロード" }))
    await waitFor(() => expect(visit).toHaveBeenCalledWith(contentPath + "?download=1"))
  })

  it("sets the audio source to the API content URL only after an explicit request", async () => {
    const { container } = open("/recordings/recording-1")
    const button = await screen.findByRole("button", { name: "再生を準備" })
    expect(container.querySelector("audio")).toBeNull()
    fireEvent.click(button)
    await waitFor(() => expect(container.querySelector("audio")?.getAttribute("src")).toBe(contentPath))
    expect(container.querySelector("audio")?.preload).toBe("none")
    expect(visit).not.toHaveBeenCalled()
  })

  it("reports a missing or inaccessible recording", async () => {
    vi.mocked(api.recording).mockRejectedValue(new ApiError(404, "not_found", "Resource not found"))
    open("/recordings/missing")
    expect((await screen.findByRole("alert")).textContent).toContain("見つかりません")
  })

  it("offers to start post-processing for an orphaned live session", async () => {
    vi.mocked(api.recording).mockResolvedValue({ ...detail, status: "RECORDING", orphaned: true })
    open("/recordings/recording-1")
    const banner = await screen.findByText("保持者がいません")
    expect(banner.closest(".live-banner")?.getAttribute("role")).toBe("alert")
    const bar = await screen.findByRole("group", { name: "後処理の開始" })
    const button = within(bar).getByRole("button", { name: "後処理を開始" })
    fireEvent.click(button)
    await waitFor(() => expect(api.finishRecording).toHaveBeenCalledWith("recording-1"))
    expect((await within(bar).findByRole("status")).textContent).toContain("後処理を開始しました")
    expect(button.hasAttribute("disabled")).toBe(false)
  })

  it("reports a conflict when the orphaned session already moved on", async () => {
    vi.mocked(api.finishRecording).mockRejectedValue(new ApiError(409, "not_orphaned", "No longer orphaned"))
    vi.mocked(api.recording).mockResolvedValue({ ...detail, status: "RECORDING", orphaned: true })
    open("/recordings/recording-1")
    fireEvent.click(await screen.findByRole("button", { name: "後処理を開始" }))
    const bar = await screen.findByRole("group", { name: "後処理の開始" })
    await waitFor(() => expect(within(bar).getByRole("status").textContent)
      .toContain("ボットが復帰したか"))
  })

  it("does not offer post-processing while a lease holder exists", async () => {
    vi.mocked(api.recording).mockResolvedValue({ ...detail, status: "RECORDING", orphaned: false })
    open("/recordings/recording-1")
    await screen.findByRole("heading", { name: channel.name })
    expect(screen.queryByRole("group", { name: "後処理の開始" })).toBeNull()
    expect(screen.queryByText("保持者がいません")).toBeNull()
  })
})
