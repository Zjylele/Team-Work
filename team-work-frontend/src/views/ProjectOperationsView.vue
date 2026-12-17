<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Bell, Clock, DataAnalysis, Plus, Search } from '@element-plus/icons-vue'
import { get, post, put } from '../api/http'
import { projectApi, taskApi } from '../api/client'
import type { Project, ProjectMember, Task } from '../api/types'
import { useSessionStore } from '../stores/session'
import '../styles/project-workspace.css'

interface Workflow { approverId: number | null; assignmentReminder: boolean; statusReminder: boolean; dueReminder: boolean }
interface Baseline { id: number; name: string; createdAt: string }
interface Snapshot { taskId: number; title: string; startDate: string | null; dueDate: string | null }
interface Capacity {
  accountId: number
  taskCount: number
  loggedMinutes: number
  capacityMinutes: number
  plannedMinutes: number
  activeContributor?: boolean
}
const route = useRoute()
const session = useSessionStore()
const projectId = computed(() => Number(route.params.projectId))
const base = computed(() => '/api/projects/' + projectId.value)
const workflow = ref<Workflow>()
const members = ref<ProjectMember[]>([])
const baselines = ref<Baseline[]>([])
const snapshot = ref<Snapshot[]>([])
const snapshotError = ref(false)
const currentTasks = ref<Task[]>()
const snapshotLoading = ref(false)
const loading = ref(false)
let snapshotRequest = 0
const selected = ref<number>()
const name = ref('')
const capacity = ref<Capacity[]>()
const dates = ref<[string, string] | null>(null)
const busy = ref(false)
const role = ref<Project['role']>()
const canManage = computed(() => role.value === 'OWNER' || role.value === 'ADMIN')
const reminders = [
  { key: 'assignmentReminder', label: '任务分派', detail: '负责人收到任务分派提醒' },
  { key: 'statusReminder', label: '状态变化', detail: '任务流转时发送站内提醒' },
  { key: 'dueReminder', label: '到期提醒', detail: '任务临近截止日期时发送提醒' },
] as const
const activeReminders = computed(() => reminders.filter(reminder => workflow.value?.[reminder.key]).length)
const totals = computed(() => (capacity.value ?? []).reduce((sum, row) => ({
  planned: sum.planned + row.plannedMinutes,
  logged: sum.logged + row.loggedMinutes,
  activeLogged: sum.activeLogged + (row.activeContributor === false ? 0 : row.loggedMinutes),
  available: sum.available + row.capacityMinutes,
}), { planned: 0, logged: 0, activeLogged: 0, available: 0 }))
const hoursFormatter = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 })
function hours(minutes: number) { return hoursFormatter.format(minutes / 60) + ' h' }
function utilization(logged: number, available: number) { return available > 0 ? Math.round(logged / available * 100) : null }
function dateRange(start: string | null, end: string | null) {
  return start || end ? `${start ?? '未设开始'} 至 ${end ?? '未设截止'}` : '未排期'
}
const snapshotRows = computed(() => {
  // A failed read is not an empty baseline: don't classify every task as new.
  if (snapshotError.value) return []
  const remaining = new Map(currentTasks.value?.map(task => [task.id, task]))
  const rows = snapshot.value.map(item => {
    const current = remaining.get(item.taskId)
    remaining.delete(item.taskId)
    const offset = current?.dueDate && item.dueDate
      ? Math.round((Date.parse(current.dueDate) - Date.parse(item.dueDate)) / 86_400_000)
      : null
    return {
      title: item.title,
      baselineRange: dateRange(item.startDate, item.dueDate),
      currentRange: current ? dateRange(current.startDate, current.dueDate) : currentTasks.value ? '当前任务已不存在' : '当前排期不可用',
      offset,
    }
  })
  for (const task of remaining.values()) {
    rows.push({ title: task.title, baselineRange: '基线后新增', currentRange: dateRange(task.startDate, task.dueDate), offset: null })
  }
  return rows
})
function person(id: number) { return members.value.find(m => m.accountId === id)?.displayName ?? session.members.find(m => m.id === id)?.displayName ?? '#' + id }
function report(error: unknown) { ElMessage.error(error instanceof Error ? error.message : '请求失败') }
async function load() {
  const path = base.value
  loading.value = true
  snapshotRequest++
  snapshotLoading.value = false
  workflow.value = undefined
  role.value = undefined
  members.value = []
  baselines.value = []
  selected.value = undefined
  snapshot.value = []
  currentTasks.value = undefined
  capacity.value = undefined
  dates.value = null
  name.value = ''
  const results = await Promise.allSettled([get<Workflow>(path + '/workflow'), projectApi.members(projectId.value), get<Baseline[]>(path + '/baselines'), projectApi.list()])
  if (path !== base.value) return
  const [rules, roster, saved, projects] = results
  if (rules.status === 'fulfilled') workflow.value = rules.value
  if (roster.status === 'fulfilled') members.value = roster.value
  if (saved.status === 'fulfilled') baselines.value = saved.value
  if (projects.status === 'fulfilled') role.value = projects.value.find(project => project.id === projectId.value)?.role
  results.forEach(result => { if (result.status === 'rejected') report(result.reason) })
  loading.value = false
}
async function act(action: (path: string) => Promise<void>) {
  if (busy.value) return
  busy.value = true
  try { await action(base.value) } catch (error) { report(error) } finally { busy.value = false }
}
function saveWorkflow() {
  if (!canManage.value || !workflow.value) return
  const body = { ...workflow.value }
  return act(async path => {
    await put(path + '/workflow', body)
    if (path === base.value) ElMessage.success('配置已保存')
  })
}
function createBaseline() {
  if (!canManage.value || !name.value.trim()) return
  const body = { name: name.value.trim() }
  return act(async path => {
    const created = await post<Baseline>(path + '/baselines', body)
    if (path !== base.value) return
    baselines.value.unshift(created)
    name.value = ''
    selected.value = created.id
    ElMessage.success('基线已保存')
    await readBaseline(created.id)
  })
}
async function readBaseline(id: number) {
  const path = base.value
  const request = ++snapshotRequest
  snapshotLoading.value = true
  snapshot.value = []
  snapshotError.value = false
  currentTasks.value = undefined
  const [saved, current] = await Promise.allSettled([
    get<Snapshot[]>(path + '/baselines/' + id),
    taskApi.list(projectId.value),
  ])
  if (request !== snapshotRequest || path !== base.value || id !== selected.value) return
  snapshotLoading.value = false
  if (saved.status === 'fulfilled') snapshot.value = saved.value
  else {
    snapshotError.value = true
    report(saved.reason)
  }
  if (current.status === 'fulfilled') currentTasks.value = current.value
  else report(current.reason)
}
function readCapacity() {
  if (!dates.value?.length) return
  const [from, to] = dates.value
  return act(async path => {
    const query = new URLSearchParams({ from, to })
    const rows = await get<Capacity[]>(path + '/capacity?' + query)
    if (path === base.value && dates.value?.[0] === from && dates.value[1] === to) capacity.value = rows
  })
}
watch(projectId, load, { immediate: true })
watch(dates, () => { capacity.value = undefined })
</script>

