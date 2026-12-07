import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react"
import { createMemoryRouter, RouterProvider } from "react-router"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { api, ApiError } from "./api"
import type { Policies, PolicySettings } from "./api"
import { routes } from "./App"

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: { me: vi.fn(), channels: vi.fn(), policies: vi.fn(), savePolicy: vi.fn(), live: vi.fn(), stuck: vi.fn() },
}))

const guilds = [
  { id: "guild-one", discordId: "100", name: "第1 Guild" },
  { id: "guild-two", discordId: "200", name: "第2 Guild" },
]
const channels = [
  { id: "ch-a", discordId: "201", name: "voice-a" },
  { id: "ch-b", discordId: "202", name: "voice-b" },
]
const defaults: PolicySettings = {
  enabled: false, targetChannels: [], minimumMembers: 1, startDelaySeconds: 10, stopDelaySeconds: 30,
  excludedChannels: [], excludedUsers: ["7"], allowedRoleIds: [], maximumDurationSeconds: null,
}
const policies = (over: Partial<Policies> = {}): Policies => ({
  guildId: "guild-two", configured: false, default: defaults, overrides: [], ...over,
})
let router: ReturnType<typeof createMemoryRouter> | undefined

function open(path = "/channels") {
  router = createMemoryRouter(routes, { initialEntries: [path] })
  return render(<RouterProvider router={router} />)
}

beforeEach(() => {
  vi.resetAllMocks()
  vi.mocked(api.live).mockResolvedValue([])
  vi.mocked(api.stuck).mockResolvedValue([])
  vi.mocked(api.me).mockResolvedValue({ userId: "u", guilds, manageGuildIds: ["guild-two"] })
  vi.mocked(api.channels).mockResolvedValue(channels)
  vi.mocked(api.policies).mockResolvedValue(policies())
})

afterEach(() => {
  cleanup()
  router?.dispose()
  router = undefined
})

describe("Channels", () => {
  it("loads manageable guilds only and shows defaults and the timing note", async () => {
    open()
    const form = await screen.findByRole("form", { name: "既定のポリシー" })
    expect(screen.getByRole("link", { name: "Channels" })).toBeTruthy()
    expect(api.policies).toHaveBeenCalledWith("guild-two", expect.any(AbortSignal))
    const options = within(screen.getByRole("combobox", { name: "Guild" })).getAllByRole("option")
    expect(options.map((option) => option.textContent)).toEqual(["第2 Guild"])
    expect((within(form).getByLabelText("最小人数") as HTMLInputElement).value).toBe("1")
    expect(screen.getByRole("note").textContent).toContain("次にポリシーを読み込んだとき")
    expect(screen.getByRole("row", { name: /voice-a.*既定に従う/ })).toBeTruthy()
  })

  it("saves the default policy and shows a success message", async () => {
    vi.mocked(api.savePolicy).mockResolvedValue(policies({ configured: true, default: { ...defaults, enabled: true, targetChannels: ["201"], minimumMembers: 2 } }))
    open()
    const form = await screen.findByRole("form", { name: "既定のポリシー" })
    fireEvent.click(within(form).getByLabelText("自動録音を有効にする"))
    fireEvent.change(within(form).getByLabelText("最小人数"), { target: { value: "2" } })
    fireEvent.click(within(within(form).getByRole("group", { name: /対象チャンネル/ })).getByLabelText("voice-a"))
    fireEvent.click(within(form).getByRole("button", { name: "保存" }))
    expect(await screen.findByText("保存しました。")).toBeTruthy()
    expect(api.savePolicy).toHaveBeenCalledWith("guild-two", null, {
      enabled: true, targetChannels: ["201"], minimumMembers: 2, startDelaySeconds: 10, stopDelaySeconds: 30,
      excludedChannels: [], excludedUsers: ["7"], allowedRoleIds: [], maximumDurationSeconds: null,
    })
  })

  it("shows per-field errors for a 400", async () => {
    vi.mocked(api.savePolicy).mockRejectedValue(
      new ApiError(400, "validation_failed", "Invalid policy", { "settings.minimumMembers": "minimumMembers must be an integer between 1 and 1000" }),
    )
    open()
    const form = await screen.findByRole("form", { name: "既定のポリシー" })
    fireEvent.change(within(form).getByLabelText("最小人数"), { target: { value: "0" } })
    fireEvent.click(within(form).getByRole("button", { name: "保存" }))
    const alerts = await within(form).findAllByRole("alert")
    expect(alerts.map((alert) => alert.textContent).join("|")).toContain("最小人数: minimumMembers must be an integer between 1 and 1000")
    expect(screen.queryByText("保存しました。")).toBeNull()
  })

  it("shows a permission message for a 403 on save and when loading", async () => {
    vi.mocked(api.savePolicy).mockRejectedValue(new ApiError(403, "forbidden", "Access denied"))
    open()
    const form = await screen.findByRole("form", { name: "既定のポリシー" })
    fireEvent.click(within(form).getByRole("button", { name: "保存" }))
    expect((await within(form).findByRole("alert")).textContent).toContain("権限がありません")
    cleanup()
    router?.dispose()
    vi.mocked(api.policies).mockRejectedValue(new ApiError(403, "forbidden", "Access denied"))
    open()
    expect((await screen.findByRole("alert")).textContent).toContain("権限がありません")
  })

  it("edits an override storing only differences, then resets it", async () => {
    vi.mocked(api.savePolicy).mockResolvedValueOnce(policies({
      configured: true,
      overrides: [{ channelId: "ch-a", discordChannelId: "201", overrides: { minimumMembers: 3 }, settings: { ...defaults, minimumMembers: 3 } }],
    }))
    open()
    await screen.findByRole("form", { name: "既定のポリシー" })
    fireEvent.click(screen.getByRole("button", { name: "voice-a の上書きを編集" }))
    const form = await screen.findByRole("form", { name: "voice-a の上書き" })
    expect(within(form).queryByRole("button", { name: /リセット/ })).toBeNull()
    fireEvent.change(within(form).getByLabelText("最小人数"), { target: { value: "3" } })
    fireEvent.click(within(form).getByRole("button", { name: "保存" }))
    await waitFor(() => expect(api.savePolicy).toHaveBeenCalledWith("guild-two", "ch-a", { minimumMembers: 3 }))
    expect(await screen.findByRole("row", { name: /voice-a.*上書きあり（minimumMembers）/ })).toBeTruthy()

    vi.mocked(api.savePolicy).mockResolvedValueOnce(policies({ configured: true }))
    fireEvent.click(await screen.findByRole("button", { name: /リセット/ }))
    await waitFor(() => expect(api.savePolicy).toHaveBeenLastCalledWith("guild-two", "ch-a", {}))
    expect(await screen.findByRole("row", { name: /voice-a.*既定に従う/ })).toBeTruthy()
    expect(screen.getByText("既定に戻しました。")).toBeTruthy()
  })
})
