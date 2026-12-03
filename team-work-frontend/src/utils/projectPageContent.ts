type ProjectPageBlock =
  | { kind: 'text'; text: string }
  | { kind: 'table'; headers: string[]; rows: string[][] }

const codeFence = /^ {0,3}(`{3,}|~{3,})/

function tableCells(line: string): string[] | undefined {
  const row = line.trim()
  const cells: string[] = []
  let cell = ''
  let trailingPipe = false
  for (const token of row.matchAll(/\\([\\|])|\||[^\\|]+|\\/g)) {
    trailingPipe = token[0] === '|'
    if (trailingPipe) {
      cells.push(cell.trim())
      cell = ''
    } else {
      cell += token[1] ?? token[0]
    }
  }
  if (!cells.length) return undefined
  if (row.startsWith('|')) cells.shift()
  if (!trailingPipe) cells.push(cell.trim())
  return cells.length ? cells : undefined
}

export function parseProjectPageContent(content: string): ProjectPageBlock[] {
  const lines = content.split(/\r?\n/)
  const blocks: ProjectPageBlock[] = []
  let textStart = 0
  let index = 0

  while (index + 1 < lines.length) {
    const fence = codeFence.exec(lines[index])?.[1]
    if (fence) {
      const closingFence = new RegExp('^ {0,3}' + fence[0] + '{' + fence.length + ',}[ \\t]*$')
      index++
      while (index < lines.length && !closingFence.test(lines[index])) index++
      index++
      continue
    }

    const headers = tableCells(lines[index])
    const divider = tableCells(lines[index + 1])
    if (!headers || !divider || divider.length !== headers.length || !divider.every(cell => /^:?-{3,}:?$/.test(cell))) {
      index++
      continue
    }

    if (textStart < index) blocks.push({ kind: 'text', text: lines.slice(textStart, index).join('\n') })
    const rows: string[][] = []
    index += 2
    while (index < lines.length) {
      if (codeFence.test(lines[index])) break
      const row = tableCells(lines[index])
      if (!row || row.length > headers.length) break
      rows.push(headers.map((_, column) => row[column] ?? ''))
      index++
    }
    blocks.push({ kind: 'table', headers, rows })
    textStart = index
  }

  if (textStart < lines.length) blocks.push({ kind: 'text', text: lines.slice(textStart).join('\n') })
  return blocks
}
