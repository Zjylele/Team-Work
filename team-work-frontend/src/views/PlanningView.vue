<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Calendar, Collection, Flag, Grid, Plus, Tickets } from '@element-plus/icons-vue'
import { taskApi } from '../api/client'
import { del, get, post, put } from '../api/http'
import { useSessionStore } from '../stores/session'
import { taskReference } from '../utils/taskReference'
import '../styles/project-workspace.css'

type Kind = 'CYCLE' | 'MODULE' | 'MILESTONE'
type Form = {
  kind: Kind
  name: string
  description: string
  startDate: string | null
  endDate: string | null
}
type Entry = { plan: Form & { id: number }; taskIds: number[] }

const tabs = [
  { key: 'CYCLE', label: '迭代', icon: Calendar },
  { key: 'MODULE', label: '模块', icon: Grid },
  { key: 'MILESTONE', label: '里程碑', icon: Flag },
] as const
const taskStatuses = {
  TODO: { label: '待开始', type: 'info' },
  DOING: { label: '进行中', type: 'primary' },
  REVIEW: { label: '待验收', type: 'warning' },
  DONE: { label: '已完成', type: 'success' },
} as const

const route = useRoute()
const session = useSessionStore()
const projectId = computed(() => Number(route.params.projectId))
const endpoint = computed(() => `/api/projects/${projectId.value}/planning`)
const entries = ref<Entry[]>([])
const tasks = ref<Awaited<ReturnType<typeof taskApi.list>>>([])
function completedCount(entry: Entry) {
  return entry.taskIds.filter(id => taskById.value.get(id)?.status === 'DONE').length
}

const taskById = computed(() => new Map(tasks.value.map(task => [task.id, task])))
function linkedTasks(entry: Entry) {
  return entry.taskIds.map(id => ({ id, task: taskById.value.get(id) }))
}
const kind = ref<Kind>('CYCLE')
watch(() => route.query.kind, (value) => {
  if (value === 'CYCLE' || value === 'MODULE' || value === 'MILESTONE') kind.value = value
}, { immediate: true })
const plansByKind = computed(() => ({
  CYCLE: entries.value.filter(entry => entry.plan.kind === 'CYCLE'),
  MODULE: entries.value.filter(entry => entry.plan.kind === 'MODULE'),
  MILESTONE: entries.value.filter(entry => entry.plan.kind === 'MILESTONE'),
}))
const shown = computed(() => plansByKind.value[kind.value])
const kindLabel = computed(() => tabs.find(tab => tab.key === kind.value)?.label)
const linkedTaskCount = computed(() => new Set(entries.value.flatMap(entry => entry.taskIds)).size)
const milestones = computed(() => [...plansByKind.value.MILESTONE]
  .sort((a, b) => (a.plan.endDate || '9999-12-31').localeCompare(b.plan.endDate || '9999-12-31')))
const loading = ref(false)
const error = ref('')
const dialog = ref(false)
const saving = ref(false)
const editingId = ref<number>()
const form = ref<Form>(blank())
const selected = ref<number[]>([])
const checkedDates = ref(false)
const requiresStartDate = computed(() => form.value.kind === 'CYCLE')
const requiresEndDate = computed(() => form.value.kind !== 'MODULE')
const missingStartDate = computed(() => requiresStartDate.value && !form.value.startDate)
const missingEndDate = computed(() => requiresEndDate.value && !form.value.endDate)
const endDateLabel = computed(() => form.value.kind === 'MILESTONE' ? '目标日期' : '结束日期')

function planDates(plan: Form) {
  if (plan.kind === 'MILESTONE') return plan.endDate || '未设目标日期'
  if (!plan.startDate && !plan.endDate) return '未设置排期'
  return `${plan.startDate || '未设开始日期'} 至 ${plan.endDate || '未设结束日期'}`
}

function taskProgress(entry: Entry) {
  return entry.taskIds.length ? Math.round(completedCount(entry) / entry.taskIds.length * 100) : 0
}

