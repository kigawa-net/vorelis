import type { ReactNode } from "react"

const headings = ["h3", "h4", "h5", "h6", "h6", "h6"] as const
const headingPattern = /^ {0,3}(#{1,6})\s+(.*)$/
const listItemPattern = /^ {0,3}(?:[-+*]|(\d{1,9})\.)[ \t]+(.*)$/
const fencePattern = /^ {0,3}(`{3,}|~{3,})(.*)$/
const inlinePattern = /`([^`\n]+)`|<[^<>\n]*>|\*\*([^*\n]+)\*\*|__([^_\n]+)__|\*([^*\n]+)\*|_([^_\n]+)_/g

function renderInline(text: string) {
  const nodes: ReactNode[] = []
  let offset = 0
  for (const match of text.matchAll(inlinePattern)) {
    const [raw, code, boldStars, boldUnderscores, italicStars, italicUnderscores] = match
    const strong = boldStars ?? boldUnderscores
    const emphasis = italicStars ?? italicUnderscores
    const index = match.index
    nodes.push(text.slice(offset, index))
    if (code !== undefined) nodes.push(<code key={index}>{code}</code>)
    else if (strong !== undefined) nodes.push(<strong key={index}>{strong}</strong>)
    else if (emphasis !== undefined) nodes.push(<em key={index}>{emphasis}</em>)
    else nodes.push(raw)
    offset = index + raw.length
  }
  nodes.push(text.slice(offset))
  return nodes
}

export function MinutesMarkdown({ markdown }: { markdown: string }) {
  const lines = markdown.split(/\r\n?|\n/)
  const blocks: ReactNode[] = []
  let paragraph: string[] = []

  function flushParagraph() {
    if (!paragraph.length) return
    blocks.push(<p key={blocks.length}>{renderInline(paragraph.join(" "))}</p>)
    paragraph = []
  }

  for (let index = 0; index < lines.length; index++) {
    const line = lines[index]
    if (!line.trim()) {
      flushParagraph()
      continue
    }

    const fence = line.match(fencePattern)
    if (fence) {
      flushParagraph()
      const code: string[] = []
      const marker = fence[1]
      while (++index < lines.length) {
        const closing = lines[index].match(fencePattern)
        if (closing && closing[1][0] === marker[0] && closing[1].length >= marker.length && !closing[2].trim()) break
        code.push(lines[index])
      }
      blocks.push(<pre key={blocks.length}><code>{code.join("\n")}</code></pre>)
      continue
    }

    const heading = line.match(headingPattern)
    if (heading) {
      flushParagraph()
      const Heading = headings[heading[1].length - 1]
      blocks.push(<Heading key={blocks.length}>{renderInline(heading[2])}</Heading>)
      continue
    }

    const listItem = line.match(listItemPattern)
    if (listItem) {
      flushParagraph()
      const ordered = listItem[1] !== undefined
      const items = [<li key={index}>{renderInline(listItem[2])}</li>]
      while (index + 1 < lines.length) {
        const next = lines[index + 1].match(listItemPattern)
        if (!next || (next[1] !== undefined) !== ordered) break
        index++
        items.push(<li key={index}>{renderInline(next[2])}</li>)
      }
      blocks.push(ordered
        ? <ol key={blocks.length} start={Number(listItem[1])}>{items}</ol>
        : <ul key={blocks.length}>{items}</ul>)
      continue
    }

    paragraph.push(line.trim())
  }
  flushParagraph()
  return <>{blocks}</>
}
