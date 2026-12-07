import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react"
import { createMemoryRouter, RouterProvider } from "react-router"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { api, ApiError } from "./api"
import type { AuditLogEntry } from "./api"
import { routes } from "./App"
import { detailEntries, detailSummary } from "./auditDetails"

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: { me: vi.fn(), auditLogs: vi.fn(), live: vi.fn(), stuck: vi.fn() },
}))

const guilds = [
  { id: "guild-one", discordId: "100", name: "第1 Guild" },
  { id: "guild-two", discordId: "200", name: "第2 Guild" },
]
const entry: AuditLogEntry = {
  id: "log-1",
  action: "consent.granted",
  actorUserId: "4242",
  details: { recordingId: "rec-1", reason: "x".repeat(300), nested: { deep: { secret: "s3cret" } }, list: [1, 2], flag: true, extra: null },
  createdAt: "2026-11-27T09:00:00Z",
}
let router: ReturnType<typeof createMemoryRouter> | undefined

function open(path = "/audit-logs") {
  router = createMemoryRouter(routes, { initialEntries: [path] })
  return render(<RouterProvider router={router} />)
}

beforeEach(() => {
  vi.resetAllMocks()
  vi.mocked(api.live).mockResolvedValue([])
  vi.mocked(api.stuck).mockResolvedValue([])
  vi.mocked(api.me).mockResolvedValue({ userId: "u", guilds, manageGuildIds: ["guild-two"] })
  vi.mocked(api.auditLogs).mockResolvedValue([entry])
})

afterEach(() => {
  cleanup()
  router?.dispose()
  router = undefined
})

describe("Audit Logs", () => {
  it("is enabled in the sidebar and lists only manageable guilds with a summarised row", async () => {
    open()
    const row = await screen.findByRole("row", { name: /consent\.granted/ })
    expect(screen.getByRole("link", { name: "Audit Logs" })).toBeTruthy()
    expect(within(row).getByText("4242")).toBeTruthy()
    expect(within(row).getByText(/recordingId: rec-1/)).toBeTruthy()
    // nested values are never expanded and long strings are clipped
    expect(row.textContent).not.toContain("s3cret")
    expect(row.textContent).not.toContain("x".repeat(100))
    expect(row.textContent).toContain("{…}")
    expect(row.textContent).toContain("[2 件]")
    const options = within(screen.getByRole("combobox", { name: "Guild" })).getAllByRole("option")
    expect(options.map((option) => option.textContent)).toEqual(["第2 Guild"])
    expect(api.auditLogs).toHaveBeenCalledWith(
      "guild-two", { limit: 51, offset: 0, action: "", from: "", to: "" }, expect.any(AbortSignal),
    )
  })

  it("sends the action and period filters", async () => {
    open()
    await screen.findByRole("row", { name: /consent\.granted/ })
    fireEvent.change(screen.getByLabelText("action"), { target: { value: "consent." } })
    fireEvent.change(screen.getByLabelText("開始"), { target: { value: "2026-11-01T00:00" } })
    fireEvent.change(screen.getByLabelText("終了"), { target: { value: "2026-11-30T00:00" } })
    fireEvent.click(screen.getByRole("button", { name: "絞り込む" }))
    await waitFor(() => expect(api.auditLogs).toHaveBeenCalledTimes(2))
    expect(api.auditLogs).toHaveBeenLastCalledWith("guild-two", {
      limit: 51,
      offset: 0,
      action: "consent.",
      from: new Date("2026-11-01T00:00").toISOString(),
      to: new Date("2026-11-30T00:00").toISOString(),
    }, expect.any(AbortSignal))
  })

  it("rejects an invalid action locally without calling the API", async () => {
    open()
    await screen.findByRole("row", { name: /consent\.granted/ })
    fireEvent.change(screen.getByLabelText("action"), { target: { value: "Bad Action" } })
    fireEvent.click(screen.getByRole("button", { name: "絞り込む" }))
    expect((await screen.findByRole("alert")).textContent).toContain("action")
    expect(api.auditLogs).toHaveBeenCalledTimes(1)
  })

  it("pages through results", async () => {
    vi.mocked(api.auditLogs).mockResolvedValueOnce(
      Array.from({ length: 51 }, (_, index) => ({ ...entry, id: `log-${index}` })),
    )
    open()
    fireEvent.click(await screen.findByRole("button", { name: "次へ" }))
    expect(await screen.findByText("ページ 2")).toBeTruthy()
    expect(api.auditLogs).toHaveBeenLastCalledWith(
      "guild-two", { limit: 51, offset: 50, action: "", from: "", to: "" }, expect.any(AbortSignal),
    )
  })

  it("shows a permission message on 403", async () => {
    vi.mocked(api.auditLogs).mockRejectedValue(new ApiError(403, "forbidden", "Access denied"))
    open()
    expect((await screen.findByRole("alert")).textContent).toContain("権限がありません")
    expect(screen.queryByRole("table")).toBeNull()
  })

  it("shows empty, no-guild and error states", async () => {
    vi.mocked(api.auditLogs).mockResolvedValue([])
    open()
    expect(await screen.findByText("該当する監査ログはありません。")).toBeTruthy()
    cleanup()
    router?.dispose()

    vi.mocked(api.me).mockResolvedValue({ userId: "u", guilds, manageGuildIds: [] })
    open()
    expect(await screen.findByText(/サーバー管理権限が必要/)).toBeTruthy()
    cleanup()
    router?.dispose()

    vi.mocked(api.me).mockResolvedValue({ userId: "u", guilds })
    open()
    expect(await screen.findByText(/サーバー管理権限が必要/)).toBeTruthy()
    cleanup()
    router?.dispose()

    vi.mocked(api.me).mockResolvedValue({ userId: "u", guilds, manageGuildIds: ["guild-two"] })
    vi.mocked(api.auditLogs).mockRejectedValue(new ApiError(500, "internal_error", "boom"))
    open()
    expect((await screen.findByRole("alert")).textContent).toContain("読み込みに失敗")
  })
})

describe("detail summaries", () => {
  it("tolerates unknown or malformed details", () => {
    expect(detailEntries(null)).toEqual([])
    expect(detailEntries([1])).toEqual([])
    expect(detailEntries("x")).toEqual([])
    expect(detailSummary(detailEntries({}))).toBe("—")
    expect(detailSummary(detailEntries({ a: 1, b: 2, c: 3, d: 4 }))).toBe("a: 1, b: 2, c: 3 ほか1件")
  })
})
