export function agentDraftStorageKey(accountId: number | undefined, teamId: number | undefined) {
  return `team-work:agent-draft-preview:${accountId ?? 'guest'}:${teamId ?? 'team'}`
}