function blank(): Form {
  return { kind: 'CYCLE', name: '', description: '', startDate: null, endDate: null }
}

async function load() {
  const id = projectId.value
  loading.value = true
  error.value = ''
  try {
    const [nextEntries, nextTasks] = await Promise.all([get<Entry[]>(endpoint.value), taskApi.list(id)])
    if (id === projectId.value) {
      entries.value = nextEntries
      tasks.value = nextTasks
    }
  } catch (cause) {
    if (id === projectId.value) error.value = cause instanceof Error ? cause.message : '读取项目计划失败'
  } finally {
    if (id === projectId.value) loading.value = false
  }
}

function open(entry?: Entry) {
  editingId.value = entry?.plan.id
  form.value = entry ? { ...entry.plan } : { ...blank(), kind: kind.value }
  selected.value = entry ? [...entry.taskIds] : []
  checkedDates.value = false
  dialog.value = true
}

async function save() {
  if (saving.value || !form.value.name.trim()) return
  checkedDates.value = true
  if (missingStartDate.value || missingEndDate.value) return
  const path = endpoint.value
  saving.value = true
  const payload = {
    ...form.value,
    name: form.value.name.trim(),
    startDate: form.value.startDate || null,
    endDate: form.value.endDate || null,
  }
  try {
    if (editingId.value) {
      await put(`${path}/${editingId.value}`, { form: payload, taskIds: selected.value })
    } else {
      await post(path, { ...payload, taskIds: selected.value })
    }
    if (path !== endpoint.value) return
    dialog.value = false
    await load()
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? cause.message : '保存失败')
  } finally {
    saving.value = false
  }
}

async function remove(entry: Entry) {
  const path = endpoint.value
  try {
    await ElMessageBox.confirm(`确定删除“${entry.plan.name}”？关联任务会保留。`, '删除计划', {
      type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消',
    })
    if (path !== endpoint.value) return
    await del(`${path}/${entry.plan.id}`)
    if (path === endpoint.value) await load()
  } catch (cause) {
    if (cause instanceof Error) ElMessage.error(cause.message)
  }
}

watch(projectId, () => {
  dialog.value = false
  entries.value = []
  tasks.value = []
  void load()
}, { immediate: true })
</script>

