const dateTime = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "medium" })
const number = new Intl.NumberFormat()

export function formatTime(value: string | null) {
  return value ? dateTime.format(new Date(value)) : "—"
}

export function formatDuration(start: string | null, end: string | null) {
  if (!start || !end) return "—"
  const seconds = Math.floor((Date.parse(end) - Date.parse(start)) / 1000)
  if (!Number.isFinite(seconds) || seconds < 0) return "—"

  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  const minutesAndSeconds = `${hours ? String(minutes).padStart(2, "0") : minutes}:${String(seconds % 60).padStart(2, "0")}`
  return hours ? `${hours}:${minutesAndSeconds}` : minutesAndSeconds
}

export function formatClock(millis: number) {
  const total = Math.max(0, Math.floor(millis / 1000))
  return `${String(Math.floor(total / 60)).padStart(2, "0")}:${String(total % 60).padStart(2, "0")}`
}

export function formatNumber(value: number) {
  return number.format(value)
}

/** Elapsed time since [start] as H:MM:SS / M:SS; never negative (clock skew clamps to 0). */
export function formatElapsed(start: string | null, now: number) {
  if (!start) return "—"
  const began = Date.parse(start)
  if (!Number.isFinite(began)) return "—"
  const seconds = Math.max(0, Math.floor((now - began) / 1000))
  const hours = Math.floor(seconds / 3600)
  const mm = String(Math.floor((seconds % 3600) / 60)).padStart(hours ? 2 : 1, "0")
  const ss = String(seconds % 60).padStart(2, "0")
  return hours ? `${hours}:${mm}:${ss}` : `${mm}:${ss}`
}
