import { cleanup, render, screen, within } from "@testing-library/react"
import { createMemoryRouter, RouterProvider } from "react-router"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { api, ApiError } from "./api"
import type { ServerSettings } from "./api"
import { routes } from "./App"

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: { settings: vi.fn(), live: vi.fn(), stuck: vi.fn() },
}))

const full: ServerSettings = {
  version: "1.2.3",
  retention: { enabled: true, days: 30, sweepSeconds: 600 },
  stt: { enabled: true },
  summary: { enabled: true },
  webhook: { configured: true },
  metrics: { enabled: true },
  recording: { segmentSeconds: 45, reconnectAttempts: 5, gapMinMillis: 250 },
}
const empty: ServerSettings = {
  version: "0.0.0-dev",
  retention: { enabled: false, days: 0, sweepSeconds: 3600 },
  stt: { enabled: false },
  summary: { enabled: false },
  webhook: { configured: false },
  metrics: { enabled: false },
  recording: { segmentSeconds: null, reconnectAttempts: null, gapMinMillis: null },
}
let router: ReturnType<typeof createMemoryRouter> | undefined

function open() {
  router = createMemoryRouter(routes, { initialEntries: ["/settings"] })
  return render(<RouterProvider router={router} />)
}
const card = (name: string) => within(screen.getByRole("article", { name }))

beforeEach(() => {
  vi.resetAllMocks()
  vi.mocked(api.live).mockResolvedValue([])
  vi.mocked(api.stuck).mockResolvedValue([])
})
afterEach(() => {
  cleanup()
  router?.dispose()
  router = undefined
})

describe("Settings", () => {
  it("shows every card, the read-only note and the runbook link", async () => {
    vi.mocked(api.settings).mockResolvedValue(full)
    open()
    expect(await screen.findByRole("heading", { name: "Settings" })).toBeTruthy()
    expect(screen.getByText(/環境変数で設定され、この画面からは変更できません/)).toBeTruthy()
    expect(screen.getByRole("link", { name: /first-connection\.md/ }).getAttribute("href")).toContain("docs/operations/first-connection.md")
    expect(card("バージョン").getByText("1.2.3")).toBeTruthy()
    expect(card("保持期間").getByText("有効")).toBeTruthy()
    expect(card("保持期間").getByText(/30 日/)).toBeTruthy()
    expect(card("文字起こし").getByText("有効")).toBeTruthy()
    expect(card("議事録").getByText("有効")).toBeTruthy()
    expect(card("Webhook").getByText("設定済み")).toBeTruthy()
    expect(card("メトリクス").getByText("有効")).toBeTruthy()
    expect(card("録音").getByText("45 秒")).toBeTruthy()
    expect(card("録音").getByText("5 回")).toBeTruthy()
    expect(card("録音").getByText("250 ミリ秒")).toBeTruthy()
    expect(screen.getByRole("link", { name: "Settings" }).getAttribute("aria-current")).toBe("page")
  })

  it("shows disabled / unset states", async () => {
    vi.mocked(api.settings).mockResolvedValue(empty)
    open()
    await screen.findByRole("heading", { name: "Settings" })
    expect(card("保持期間").getByText("無効")).toBeTruthy()
    expect(card("保持期間").getByText("自動削除は行いません。")).toBeTruthy()
    expect(card("文字起こし").getByText("無効")).toBeTruthy()
    expect(card("議事録").getByText("無効")).toBeTruthy()
    expect(card("Webhook").getByText("未設定")).toBeTruthy()
    expect(card("メトリクス").getByText("無効")).toBeTruthy()
    expect(card("録音").getAllByText("未指定（bot の既定値）")).toHaveLength(3)
  })

  it("never renders secret-looking values even if the payload carried them", async () => {
    vi.mocked(api.settings).mockResolvedValue({
      ...full, webhookUrl: "https://hooks.example.test/x", webhookSecret: "s3cret", sttApiKey: "key-123",
    } as ServerSettings)
    const { container } = open()
    await screen.findByRole("heading", { name: "Settings" })
    for (const secret of ["hooks.example.test", "s3cret", "key-123"]) {
      expect(container.textContent).not.toContain(secret)
    }
  })

  it("redirects to login on 401", async () => {
    vi.mocked(api.settings).mockRejectedValue(new ApiError(401, "unauthorized", "x"))
    open()
    await vi.waitFor(() => expect(router?.state.location.pathname).toBe("/login"))
  })

  it("shows an error on failure", async () => {
    vi.mocked(api.settings).mockRejectedValue(new Error("boom"))
    open()
    expect((await screen.findByRole("alert")).textContent).toContain("データの読み込みに失敗しました")
  })
})