<template>
  <section v-loading="loading" class="project-workspace project-operations">
    <RouterLink class="back-button" :to="{ name: 'project', params: { projectId } }">返回</RouterLink>
    <header class="pw-header">
      <div>
        <h1>审批、工时与基线</h1>
        <p class="pw-muted">管理任务验收与站内通知，查看成员工时和排期变化。</p>
      </div>
    </header>

    <div class="operations-grid">
      <section class="pw-panel workflow-panel">
        <header class="pw-panel-head operations-heading">
          <el-icon class="operations-icon"><Bell /></el-icon>
          <h2>审批与通知自动化</h2>
        </header>
        <el-form v-if="workflow" label-position="top" :disabled="busy || !canManage">
          <el-form-item label="验收审批人">
            <el-select v-model="workflow.approverId" clearable :value-on-clear="null" placeholder="不启用审批">
              <el-option v-for="member in members.filter(m => m.role !== 'VIEWER')" :key="member.accountId" :value="member.accountId" :label="member.displayName" />
            </el-select>
            <small class="pw-muted">结束任务时，已配置审批人的项目进入待验收，其他项目直接完成。</small>
          </el-form-item>
          <div class="reminder-heading"><h3>站内提醒</h3><span class="pw-muted">已开启 {{ activeReminders }} 项</span></div>
          <div class="reminders">
            <label v-for="reminder in reminders" :key="reminder.key" class="reminder">
              <span><strong>{{ reminder.label }}</strong><small class="pw-muted">{{ reminder.detail }}</small></span>
              <el-switch v-model="workflow[reminder.key]" :aria-label="reminder.label" />
            </label>
          </div>
          <el-button v-if="canManage" type="primary" @click="saveWorkflow">保存配置</el-button>
        </el-form>
        <p v-else-if="!loading" class="pw-muted">暂时无法读取审批配置。</p>
      </section>

      <section class="pw-panel capacity-panel">
        <header class="pw-panel-head operations-heading">
          <el-icon class="operations-icon"><Clock /></el-icon>
          <h2>成员容量与工时分析</h2>
        </header>
        <el-form class="operations-filters" @submit.prevent="readCapacity">
          <el-date-picker v-model="dates" type="daterange" value-format="YYYY-MM-DD" range-separator="至"
            start-placeholder="开始日期" end-placeholder="结束日期" aria-label="工时统计日期" />
          <el-button :icon="Search" type="primary" native-type="submit" :disabled="busy || !dates">查询</el-button>
        </el-form>
        <p class="pw-muted capacity-note">实际工时包含所选区间内的全部登记，退队后仍保留。可用容量按当前可参与成员每个工作日 8 小时计算，团队饱和度只计这些成员的工时。计划工时统计其与区间重叠任务的完整估算。</p>
        <template v-if="capacity?.length">
          <div class="pw-stats capacity-stats">
            <div class="pw-stat"><small>计划工时</small><strong>{{ hours(totals.planned) }}</strong></div>
            <div class="pw-stat"><small>实际工时</small><strong>{{ hours(totals.logged) }}</strong></div>
            <div class="pw-stat"><small>团队饱和度</small><strong>{{ totals.available > 0 ? utilization(totals.activeLogged, totals.available) + '%' : '—' }}</strong><small>可用 {{ hours(totals.available) }}</small></div>
          </div>
          <el-table :data="capacity">
            <el-table-column label="成员" min-width="108">
              <template #default="{ row }">
                <div>{{ person(row.accountId) }}</div>
                <small v-if="row.activeContributor === false" class="pw-muted">仅计历史工时</small>
              </template>
            </el-table-column>
            <el-table-column label="任务数" prop="taskCount" width="72" />
            <el-table-column label="计划" min-width="73"><template #default="{ row }">{{ hours(row.plannedMinutes) }}</template></el-table-column>
            <el-table-column label="实际 / 可用" min-width="126"><template #default="{ row }">{{ hours(row.loggedMinutes) }} / {{ hours(row.capacityMinutes) }}</template></el-table-column>
            <el-table-column label="饱和度" min-width="136">
              <template #default="{ row }">
                <div v-if="row.capacityMinutes > 0" class="load-cell">
                  <el-progress :percentage="Math.min(utilization(row.loggedMinutes, row.capacityMinutes) ?? 0, 100)"
                    :status="row.loggedMinutes > row.capacityMinutes ? 'exception' : undefined" :show-text="false" :stroke-width="6" />
                  <span>{{ utilization(row.loggedMinutes, row.capacityMinutes) }}%</span>
                </div>
                <span v-else class="pw-muted">—</span>
              </template>
            </el-table-column>
          </el-table>
        </template>
        <div v-else class="operations-empty pw-muted">
          {{ capacity ? '所选日期内暂无成员容量数据' : '选择日期范围，查询工时与成员负载。' }}
        </div>
      </section>
    </div>

    <section class="pw-panel baseline-panel" aria-labelledby="baseline-title">
      <header class="pw-panel-head operations-heading">
        <el-icon class="operations-icon"><DataAnalysis /></el-icon>
        <div><h2 id="baseline-title">排期基线快照对比</h2><p class="pw-muted">查看保存时的排期，并与当前任务的截止日期比较。</p></div>
      </header>
      <div class="baseline-controls">
        <el-select v-model="selected" placeholder="选择基线查看任务快照" aria-label="选择基线" @change="readBaseline">
          <el-option v-for="item in baselines" :key="item.id" :value="item.id" :label="item.name + ' · ' + item.createdAt?.replace('T', ' ').slice(0, 16)" />
        </el-select>
        <el-form v-if="canManage" class="operations-filters" @submit.prevent="createBaseline">
          <el-input v-model="name" maxlength="100" aria-label="基线名称" placeholder="输入基线名称" />
          <el-button :icon="Plus" type="primary" native-type="submit" :disabled="busy || !name.trim()">保存当前排期</el-button>
        </el-form>
      </div>
      <el-table v-if="selected" v-loading="snapshotLoading" :data="snapshotRows"
        :empty-text="snapshotError ? '基线读取失败' : '该基线没有任务'">
        <el-table-column label="任务" prop="title" min-width="134" />
        <el-table-column label="基线计划区间" prop="baselineRange" min-width="195" />
        <el-table-column label="当前计划区间" prop="currentRange" min-width="195" />
        <el-table-column label="截止日期偏差" min-width="110">
          <template #default="{ row }">
            <el-tag v-if="row.offset !== null" :type="row.offset > 0 ? 'danger' : row.offset < 0 ? 'success' : 'info'" effect="light">
              {{ row.offset > 0 ? '延后 ' + row.offset + ' 天' : row.offset < 0 ? '提前 ' + Math.abs(row.offset) + ' 天' : '与基线一致' }}
            </el-tag>
            <span v-else class="pw-muted">—</span>
          </template>
        </el-table-column>
      </el-table>
      <div v-else class="operations-empty pw-muted">{{ baselines.length ? '选择一条基线以查看排期对比。' : '暂无排期基线' }}</div>
    </section>
  </section>
