<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { ApiError } from '../api/http'
import { useSessionStore } from '../stores/session'

const session = useSessionStore()
const router = useRouter()
const successorId = ref<number>()
const successors = computed(() => session.membersFromApi
  ? session.members.filter(member => member.id !== session.account?.id && member.role === 'MEMBER')
  : [])
const successor = computed(() => successors.value.find(member => member.id === successorId.value))
const error = ref('')
const busy = ref(false)

async function perform(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await action()
  } catch (err) {
    if (err !== 'cancel' && err !== 'close') {
      error.value = err instanceof ApiError ? err.message : '操作失败，请刷新页面后重试'
    }
  } finally {
    busy.value = false
  }
}

function refreshTeam() {
  return perform(async () => {
    successorId.value = undefined
    await session.refresh()
    if (!session.team) await router.replace('/join')
  })
}

function regenerateInvite() {
  const team = session.team
  if (!team || !session.isCreator) return
  return perform(async () => {
    await session.regenerateInvite(team.id)
    ElMessage.success('邀请码已更新，旧码立即失效')
  })
}

function transfer() {
  const person = successor.value
  const team = session.team
  if (!team || !person || !session.isCreator) return
  return perform(async () => {
    await ElMessageBox.confirm(
      `将「${team.name}」的队长权限转给 ${person.displayName}（ID ${person.id}），并移交你名下的项目。旧邀请码将失效，你仍以普通成员身份留在团队。`,
      '转让队长', { confirmButtonText: '确认转让', cancelButtonText: '取消', type: 'warning' },
    )
    await session.transferTeam(team.id, person.id)
    ElMessage.success('已转让队长，你仍是团队成员')
  })
}

function leave() {
  const team = session.team
  if (!team || session.isCreator) return
  return perform(async () => {
    await ElMessageBox.confirm(
      `退出「${team.name}」后，你将无法访问这个团队的项目和通知。团队与历史记录会保留。再次加入需要有效的邀请码。`,
      '退出团队', { confirmButtonText: '确认退出', cancelButtonText: '取消', type: 'warning' },
    )
    await session.leaveTeam(team.id)
    await router.replace('/join')
    ElMessage.success('已退出团队')
  })
}
</script>

<template>
  <section v-if="session.team" aria-labelledby="membership-heading" :aria-busy="busy" class="membership">
    <h2 id="membership-heading">团队与成员身份</h2>
    <div class="row identity">
      <strong>{{ session.team.name }}</strong>
      <span class="badge">{{ session.isCreator ? '队长' : '成员' }}</span>
      <el-button link :disabled="busy" @click="refreshTeam">刷新团队信息</el-button>
    </div>
    <template v-if="session.isCreator">
      <div class="row">
        <span>邀请码</span>
        <code>{{ session.team.inviteCode }}</code>
        <el-button size="small" :disabled="busy" @click="regenerateInvite">重新生成</el-button>
      </div>
      <div class="handoff">
        <h3>队长交接</h3>
        <p v-if="!session.membersFromApi">暂未获取到成员名单。请刷新团队信息后再转让队长。</p>
        <p v-else-if="!successors.length">请先邀请其他成员加入。队长必须先转让管理权，再退出团队。</p>
        <template v-else>
          <p>队长退出前须先转让管理权和名下的项目。接任者须已加入你名下的所有私有项目。</p>
          <div class="row">
            <label for="next-team-owner">新队长</label>
            <select id="next-team-owner" v-model="successorId" :disabled="busy">
              <option :value="undefined" disabled>选择一位团队成员</option>
              <option v-for="member in successors" :key="member.id" :value="member.id">
                {{ member.displayName }}（ID {{ member.id }}）
              </option>
            </select>
            <el-button :disabled="busy || !successor" @click="transfer">转让队长</el-button>
          </div>
        </template>
      </div>
    </template>
    <template v-else>
      <p>请先交接未完成的任务、审批和项目。退出后可以创建新团队，或凭邀请码加入其他团队。</p>
      <el-button type="danger" plain :disabled="busy" @click="leave">退出团队</el-button>
    </template>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
  </section>
</template>

<style scoped>
.membership { font-size: 14px; overflow-wrap: anywhere; }
h2, h3, p { margin: 0; }
h2 { font-size: 16px; font-weight: 600; }
h3 { font-size: 14px; }
.row { display: flex; gap: 10px; flex-wrap: wrap; align-items: center; }
.identity, p { margin: 10px 0 14px; line-height: 1.6; }
.badge { border-radius: 6px; padding: 2px 8px; background: var(--color-muted, #eef2ff); font-size: 12px; }
code { background: #f4f5f7; padding: 5px 9px; font-weight: 600; letter-spacing: .14em; border-radius: 5px; }
.handoff { margin-top: 18px; padding-top: 14px; border-top: 1px solid var(--color-border, #e5e7eb); }
p { font-size: 13px; }
select { padding: 7px; border-radius: 6px; border: 1px solid #bbc4d0; background: white; font: inherit; max-width: 100%; }
select:focus-visible { outline: 2px solid #4338ca; outline-offset: 2px; }
.error { padding: 9px 12px; background: #fff1f0; border-left: 3px solid #ba3527; margin-bottom: 0; }
</style>
