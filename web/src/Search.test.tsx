import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react"
import { createMemoryRouter, RouterProvider } from "react-router"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { api, ApiError } from "./api"
import type { SearchResponse, SummarySearchResponse } from "./api"
import { routes } from "./App"

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: { me: vi.fn(), channels: vi.fn(), recordings: vi.fn(),
    live: vi.fn(),
    stuck: vi.fn(), search: vi.fn(), searchSummaries: vi.fn() },
}))

const guilds = [
  { id: "guild-one", discordId: "100", name: "第1 Guild" },
  { id: "guild-two", discordId: "200", name: "第2 Guild" },
]
const channel = { id: "channel-1", discordId: "300", name: "音声会議" }
const summary = {
  id: "recording-1",
  channelId: channel.id,
  status: "COMPLETED",
  startedAt: "2026-11-27T09:00:00Z",
  endedAt: "2026-11-27T09:03:35Z",
  participantCount: 7,
}
const response: SearchResponse = {
  query: "議題",
  results: [
    { recordingId: "recording-1", transcriptId: "transcript-1", segmentId: "segment-1", startMillis: 0, endMillis: 4600, text: "議題を確認します。", userId: "400" },
    { recordingId: "recording-1", transcriptId: "transcript-1", segmentId: "segment-2", startMillis: 61000, endMillis: 67000, text: "次の議題は予算です。", userId: null },
  ],
}
const summaryResponse: SummarySearchResponse = {
  query: "議題",
  results: [
    { recordingId: "recording-1", transcriptId: "transcript-1", summaryId: "summary-1", excerpt: "決定事項: 議題の日程を確定する", model: "mock-llm", createdAt: "2026-11-27T09:05:00Z" },
  ],
}
let router: ReturnType<typeof createMemoryRouter> | undefined

function open(path: string) {
  router = createMemoryRouter(routes, { initialEntries: [path] })
  return render(<RouterProvider router={router} />)
}

function searchPath(q: string, guildId = "guild-one") {
  return `/search?${new URLSearchParams({ guildId, q })}`
}

beforeEach(() => {
  vi.resetAllMocks()
  vi.mocked(api.live).mockResolvedValue([])
  vi.mocked(api.stuck).mockResolvedValue([])
  vi.mocked(api.me).mockResolvedValue({ userId: "user-1", guilds })
  vi.mocked(api.channels).mockResolvedValue([channel])
  vi.mocked(api.recordings).mockResolvedValue([summary])
  vi.mocked(api.search).mockResolvedValue(response)
  vi.mocked(api.searchSummaries).mockResolvedValue(summaryResponse)
})

afterEach(() => {
  cleanup()
  router?.dispose()
  router = undefined
})