<template>
  <section class="project-workspace planning">
    <RouterLink class="back-button" :to="{ name: 'project', params: { projectId } }">返回</RouterLink>
    <header class="pw-header">
      <div>
        <h1>项目计划与迭代总览</h1>
        <p class="pw-muted">按迭代、模块和里程碑查看项目排期与任务进度。</p>
      </div>
      <el-button v-if="session.isCreator" type="primary" :icon="Plus" :disabled="saving || loading" @click="open()">
        新建{{ kindLabel }}
      </el-button>
    </header>
    <div v-loading="loading" class="planning-content">
      <div v-if="!loading && !error" class="pw-stats">
        <div v-for="tab in tabs" :key="tab.key" class="pw-stat plan-stat">
          <small>{{ tab.label }}</small>
          <strong>{{ plansByKind[tab.key].length }}</strong>
          <el-icon class="plan-stat-icon"><component :is="tab.icon" /></el-icon>
        </div>
        <div class="pw-stat plan-stat">
          <small>关联任务</small>
          <strong>{{ linkedTaskCount }}</strong>
          <el-icon class="plan-stat-icon"><Tickets /></el-icon>
        </div>
      </div>
      <div class="planning-grid">
        <section class="pw-panel plan-list" aria-label="计划列表">
          <el-tabs v-model="kind" class="plan-tabs">
            <el-tab-pane v-for="tab in tabs" :key="tab.key" :name="tab.key" :label="tab.label" />
          </el-tabs>
          <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
          <el-empty v-else-if="!loading && !shown.length" :description="'暂无' + kindLabel">
            <el-button v-if="session.isCreator" type="primary" plain :icon="Plus" @click="open()">新建{{ kindLabel }}</el-button>
          </el-empty>
          <article v-for="entry in error ? [] : shown" :key="entry.plan.id" class="plan-entry">
            <header class="plan-row">
              <div>
                <h2>{{ entry.plan.name }}</h2>
                <small class="pw-muted">计划 #{{ entry.plan.id }}</small>
              </div>
              <div v-if="session.isCreator" class="plan-actions">
                <el-button size="small" @click="open(entry)">编辑与分配任务</el-button>
                <el-button size="small" type="danger" plain @click="remove(entry)">删除</el-button>
              </div>
            </header>
            <p v-if="entry.plan.description" class="plan-description">{{ entry.plan.description }}</p>
            <div class="plan-row plan-dates">
              <span class="pw-muted"><el-icon><Calendar /></el-icon> {{ planDates(entry.plan) }}</span>
              <RouterLink v-if="entry.plan.startDate || entry.plan.endDate"
                :to="{ name: 'calendar', query: { projectId, date: entry.plan.startDate || entry.plan.endDate } }">在日历查看</RouterLink>
            </div>
            <div v-if="entry.taskIds.length" class="plan-tasks">
              <div class="plan-row">
                <h3>关联任务</h3>
                <span class="pw-muted">已完成 {{ completedCount(entry) }} / {{ entry.taskIds.length }}</span>
              </div>
              <el-progress :percentage="taskProgress(entry)" :show-text="false" />
              <ul>
                <li v-for="{ id, task } in linkedTasks(entry)" :key="id" class="plan-row">
                  <template v-if="task">
                    <RouterLink :to="{ name: 'task', params: { taskId: id } }">{{ taskReference(id, task.title) }}</RouterLink>
                    <el-tag size="small" :type="taskStatuses[task.status].type">
                      {{ taskStatuses[task.status].label }}
                    </el-tag>
                  </template>
                  <span v-else class="pw-muted">任务 #{{ id }}（不可查看）</span>
                </li>
              </ul>
            </div>
            <p v-else class="plan-no-tasks pw-muted">暂无关联任务</p>
          </article>
        </section>
        <aside class="planning-aside">
          <section class="pw-panel plan-shortcuts">
            <h2>排期视图</h2>
            <RouterLink :to="{ name: 'project-timeline', params: { projectId } }">
              <el-icon><Collection /></el-icon> 甘特图 <span aria-hidden="true">→</span>
            </RouterLink>
            <RouterLink :to="{ name: 'calendar', query: { projectId } }">
              <el-icon><Calendar /></el-icon> 项目日历 <span aria-hidden="true">→</span>
            </RouterLink>
          </section>
          <section v-if="!loading && !error" class="pw-panel plan-milestones">
            <header class="plan-row">
              <h2>里程碑节点</h2>
              <el-button v-if="milestones.length && kind !== 'MILESTONE'" text type="primary" @click="kind = 'MILESTONE'">查看全部</el-button>
            </header>
            <ul v-if="milestones.length">
              <li v-for="entry in milestones" :key="entry.plan.id">
                <el-icon><Flag /></el-icon>
                <div>
                  <RouterLink v-if="entry.plan.endDate" :to="{ name: 'calendar', query: { projectId, date: entry.plan.endDate } }">{{ entry.plan.name }}</RouterLink>
                  <strong v-else>{{ entry.plan.name }}</strong>
                  <small class="pw-muted">{{ planDates(entry.plan) }}</small>
                </div>
              </li>
            </ul>
            <p v-else class="pw-muted">暂无里程碑</p>
          </section>
        </aside>
      </div>
    </div>
    <el-dialog v-model="dialog" :title="(editingId ? '编辑' : '新建') + (tabs.find(tab => tab.key === form.kind)?.label || '计划')" width="min(92vw, 580px)">
      <p v-if="!editingId" class="pw-muted">保存后自动生成计划编号。</p>
      <el-form label-position="top" @submit.prevent="save">
        <el-form-item label="名称" required><el-input v-model="form.name" maxlength="80" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="form.description" type="textarea" maxlength="1000" /></el-form-item>
        <el-form-item v-if="form.kind !== 'MILESTONE'" label="开始日期" :required="requiresStartDate"
          :error="checkedDates && missingStartDate ? '请选择开始日期' : ''">
          <el-date-picker v-model="form.startDate" value-format="YYYY-MM-DD" type="date" />
        </el-form-item>
        <el-form-item :label="endDateLabel" :required="requiresEndDate"
          :error="checkedDates && missingEndDate ? '请选择' + endDateLabel : ''">
          <el-date-picker v-model="form.endDate" value-format="YYYY-MM-DD" type="date" />
        </el-form-item>
        <el-form-item label="关联任务">
          <el-select v-model="selected" class="plan-task-select" aria-label="关联任务" multiple filterable
            placement="top-start" placeholder="按任务编号或标题查找">
            <el-option v-for="task in tasks" :key="task.id" :label="taskReference(task.id, task.title)" :value="task.id" />
          </el-select>
        </el-form-item>
        <el-button type="primary" native-type="submit" :loading="saving" :disabled="!form.name.trim()">保存</el-button>
      </el-form>
    </el-dialog>
  </section>
