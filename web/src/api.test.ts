import { afterEach, expect, it, vi } from "vitest"
import { api, discordLoginUrl } from "./api"

afterEach(() => {
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
  vi.resetModules()
})

it("uses the same origin by default and sends cookies and paging parameters", async () => {
  const fetchMock = vi.fn().mockResolvedValue(Response.json([]))
  vi.stubGlobal("fetch", fetchMock)
  const signal = new AbortController().signal

  await expect(api.recordings("internal-uuid", 21, 20, signal)).resolves.toEqual([])
  expect(fetchMock).toHaveBeenCalledWith("/api/v1/recordings?guildId=internal-uuid&limit=21&offset=20", {
    credentials: "include",
    signal,
  })
})

it("uses the configured base URL for requests and the login endpoint", async () => {
  vi.stubEnv("VITE_API_BASE_URL", "https://api.example.test/")
  vi.resetModules()
  const configured = await import("./api")
  const fetchMock = vi.fn().mockResolvedValue(Response.json({ userId: "42", guilds: [] }))
  vi.stubGlobal("fetch", fetchMock)
  await configured.api.me(new AbortController().signal)

  expect(fetchMock).toHaveBeenCalledWith(
    "https://api.example.test/api/v1/me",
    expect.objectContaining({ credentials: "include" }),
  )
  expect(configured.discordLoginUrl("/recordings")).toBe(
    "https://api.example.test/api/v1/auth/discord/login?redirect=%2Frecordings",
  )
})

it("requests both recording documents with the encoded ID and abort signal", async () => {
  const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(Response.json({})))
  vi.stubGlobal("fetch", fetchMock)
  const { signal } = new AbortController()

  await api.transcript("id/one", signal)
  await api.summary("id/one", signal)

  expect(fetchMock.mock.calls).toEqual([
    ["/api/v1/recordings/id%2Fone/transcript", { credentials: "include", signal }],
    ["/api/v1/recordings/id%2Fone/summary", { credentials: "include", signal }],
  ])
})

it("exposes HTTP status and the API error body", async () => {
  vi.stubGlobal("fetch", vi.fn().mockResolvedValue(Response.json({
    error: { code: "unauthorized", message: "A valid session is required" },
  }, { status: 401 })))

  await expect(api.me(new AbortController().signal)).rejects.toMatchObject({
    status: 401,
    code: "unauthorized",
    message: "A valid session is required",
  })
  expect(discordLoginUrl("/recordings")).toBe("/api/v1/auth/discord/login?redirect=%2Frecordings")
})

it("sends the search query URL-encoded with the guild, paging and abort signal", async () => {
  const fetchMock = vi.fn().mockResolvedValue(Response.json({ query: "a&b c+(d)", results: [] }))
  vi.stubGlobal("fetch", fetchMock)
  const signal = new AbortController().signal

  await expect(api.search("guild id", "a&b c+(d)", 50, 0, signal)).resolves.toEqual({ query: "a&b c+(d)", results: [] })
  expect(fetchMock).toHaveBeenCalledWith(
    "/api/v1/search?guildId=guild+id&q=a%26b+c%2B%28d%29&limit=50&offset=0",
    { credentials: "include", signal },
  )
})
