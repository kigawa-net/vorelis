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
