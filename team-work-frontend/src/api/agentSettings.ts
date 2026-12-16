import { del, get, post, put } from './http'

export type Protocol = 'OPENAI' | 'ANTHROPIC' | 'GEMINI'
export type Scene = 'DEFAULT' | 'COMMAND' | 'DOCUMENT'
export type Provider = {
  id: number
  name: string
  protocol: Protocol
  baseUrl: string
  model: string
  timeoutSeconds: number
  enabled: boolean
  hasKey: boolean
}
export type ProviderInput = Omit<Provider, 'id' | 'hasKey'> & {
  id?: number
  apiKey: string
  clearKey: boolean
}
export type AgentPolicy = {
  enabled: boolean
  draftApproved: boolean
  draftExternal: boolean
  bindings: Partial<Record<Scene, { providerId: number; model: string }>>
}
export type AgentSettings = AgentPolicy & {
  admin: boolean
  available: boolean
  documentAvailable: boolean
  encryptionReady: boolean
  legacy: boolean
  providers: Provider[]
  calls: { scene: string; model: string; success: boolean; latencyMs: number; createdAt: string }[]
}

const path = '/api/agent/settings'
export const agentSettingsApi = {
  load: () => get<AgentSettings>(path),
  update: (policy: AgentPolicy) => put<void>(path, policy),
  saveProvider: (provider: ProviderInput) => post<void>(path + '/providers', provider),
  deleteProvider: (id: number) => del<void>(path + '/providers/' + id),
  models: (provider: ProviderInput) => post<string[]>(path + '/models', provider),
  test: (provider: ProviderInput) => post<{ latencyMs: number; message: string }>(path + '/test', provider),
}
