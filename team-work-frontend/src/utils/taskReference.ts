export function taskReference(id: number, title?: string): string {
  return title ? `#${id} ${title}` : `#${id}`
}
