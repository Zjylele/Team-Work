import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { authApi, teamApi } from '../api/client'
import { ApiError, ensureCsrf, onUnauthorized, resetCsrf } from '../api/http'
import type { Account, Team, TeamMemberView } from '../api/types'
import { agentDraftStorageKey } from '../components/agentDraftStorage'

export const useSessionStore = defineStore('session', () => {
  const account = ref<Account | null>(null)
  const team = ref<Team | null>(null)
  const members = ref<TeamMemberView[]>([])
  const membersFromApi = ref(false)
  const ready = ref(false)
  const loading = ref(false)

  const isCreator = computed(() => team.value?.role === 'CREATOR')
  const isMember = computed(() => team.value != null)

  let memberRequest = 0
  const changes = typeof BroadcastChannel === 'undefined' ? null : new BroadcastChannel('team-work:membership')

  function clearTeam() {
    ++memberRequest
    if (team.value && account.value) {
      // Only remove this membership's transient data, never the user's layout or saved views.
      const prefix = `team-work:agent:${account.value.id}:${team.value.id}:`
      try {
        sessionStorage.removeItem(agentDraftStorageKey(account.value.id, team.value.id))
        for (const key of Object.keys(sessionStorage)) {
          if (key.startsWith(prefix)) sessionStorage.removeItem(key)
        }
      } catch { /* Browser storage can be disabled. Always reset in-memory state. */ }
    }
    team.value = null
    members.value = []
    membersFromApi.value = false
  }

  // A tab holding an old team's forms must not keep rendering them after a change in another tab.
  changes?.addEventListener('message', ({ data }) => {
    if (!account.value || data?.accountId !== account.value.id) return
    if (data.teamId !== team.value?.id) clearTeam()
    window.location.reload()
  })

  function broadcastMembership() {
    changes?.postMessage({ accountId: account.value?.id, teamId: team.value?.id })
  }

  onUnauthorized(() => {
    clearTeam()
    account.value = null
  })

  async function loadMembers() {
    const request = ++memberRequest
    membersFromApi.value = false
    const list = await teamApi.members()
    if (request !== memberRequest || !team.value) return
    if (list) {
      members.value = list
      membersFromApi.value = true
      return
    }
    const fallback: TeamMemberView[] = []
    if (account.value) {
      fallback.push({
        id: account.value.id,
        displayName: account.value.displayName,
        role: team.value?.role,
      })
    }
    members.value = fallback
  }

  async function refresh() {
    loading.value = true
    try {
      await ensureCsrf()
      try {
        const currentAccount = await authApi.me()
        if (account.value?.id !== currentAccount.id) clearTeam()
        account.value = currentAccount
      } catch (error) {
        if (error instanceof ApiError && error.status === 401) {
          clearTeam()
          account.value = null
          return
        }
        throw error
      }
      const current = await teamApi.current()
      if (current?.id !== team.value?.id) clearTeam()
      team.value = current
      if (current) await loadMembers()
    } finally {
      loading.value = false
      ready.value = true
    }
  }

  async function register(username: string, password: string, displayName: string) {
    resetCsrf()
    await ensureCsrf()
    account.value = await authApi.register({ username, password, displayName })
    resetCsrf()
    await refresh()
  }

  async function login(username: string, password: string) {
    resetCsrf()
    await ensureCsrf()
    account.value = await authApi.login({ username, password })
    resetCsrf()
    await refresh()
  }

  async function logout() {
    try {
      await authApi.logout()
    } finally {
      clearTeam()
      account.value = null
      resetCsrf()
    }
  }

  async function enterTeam(next: Team) {
    team.value = next
    members.value = []
    broadcastMembership()
    try {
      await loadMembers()
    } catch (error) {
      // The mutation already committed. Never offer to repeat it because the directory failed.
      if (error instanceof ApiError && error.status === 401) throw error
    }
  }

  async function createTeam(name: string) {
    await enterTeam(await teamApi.create(name))
  }

  async function joinTeam(code: string) {
    await enterTeam(await teamApi.join(code))
  }

  async function transferTeam(teamId: number, accountId: number) {
    await enterTeam(await teamApi.transfer(teamId, accountId))
  }

  async function leaveTeam(teamId: number) {
    await teamApi.leave(teamId)
    clearTeam()
    broadcastMembership()
  }

  async function regenerateInvite(teamId: number) {
    team.value = await teamApi.regenerateInvite(teamId)
  }

  function setDisplayName(displayName: string) {
    if (!account.value) return
    const accountId = account.value.id
    account.value.displayName = displayName
    members.value = members.value.map(member =>
      member.id === accountId ? { ...member, displayName } : member,
    )
  }

  function rememberPerson(person: TeamMemberView) {
    if (!team.value || membersFromApi.value || members.value.some((item) => item.id === person.id)) {
      return
    }
    members.value = [...members.value, person]
  }

  return {
    account,
    team,
    members,
    membersFromApi,
    ready,
    loading,
    isCreator,
    isMember,
    refresh,
    loadMembers,
    register,
    login,
    logout,
    createTeam,
    joinTeam,
    transferTeam,
    leaveTeam,
    regenerateInvite,
    setDisplayName,
    rememberPerson,
  }
})
