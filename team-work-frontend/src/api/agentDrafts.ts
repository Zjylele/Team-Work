import { del, get, post, put, request } from './http'

export interface DraftTask {
  id: string
  title: string
  stage: string
  ownerId: number | null
  ownerName: string
  due: string
  source: string
  evidence: string
  dependency: string
}
export interface DraftPlan {
  id: string
  type: string
  name: string
  start: string
  end: string
  taskIds: string[]
}
export interface DraftData {
  name: string
  visibility: string
  templateId: number | null
  goal: string
  deliverables: string
  acceptance: string
  skipBrief: boolean
  stages: string[]
  tasks: DraftTask[]
  plans: DraftPlan[]
  notes: string
  removed: string[]
  readonly extractionWarning?: string
}
export interface DraftPreview {
  blockers: string[]
  warnings: string[]
  planText: string
  briefText: string
  additions: string[]
}
export interface DraftReceipt {
  projectId: number
  taskIds: number[]
  documentIds: number[]
  membersAdded: number
  plansAdded: number
}
export interface Draft {
  id: string
  version: number
  status: 'GENERATING' | 'FAILED' | 'EDITING' | 'SUBMITTED'
  message: string
  updatedAt: string
  data: DraftData | null
  preview: DraftPreview | null
  receipt: DraftReceipt | null
}
export interface DraftOptions {
  members: { id: number; name: string }[]
  templates: { id: number; name: string; stages: string[] }[]
}
export interface DraftPolicy {
  enabled: boolean
  external: boolean
  approved: boolean
  draftDays: number
  receiptDays: number
}
const url = '/api/agent/drafts'
const draftUrl = (id: string) => `${url}/${encodeURIComponent(id)}`
export const draftsApi = {
  list: () => get<Draft[]>(url),
  options: () => get<DraftOptions>(`${url}/options`),
  policy: () => get<DraftPolicy>(`${url}/policy`),
  read: (id: string) => get<Draft>(draftUrl(id)),
  create: (body: FormData) => request<Draft>(url, { method: 'POST', body }),
  save: (id: string, version: number, data: DraftData) => put<Draft>(draftUrl(id), { version, data }),
  preview: (id: string, version: number, data: DraftData) => post<DraftPreview>(`${draftUrl(id)}/preview`, { version, data }),
  confirm: (id: string, version: number, requestId: string) => post<Draft>(`${draftUrl(id)}/confirm`, { version, requestId }),
  changeGeneration: (id: string, version: number, action: 'stop' | 'retry') => post<Draft>(`${draftUrl(id)}/${action}`, { version }),
  discard: (id: string, version: number) => del<void>(`${draftUrl(id)}?version=${version}`),
}