</template>

<style scoped>
.plan-task-select :deep(.el-select__placeholder > span) {
  color: var(--field-placeholder-color) !important;
}

.planning-content {
  display: grid;
  gap: 20px;
  min-height: 260px;
}

.plan-stat {
  position: relative;
  padding-inline-end: 59px;
}

.plan-stat-icon {
  position: absolute;
  top: 16px;
  inset-inline-end: 16px;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  color: var(--color-primary-text, #4338ca);
  background: var(--el-color-primary-light-9);
  font-size: 17px;
}

.planning-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(240px, 300px);
  align-items: start;
  gap: 20px;
}

.plan-list, .plan-shortcuts, .plan-milestones {
  padding: 18px;
  min-width: 0;
}

.planning-aside {
  display: grid;
  gap: 16px;
  min-width: 0;
}

.planning-grid h2 {
  margin: 0;
  font-size: 16px;
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.plan-entry {
  padding: 17px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 10px;
}

.plan-entry + .plan-entry {
  margin-top: 12px;
}

.plan-row, .plan-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
}

.plan-row {
  justify-content: space-between;
}

.plan-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.plan-description {
  margin: 12px 0 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.plan-dates {
  margin-top: 12px;
  font-size: 13px;
}

.plan-dates span {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.plan-tasks, .plan-no-tasks {
  margin: 14px 0 0;
  padding-top: 13px;
  border-top: 1px solid var(--el-border-color-lighter);
  font-size: 13px;
}

.plan-tasks h3 {
  margin: 0;
  font-size: 13px;
}

.plan-tasks :deep(.el-progress) {
  margin-top: 8px;
}

.plan-tasks ul, .plan-milestones ul {
  margin: 12px 0 0;
  padding: 0;
  list-style: none;
}

.plan-tasks li {
  padding: 7px 0;
}

.plan-tasks li > a {
  flex: 1;
  min-width: 0;
}

.planning-grid a {
  color: var(--color-primary-text, #4338ca);
  text-decoration: none;
  overflow-wrap: anywhere;
}

.planning-grid a:hover {
  text-decoration: underline;
}

.plan-shortcuts a {
  display: grid;
  grid-template-columns: auto 1fr auto;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  margin-top: 10px;
  border-radius: 8px;
  background: var(--el-color-primary-light-9);
}

.plan-milestones li {
  display: flex;
  gap: 10px;
  padding: 10px 0;
  border-top: 1px solid var(--el-border-color-lighter);
}

.plan-milestones li .el-icon {
  margin-top: 3px;
  color: var(--color-primary-text, #4338ca);
}

.plan-milestones li div {
  min-width: 0;
  overflow-wrap: anywhere;
}

.plan-milestones small {
  display: block;
  margin-top: 3px;
}

@media (max-width: 960px) {
  .planning-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .planning-aside {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 550px) {
  .planning-aside {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
