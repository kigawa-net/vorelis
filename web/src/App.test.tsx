import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react"
import { createMemoryRouter, RouterProvider } from "react-router"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { api, ApiError } from "./api"
import type { RecordingDetail, RecordingSummary } from "./api"
import { routes } from "./App"
import { visit } from "./navigation"

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: {
    me: vi.fn(),
    channels: vi.fn(),
    recordings: vi.fn(),
    recording: vi.fn(),
    exportUrl: vi.fn(),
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
}
const signed = { url: "https://storage.example.test/export.ogg?signature=example", expiresInSeconds: 300 }
let router: ReturnType<typeof createMemoryRouter> | undefined

function open(path = "/") {
  router = createMemoryRouter(routes, { initialEntries: [path] })
  return render(<RouterProvider router={router} />)
}

beforeEach(() => {
  vi.resetAllMocks()
  vi.mocked(api.me).mockResolvedValue({ userId: "user-1", guilds })
  vi.mocked(api.channels).mockResolvedValue([channel])
  vi.mocked(api.recordings).mockResolvedValue([summary])
  vi.mocked(api.recording).mockResolvedValue(detail)
  vi.mocked(api.exportUrl).mockResolvedValue(signed)
})

afterEach(() => {
  cleanup()
  router?.dispose()
  router = undefined
})

describe("Recordings", () => {
  it("renders the list at the root, opens the detail and returns using the breadcrumb", async () => {
    open()
    const row = await screen.findByRole("row", { name: /音声会議/ })
    expect(within(row).getByText("3:35")).toBeTruthy()
    expect(within(row).getByText("COMPLETED")).toBeTruthy()
    expect(within(row).getByText("7")).toBeTruthy()
    expect(within(row).getByText(new Intl.DateTimeFormat(undefined, {
      dateStyle: "medium", timeStyle: "medium",
    }).format(new Date(summary.startedAt!)))).toBeTruthy()
    expect(screen.getAllByText("準備中")).toHaveLength(4)
    expect(screen.queryByRole("link", { name: /Live sessions|Channels|Transcripts|Settings/ })).toBeNull()

    fireEvent.click(within(row).getByRole("link", { name: channel.name }))
    expect(await screen.findByRole("heading", { name: channel.name })).toBeTruthy()
    expect(screen.getByRole("heading", { name: "参加者" })).toBeTruthy()
    expect(screen.getByText("400")).toBeTruthy()
    expect(screen.getByText("track-1")).toBeTruthy()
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
  it("requests a signed attachment URL before navigating to it", async () => {
    open("/recordings/recording-1")
    const button = await screen.findByRole("button", { name: "ダウンロード" })
    expect(api.exportUrl).not.toHaveBeenCalled()
    fireEvent.click(button)
    await waitFor(() => expect(visit).toHaveBeenCalledWith(signed.url))
    expect(api.exportUrl).toHaveBeenCalledWith("recording-1", "export-1", "attachment", expect.any(AbortSignal))
  })

  it("sets the audio source only after an explicit request and disables preload", async () => {
    const { container } = open("/recordings/recording-1")
    const button = await screen.findByRole("button", { name: "再生を準備" })
    expect(container.querySelector("audio")).toBeNull()
    fireEvent.click(button)
    await waitFor(() => expect(container.querySelector("audio")?.getAttribute("src")).toBe(signed.url))
    expect(container.querySelector("audio")?.preload).toBe("none")
    expect(api.exportUrl).toHaveBeenCalledWith("recording-1", "export-1", "inline", expect.any(AbortSignal))
    expect(visit).not.toHaveBeenCalled()
  })

  it("announces a download failure without leaving the detail", async () => {
    vi.mocked(api.exportUrl).mockRejectedValue(new ApiError(404, "not_found", "Resource not found"))
    open("/recordings/recording-1")
    fireEvent.click(await screen.findByRole("button", { name: "ダウンロード" }))
    expect((await screen.findByRole("alert")).textContent).toContain("URL を取得できませんでした")
    expect(visit).not.toHaveBeenCalled()
  })

  it("redirects to login when the session expires during a download", async () => {
    vi.mocked(api.exportUrl).mockRejectedValue(new ApiError(401, "unauthorized", "A valid session is required"))
    const path = "/recordings/recording-1?guildId=guild-one"
    open(path)
    fireEvent.click(await screen.findByRole("button", { name: "ダウンロード" }))
    expect(await screen.findByRole("button", { name: "Discord でログイン" })).toBeTruthy()
    expect(new URLSearchParams(router?.state.location.search).get("returnTo")).toBe(path)
    expect(visit).not.toHaveBeenCalled()
  })

  it("reports a missing or inaccessible recording", async () => {
    vi.mocked(api.recording).mockRejectedValue(new ApiError(404, "not_found", "Resource not found"))
    open("/recordings/missing")
    expect((await screen.findByRole("alert")).textContent).toContain("見つかりません")
  })
})