</template>

<style scoped>
.operations-grid {
  display: grid;
  grid-template-columns: minmax(245px, 1fr) minmax(0, 2fr);
  gap: 16px;
  align-items: start;
}
.project-operations .pw-panel { padding: clamp(14px, 2vw, 24px); }
.project-operations .operations-heading { justify-content: flex-start; gap: 12px; margin-bottom: 18px; }
.operations-heading h2, .operations-heading p { margin: 0; }
.operations-heading p { margin-top: 3px; }
.operations-icon {
  flex: 0 0 40px;
  width: 40px;
  height: 40px;
  border-radius: 10px;
  font-size: 20px;
  color: var(--color-primary-text, #4338ca);
  background: var(--color-muted, #eef2ff);
}
.reminder-heading, .reminder, .operations-filters, .baseline-controls, .load-cell {
  display: flex;
  align-items: center;
  gap: 12px;
}
.reminder-heading, .reminder, .baseline-controls { justify-content: space-between; }
.reminder-heading h3 { font-size: 14px; margin: 0; }
.reminders { display: grid; gap: 8px; margin: 10px 0 18px; }
.reminder {
  padding: 10px 12px;
  border: 1px solid var(--color-border, #e2e8f0);
  border-radius: 8px;
  font-size: 13px;
}
.reminder small { display: block; margin-top: 3px; font-size: 12px; }
.operations-filters { flex-wrap: wrap; }
.operations-filters :deep(.el-date-editor) { width: 295px; max-width: 100%; }
.capacity-note { font-size: 12px; line-height: 1.65; margin: 10px 0 16px; }
.project-operations .capacity-stats { grid-template-columns: repeat(3, minmax(0, 1fr)); margin: 0 0 16px; }
.load-cell { gap: 6px; }
.load-cell :deep(.el-progress) { flex: 1; min-width: 44px; }
.operations-empty {
  padding: 25px 12px;
  text-align: center;
  font-size: 13px;
  border: 1px dashed var(--color-border, #e2e8f0);
  border-radius: 8px;
}
.baseline-controls { flex-wrap: wrap; margin-bottom: 16px; }
.baseline-controls > :deep(.el-select) { width: min(100%, 360px); }
.baseline-controls .operations-filters :deep(.el-input) { width: min(100%, 220px); }

@media (max-width: 1120px) {
  .operations-grid { grid-template-columns: minmax(0, 1fr); }
}
@media (max-width: 500px) {
  .project-operations .capacity-stats { grid-template-columns: minmax(0, 1fr); }
}
</style>