describe("Search", () => {
  it("renders results with mm:ss times, highlighted excerpts and a recording detail link", async () => {
    open(searchPath("議題"))
    const first = await screen.findByRole("row", { name: /議題を確認/ })
    expect(within(first).getByText("00:00")).toBeTruthy()
    expect(within(first).getByText("議題", { selector: "mark" })).toBeTruthy()
    expect(within(first).getByText("400")).toBeTruthy()
    expect(within(first).getByRole("link", { name: "録音詳細" }).getAttribute("href"))
      .toBe("/recordings/recording-1?guildId=guild-one")

    const second = screen.getByRole("row", { name: /次の議題は予算/ })
    expect(within(second).getByText("01:01")).toBeTruthy()
    expect(within(second).getByText("—")).toBeTruthy()
    expect(screen.getAllByRole("link", { name: "録音詳細" })).toHaveLength(2)
    expect(screen.getByText("2 件")).toBeTruthy()
    expect(api.search).toHaveBeenCalledWith("guild-one", "議題", 50, 0, expect.any(AbortSignal))
  })

  it("renders HTML-like text as plain text and highlights the term without an img element", async () => {
    vi.mocked(api.search).mockResolvedValueOnce({
      query: "img",
      results: [{ ...response.results[0], text: "<img src=x onerror=alert(1)>" }],
    })
    const { container } = open(searchPath("img"))
    const row = await screen.findByRole("row", { name: /onerror/ })
    expect(container.querySelector("img")).toBeNull()
    expect(container.querySelector("[onerror]")).toBeNull()
    expect(row.querySelector(".search-excerpt")?.textContent).toBe("<img src=x onerror=alert(1)>")
    expect(within(row).getByText("img", { selector: "mark" })).toBeTruthy()
  })

  it("treats an unbalanced parenthesis in the query literally", async () => {
    vi.mocked(api.search).mockResolvedValueOnce({
      query: "(",
      results: [{ ...response.results[0], text: "f(x) = (1)" }],
    })
    const { container } = open(searchPath("("))
    const row = await screen.findByRole("row", { name: /f\(x\)/ })
    expect(row.querySelector(".search-excerpt")?.textContent).toBe("f(x) = (1)")
    expect(container.querySelectorAll("mark")).toHaveLength(2)
  })

  it("treats '.*' in the query as literal text rather than a wildcard", async () => {
    vi.mocked(api.search).mockResolvedValueOnce({
      query: ".*",
      results: [{ ...response.results[0], text: "a.*b ab" }],
    })
    open(searchPath(".*"))
    const row = await screen.findByRole("row", { name: /a\.\*b/ })
    expect(within(row).getAllByText(".*", { selector: "mark" })).toHaveLength(1)
    expect(row.querySelector(".search-excerpt")?.textContent).toBe("a.*b ab")
  })

  it("defaults to the first guild and shows the search box on the search page", async () => {
    open("/search")
    const box = await screen.findByRole("search", { name: "録音の全文検索" })
    expect(within(box).getByRole("searchbox", { name: "検索語" })).toBeTruthy()
    expect(screen.getByRole("combobox", { name: "Guild" })).toBeTruthy()
    expect(screen.getByText("検索語を入力してください。")).toBeTruthy()
    expect(api.search).not.toHaveBeenCalled()
  })

  it("pages through search results and keeps the query", async () => {
    vi.mocked(api.search).mockResolvedValue({
      query: "議題",
      results: Array.from({ length: 50 }, (_, index) => ({ ...response.results[0], segmentId: `segment-${index}` })),
    })
    open(searchPath("議題"))
    const next = await screen.findByRole("button", { name: "次へ" })
    fireEvent.click(next)

    await waitFor(() => expect(api.search).toHaveBeenLastCalledWith(
      "guild-one", "議題", 50, 50, expect.any(AbortSignal),
    ))
    expect(router?.state.location.search).toContain("offset=50")
    expect(await screen.findByText("ページ 2")).toBeTruthy()
  })

  it("shows the empty state when no segments match", async () => {
    vi.mocked(api.search).mockResolvedValueOnce({ query: "無", results: [] })
    open(searchPath("無"))
    expect(await screen.findByText("検索結果はありません。")).toBeTruthy()
    expect(screen.queryByRole("table")).toBeNull()
  })

  it("shows an error message when the API rejects the membership check", async () => {
    vi.mocked(api.search).mockRejectedValueOnce(new ApiError(403, "forbidden", "forbidden"))
    open(searchPath("議題"))
    expect(await screen.findByRole("alert")).toBeTruthy()
    expect(screen.getByText("このデータを閲覧する権限がありません。")).toBeTruthy()
  })

  it("shows a loading state while the search request is pending", async () => {
    vi.mocked(api.search).mockReturnValueOnce(new Promise(() => {}))
    open(searchPath("議題"))
    expect(await screen.findByText("読み込み中…", { selector: ".panel.message" })).toBeTruthy()
  })

  it("shows the search box only when a guild is selected", async () => {
    open("/recordings")
    expect(await screen.findByRole("search", { name: "録音の全文検索" })).toBeTruthy()
  })

  it("hides the search box when there is no guild", async () => {
    vi.mocked(api.me).mockResolvedValue({ userId: "user-1", guilds: [] })
    open("/recordings")
    await screen.findByText("閲覧できる Guild がありません。")
    expect(screen.queryByRole("search")).toBeNull()
  })

  it("URL-encodes the query when submitting from the search box", async () => {
    open("/recordings?guildId=guild-one")
    const box = await screen.findByRole("search", { name: "録音の全文検索" })
    fireEvent.change(within(box).getByRole("searchbox", { name: "検索語" }), { target: { value: "  a&b=c (d)+e  " } })
    fireEvent.click(within(box).getByRole("button", { name: "検索" }))

    await waitFor(() => expect(router?.state.location.pathname).toBe("/search"))
    expect(router?.state.location.search).toBe("?guildId=guild-one&q=a%26b%3Dc+%28d%29%2Be")
    await waitFor(() => expect(api.search).toHaveBeenCalledWith(
      "guild-one", "a&b=c (d)+e", 50, 0, expect.any(AbortSignal),
    ))
  })

  it("rejects blank queries on submit without navigating or calling the API", async () => {
    open("/recordings?guildId=guild-one")
    const box = await screen.findByRole("search", { name: "録音の全文検索" })
    fireEvent.change(within(box).getByRole("searchbox", { name: "検索語" }), { target: { value: "   " } })
    fireEvent.click(within(box).getByRole("button", { name: "検索" }))

    expect(within(box).getByRole("alert").textContent).toBe("検索語を1文字以上入力してください。")
    expect(router?.state.location.pathname).toBe("/recordings")
    expect(api.search).not.toHaveBeenCalled()
  })

  it("rejects queries longer than 100 characters on submit", async () => {
    open("/recordings?guildId=guild-one")
    const box = await screen.findByRole("search", { name: "録音の全文検索" })
    fireEvent.change(within(box).getByRole("searchbox", { name: "検索語" }), { target: { value: "x".repeat(101) } })
    fireEvent.click(within(box).getByRole("button", { name: "検索" }))

    expect(within(box).getByRole("alert").textContent).toBe("検索語は100文字以内で入力してください。")
    expect(router?.state.location.pathname).toBe("/recordings")
    expect(api.search).not.toHaveBeenCalled()
  })

  it("validates the query from the URL before calling the API", async () => {
    open(searchPath("x".repeat(101)))
    expect(await screen.findByText("検索語は100文字以内で入力してください。")).toBeTruthy()
    expect(api.search).not.toHaveBeenCalled()
  })

  it("accepts a query of exactly 100 characters", async () => {
    open(searchPath("x".repeat(100)))
    await waitFor(() => expect(api.search).toHaveBeenCalledWith(
      "guild-one", "x".repeat(100), 50, 0, expect.any(AbortSignal),
    ))
  })

  it("searches meeting minutes on the summaries tab and links to the recording", async () => {
    open(`/search?${new URLSearchParams({ guildId: "guild-one", q: "議題", type: "summaries" })}`)
    const row = await screen.findByRole("row", { name: /議題の日程/ })
    expect(within(row).getByText("議題", { selector: "mark" })).toBeTruthy()
    expect(within(row).getByText("mock-llm")).toBeTruthy()
    expect(within(row).getByRole("link", { name: "録音詳細" }).getAttribute("href"))
      .toBe("/recordings/recording-1?guildId=guild-one")
    expect(screen.getByRole("button", { name: "議事録", pressed: true })).toBeTruthy()
    expect(api.searchSummaries).toHaveBeenCalledWith("guild-one", "議題", 50, 0, expect.any(AbortSignal))
    expect(api.search).not.toHaveBeenCalled()
  })

  it("switches to the summaries tab and keeps the query", async () => {
    open(searchPath("議題"))
    await screen.findByRole("row", { name: /議題を確認/ })
    fireEvent.click(screen.getByRole("button", { name: "議事録" }))
    await waitFor(() => expect(router?.state.location.search).toContain("type=summaries"))
    await waitFor(() => expect(api.searchSummaries).toHaveBeenCalledWith(
      "guild-one", "議題", 50, 0, expect.any(AbortSignal),
    ))
  })

  it("treats an unknown type as transcripts", async () => {
    open(`/search?${new URLSearchParams({ guildId: "guild-one", q: "議題", type: "unknown" })}`)
    await screen.findByRole("row", { name: /議題を確認/ })
    expect(api.search).toHaveBeenCalled()
    expect(api.searchSummaries).not.toHaveBeenCalled()
  })
})
