const maxValueLength = 80
const maxKeyLength = 40
const summaryKeys = 3

export interface DetailEntry {
  key: string
  value: string
}

function clip(text: string, max: number) {
  return text.length > max ? `${text.slice(0, max)}…` : text
}

function display(value: unknown): string {
  if (value === null) return "null"
  if (Array.isArray(value)) return `[${value.length} 件]`
  switch (typeof value) {
    case "string": return clip(value, maxValueLength)
    case "number":
    case "boolean": return String(value)
    default: return "{…}"
  }
}

/** Flattens only the top level of `details`; nested values are never expanded, so unknown shapes cannot break the view. */
export function detailEntries(details: unknown): DetailEntry[] {
  if (typeof details !== "object" || details === null || Array.isArray(details)) return []
  return Object.entries(details).map(([key, value]) => ({ key: clip(key, maxKeyLength), value: display(value) }))
}

export function detailSummary(entries: DetailEntry[]) {
  if (!entries.length) return "—"
  const head = entries.slice(0, summaryKeys).map(({ key, value }) => `${key}: ${value}`).join(", ")
  return entries.length > summaryKeys ? `${head} ほか${entries.length - summaryKeys}件` : head
}
