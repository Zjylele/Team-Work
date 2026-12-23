<script setup lang="ts">
import { ArrowLeft, CircleCheck, Document, List, Plus, User, Warning } from '@element-plus/icons-vue'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import { draftsApi, type Draft, type DraftData, type DraftOptions, type DraftPolicy, type DraftPreview } from '../../api/agentDrafts'
import { ApiError } from '../../api/http'

const route = useRoute()
const router = useRouter()
const draft = ref<Draft | null>(null)
const data = ref<DraftData | null>(null)
const records = ref<Draft[]>([])
const policy = ref<DraftPolicy>()
const options = ref<DraftOptions>({ members: [], templates: [] })
const projection = ref<DraftPreview | null>(null)
const projectedData = ref('')
const notice = ref('')
const error = ref('')
const selectedTasks = ref<string[]>([])
const bulkOwner = ref<number | null>(null)
const differences = ref<string[]>([])
function changeTaskOwner(task: DraftData['tasks'][number]) {
  task.ownerName = options.value.members.find(member => member.id === task.ownerId)?.name || ''
  task.source = '用户指定'
}
function invalidDue(value: string) {
  if (!value) return false
  if (!/^[1-9]\d{3}-\d{2}-\d{2}$/.test(value)) return true
  const date = new Date(value + 'T00:00:00Z')
  return Number.isNaN(date.getTime()) || date.toISOString().slice(0, 10) !== value
}
function setDeadline(task: DraftData['tasks'][number], value: string) {
  task.due = value
  task.source = '用户指定'
}
function assignSelected() {
  const member = options.value.members.find(item => item.id === bulkOwner.value)
  if (!member || !data.value) return
  for (const task of data.value.tasks) {
    if (!selectedTasks.value.includes(task.id)) continue
    task.ownerId = member.id
    task.ownerName = member.name
    task.source = '用户指定'
  }
  selectedTasks.value = []
}
const tab = ref('project')
const busy = ref(false)
const confirmPending = ref(false)
const requestIds = new Map<string, string>()
const text = ref('')
const file = ref<File>()
const synthetic = ref(false)
const listLoading = ref(false)
const sample = '项目：校园社团活动平台\n目标：验证校园活动报名流程。\n交付物：活动报名页面与验收清单。\n验收条件：测试成员能完成报名和取消报名。\n阶段：开发\n任务：实现报名页面\n阶段：验收\n任务：验证报名流程'
const status = { GENERATING: '生成中', FAILED: '生成未完成', EDITING: '待确认', SUBMITTED: '已创建' }
const draftId = computed(() => typeof route.query.draft === 'string' ? route.query.draft : '')
const snapshot = computed(() => JSON.stringify(data.value))
const dirty = computed(() => snapshot.value !== JSON.stringify(draft.value?.data ?? null))
const preview = computed(() => dirty.value
  ? (projectedData.value === snapshot.value ? projection.value : null)
  : draft.value?.preview)
const writable = computed(() => policy.value?.enabled && draft.value?.status === 'EDITING')
const owners = computed(() => {
  const counts = new Map<number, { id: number; name: string; count: number }>()
  for (const task of data.value?.tasks ?? []) {
    if (task.ownerId === null) continue
    const previous = counts.get(task.ownerId)
    counts.set(task.ownerId, { id: task.ownerId, name: task.ownerName || options.value.members.find(member => member.id === task.ownerId)?.name || '#' + task.ownerId, count: (previous?.count ?? 0) + 1 })
  }
  return [...counts.values()]
})
let poll: ReturnType<typeof setTimeout> | undefined
let loadGeneration = 0
function accept(value: Draft | null) {
  selectedTasks.value = []
  bulkOwner.value = null
  differences.value = []
  draft.value = value
  data.value = value?.data ? JSON.parse(JSON.stringify(value.data)) as DraftData : null
  projection.value = null
  projectedData.value = ''
  confirmPending.value = false
}
function report(cause: unknown) {
  const current = draft.value
  if (cause instanceof ApiError && cause.status === 409 && current) {
    void draftsApi.read(current.id).then(latest => {
      if (draft.value !== current || !latest.data || latest.version === current.version) return
      const labels: Record<keyof DraftData, string> = {
        name: '项目名称', visibility: '可见性', templateId: '模板', goal: '目标', deliverables: '交付物',
        acceptance: '验收条件', skipBrief: '立项说明选项', stages: '阶段', tasks: '任务', plans: '计划',
        notes: '补充说明', removed: '移除清单', extractionWarning: '材料提取提示',
      }
      differences.value = (Object.keys(labels) as (keyof DraftData)[])
        .filter(key => JSON.stringify(current.data?.[key]) !== JSON.stringify(latest.data?.[key]))
        .map(key => labels[key] + ' · 服务器版本 ' + latest.version + '\n' + JSON.stringify(latest.data?.[key], null, 2))
    }).catch(() => { /* Keep the local edits and original conflict message. */ })
  }
  error.value = cause instanceof ApiError && cause.status === 409
    ? cause.message + '。可先复制未保存的编辑，再读取最新版本继续核对。'
    : cause instanceof Error ? cause.message : '请求失败，请重试。'
}
async function refreshList() {
  listLoading.value = true
  try { records.value = await draftsApi.list() }
  finally { listLoading.value = false }
}
async function load(id: string, generation = loadGeneration, polling = false) {
  clearTimeout(poll)
  const result = await draftsApi.read(id)
  if (generation !== loadGeneration || id !== draftId.value) return
  if (polling && (busy.value || result.version < (draft.value?.version ?? 0))) {
    if (draft.value?.status === 'GENERATING') schedulePoll(id, generation)
    return
  }
  accept(result)
  if (result.status === 'GENERATING') schedulePoll(id, generation)
}
function schedulePoll(id: string, generation: number) {
  poll = setTimeout(async () => {
    if (generation !== loadGeneration) return
    if (busy.value) {
      schedulePoll(id, generation)
      return
    }
    try { await load(id, generation, true); if (generation === loadGeneration && !busy.value) error.value = '' }
    catch (cause) { report(cause) }
  }, 1800)
}
watch(draftId, async id => {
  const generation = ++loadGeneration
  clearTimeout(poll)
  accept(null)
  tab.value = 'project'
  error.value = ''
  notice.value = ''
  try { if (id) await load(id, generation); else await refreshList() }
  catch (cause) { if (generation === loadGeneration) report(cause) }
}, { immediate: true })
draftsApi.policy().then(value => {
  policy.value = value
  if (value.enabled) return draftsApi.options().then(result => { options.value = result })
}).catch(report)
onBeforeUnmount(() => { ++loadGeneration; clearTimeout(poll) })
const canLeave = () => !dirty.value || window.confirm('离开后，本页未保存的编辑将会丢失。继续吗？')
onBeforeRouteLeave(canLeave)
onBeforeRouteUpdate((to, from) => to.query.draft === from.query.draft || canLeave())

function newId() {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

async function run(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try { await action() } catch (cause) { report(cause) } finally { busy.value = false }
}
function inputFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0]
  synthetic.value = false
}
function create() {
  if (!policy.value?.enabled || (!policy.value.approved && !synthetic.value) || (!file.value && !text.value.trim())) return
  if (file.value && file.value.size > 10 * 1024 * 1024) {
    error.value = '单文件最多 10 MB，请拆分或粘贴正文。'
    return
  }
  const body = new FormData()
  if (file.value) body.append('file', file.value)
  else body.append('text', text.value.trim())
  if (synthetic.value) body.append('synthetic', 'true')
  return run(async () => {
    const created = await draftsApi.create(body)
    file.value = undefined
    text.value = ''
    synthetic.value = false
    await router.push({ name: 'agent-draft', query: { draft: created.id } })
  })
}
function reload() {
  if (dirty.value && !window.confirm('读取最新版本会丢弃当前未保存的编辑，继续吗？')) return
  return run(async () => {
    await load(draftId.value)
    if (policy.value?.enabled) options.value = await draftsApi.options()
  })
}
function save() {
  return run(async () => {
    if (!draft.value || !data.value) return
    accept(await draftsApi.save(draft.value.id, draft.value.version, data.value))
    notice.value = '已保存草稿和对应的提交预览。'
  })
}
function checkPreview() {
  return run(async () => {
    if (!draft.value || !data.value) return
    const input = snapshot.value
    projection.value = await draftsApi.preview(draft.value.id, draft.value.version, data.value)
    projectedData.value = input
  })
}
function confirmDraft() {
  return run(async () => {
    const current = draft.value
    if (!current || dirty.value || !preview.value || preview.value.blockers.length) return
    const question = current.data?.extractionWarning
      ? `${current.data.extractionWarning}\n\n确认仅按当前预览创建项目及相关记录吗？`
      : '按当前保存版本创建项目及预览中的业务记录？'
    if (!window.confirm(question)) return
    confirmPending.value = true
    try {
      const key = current.id + '/' + current.version
      const requestId = requestIds.get(key) ?? newId()
      requestIds.set(key, requestId)
      accept(await draftsApi.confirm(current.id, current.version, requestId))
    } catch (cause) {
      try { await load(current.id) } catch { /* Keep confirmation locked until a successful read. */ }
      if (draft.value?.status !== 'SUBMITTED') throw cause
    }
  })
}
function changeGeneration(action: 'stop' | 'retry') {
  return run(async () => {
    const current = draft.value
    if (!current) return
    accept(await draftsApi.changeGeneration(current.id, current.version, action))
    if (draft.value?.status === 'GENERATING') schedulePoll(current.id, loadGeneration)
    else clearTimeout(poll)
  })
}
function discard() {
  return run(async () => {
    const current = draft.value
    if (!current || !window.confirm('放弃这份草案并清除其服务端记录？')) return
    await draftsApi.discard(current.id, current.version)
    accept(null)
    await router.replace({ name: 'agent-draft' })
  })
}
function mergeTemplate() {
  const current = data.value
  if (!current) return
  const stages = options.value.templates.find(template => template.id === current.templateId)?.stages ?? []
  current.stages = [...new Set([...stages, ...current.stages])]
}
function renameStage(index: number, event: Event) {
  const current = data.value
  if (!current) return
  const old = current.stages[index]
  const next = (event.target as HTMLInputElement).value.trim()
  if (old === next) return
  for (const task of current.tasks) if (task.stage === old) task.stage = next
  current.stages[index] = next
}
function removeStage(index: number) {
  const current = data.value
  if (!current || current.tasks.some(task => task.stage === current.stages[index])) return
  current.stages.splice(index, 1)
}
function addTask() {
  data.value?.tasks.push({ id: newId(), title: '', stage: '', ownerId: null, ownerName: '', due: '', source: '手工补充', evidence: '', dependency: '' })
}
function removeTask(id: string) {
  const current = data.value
  const task = current?.tasks.find(item => item.id === id)
  if (!current || !task) return
  const links = current.plans.filter(plan => plan.taskIds.includes(id))
  if (links.length && !window.confirm('移除任务会同时解除这些计划关联：' + links.map(plan => plan.name || '未命名计划').join('、'))) return
  current.removed.push(task.title || id)
  current.tasks = current.tasks.filter(item => item.id !== id)
  selectedTasks.value = selectedTasks.value.filter(taskId => taskId !== id)
  for (const plan of links) plan.taskIds = plan.taskIds.filter(taskId => taskId !== id)
}
function addPlan() {
  data.value?.plans.push({ id: newId(), type: 'MILESTONE', name: '', start: '', end: '', taskIds: [] })
}
function changePlanEnd(plan: DraftData['plans'][number], nextDate: string) {
  const previousDate = plan.end
  if (plan.type === 'MILESTONE') {
    const date = /(?<!\d)(\d{4}-\d{2}-\d{2})(?!\d)/.source
    const dateOrRange = `${date}(?:\\s*(?:至|到|[-~～—])\\s*${date})?`
    const dateLabel = new RegExp(`[（(]\\s*${dateOrRange}\\s*[）)]|${dateOrRange}`, 'g')
    const name = plan.name.replace(dateLabel, (label, bracketFirst, bracketLast, bareFirst, bareLast) => {
      const first = bracketFirst ?? bareFirst
      const last = bracketLast ?? bareLast
      const matches = last ? first === plan.start && last === previousDate : first === previousDate
      return matches ? '' : label
    })
    if (name !== plan.name) plan.name = name.replace(/^[：:，,；;|~～\s]+|[：:，,；;|~～\s]+$/g, '')
    plan.start = ''
  }
  plan.end = nextDate
}
</script>

<template>
  <div class="v2-page draft-page agent-surface">
    <nav class="draft-nav" aria-label="草案导航">
      <RouterLink class="back" to="/projects"><el-icon aria-hidden="true"><ArrowLeft /></el-icon>返回项目列表</RouterLink>
      <RouterLink v-if="draftId" class="back" :to="{ name: 'agent-draft' }">最近草案与回执</RouterLink>
    </nav>
    <header class="v2-page-header draft-header">
      <div class="draft-heading">
        <div class="draft-title">
          <h1 class="v2-title">从文档建项目</h1>
          <span v-if="draft" class="badge">{{ status[draft.status] }} · 版本 {{ draft.version }}</span>
        </div>
        <p v-if="data?.name" class="v2-subtitle">{{ data.name }}</p>
      </div>
      <div v-if="draft" class="actions">
        <el-button text :disabled="busy" @click="reload">读取最新版本</el-button>
        <el-button v-if="draft.status !== 'SUBMITTED'" text :disabled="busy || confirmPending" @click="discard">放弃草案</el-button>
        <el-button v-if="writable" :disabled="busy || confirmPending" @click="save">保存草稿</el-button>
        <el-button v-if="writable" type="primary" :disabled="busy || confirmPending || dirty || !preview || !!preview.blockers.length" @click="confirmDraft">确认并创建</el-button>
      </div>
    </header>
    <p v-if="error" role="alert" class="check blocked">{{ error }}</p>
    <details v-if="differences.length"><summary>查看其他窗口保存的变更（保留本页编辑）</summary>
      <pre v-for="change in differences" :key="change">{{ change }}</pre>
    </details>
    <p v-if="notice" role="status" class="check complete">{{ notice }}</p>

    <div v-if="!draftId" class="workspace intake-workspace">
      <form v-if="policy?.enabled" class="panel intake" @submit.prevent="create">
        <h2>添加立项材料</h2>
        <div class="intake-fields">
          <div class="file-field">
            <label for="draft-file">上传文件</label>
            <p id="draft-file-limits" class="hint">支持 TXT、Markdown、DOCX 和带文字层的 PDF，单文件最多 10 MB。</p>
            <input id="draft-file" type="file" accept=".txt,.md,.markdown,.docx,.pdf" :disabled="busy" aria-describedby="draft-file-limits" @change="inputFile" />
          </div>
          <label>或粘贴材料
            <textarea v-model="text" @input="synthetic = false" rows="7" maxlength="40000" :disabled="busy || !!file" aria-describedby="draft-text-limit"></textarea>
          </label>
          <small id="draft-text-limit">粘贴正文最多 40,000 字符</small>
        </div>
        <p class="check intake-policy">{{ policy.external ? '材料会发送至部署配置的外部模型处理。' : '立项材料在本地处理。' }}
          草案保留 {{ policy.draftDays }} 天，创建回执保留 {{ policy.receiptDays }} 天。
          {{ policy.approved ? '请仅提交获准处理的资料。' : '当前仅开放合成材料试用。' }}</p>
        <label v-if="!policy.approved"><input v-model="synthetic" type="checkbox" /> 我确认材料为合成样本</label>
        <div class="actions intake-actions">
          <el-button :disabled="busy || !!file" @click="text = sample; synthetic = false">填入合成示例</el-button>
          <el-button native-type="submit" type="primary" :loading="busy" :disabled="(!file && !text.trim()) || (!policy.approved && !synthetic)">生成草案</el-button>
        </div>
      </form>
      <p v-else-if="policy" class="panel hint">当前入口已关闭，仍可查看保留期内的创建回执。</p>
      <section class="panel draft-history">
        <h2>最近草案与回执</h2>
        <p v-if="listLoading" class="hint" role="status">正在读取最近记录…</p>
        <p v-else-if="!records.length && !error" class="hint">暂无可恢复的草案或回执。</p>
        <ul v-else class="history-list">
          <li v-for="record in records" :key="record.id">
            <RouterLink :to="{ name: 'agent-draft', query: { draft: record.id } }">
              <span>{{ record.data?.name || '文档立项草案' }}</span>
              <small>{{ status[record.status] }} · {{ new Date(record.updatedAt).toLocaleString() }}</small>
            </RouterLink>
          </li>
        </ul>
      </section>
    </div>

    <template v-else>
      <section v-if="draft?.receipt" class="panel">
        <h2>创建回执</h2>
        <RouterLink :to="{ name: 'project', params: { projectId: draft.receipt.projectId } }">打开项目</RouterLink>
        <p>{{ draft.receipt.taskIds.length }} 项任务 · {{ draft.receipt.membersAdded }} 位新增成员 · {{ draft.receipt.plansAdded }} 项计划 · {{ draft.receipt.documentIds.length }} 份文档</p>
        <p v-if="draft.receipt.plansAdded"><RouterLink :to="{ name: 'project-planning', params: { projectId: draft.receipt.projectId } }">查看项目计划</RouterLink></p>
        <p v-if="draft.receipt.documentIds.length"><RouterLink :to="{ name: 'project-pages', params: { projectId: draft.receipt.projectId } }">查看站内文档</RouterLink></p>
        <ul><li v-for="id in draft.receipt.taskIds" :key="id"><RouterLink :to="{ name: 'task', params: { taskId: id } }">任务 #{{ id }}</RouterLink></li></ul>
      </section>
      <section v-else-if="draft?.status === 'GENERATING' || draft?.status === 'FAILED'" class="panel">
        <h2>{{ status[draft.status] }}</h2>
        <p role="status">{{ draft.message || (draft.status === 'GENERATING' ? '正在生成草案，可以离开并从最近记录恢复。' : '可重试生成或提交新的材料。') }}</p>
        <el-button v-if="draft.status === 'GENERATING'" :disabled="busy" @click="changeGeneration('stop')">停止生成</el-button>
        <el-button v-if="policy?.enabled && draft.status === 'FAILED'" :disabled="busy" @click="changeGeneration('retry')">重试生成</el-button>
        <el-button v-if="policy?.enabled && draft.status === 'FAILED' && data" :disabled="busy" @click="save">转为手动编辑</el-button>
      </section>
      <template v-else-if="data && draft">
        <div class="summary" aria-label="草案概览">
          <section class="panel">
            <h2><el-icon aria-hidden="true"><Document /></el-icon>项目</h2>
            <strong>{{ data.name || '未命名项目' }}</strong>
            <small>{{ data.visibility === 'PRIVATE' ? '私有项目' : '团队可见' }} · {{ options.templates.find(template => template.id === data?.templateId)?.name || '无模板' }}</small>
          </section>
          <section class="panel">
            <h2><el-icon aria-hidden="true"><User /></el-icon>任务分工</h2>
            <strong>{{ owners.length }} 人</strong>
            <small v-for="owner in owners" :key="owner.id">{{ owner.name }} · {{ owner.count }} 项任务</small>
          </section>
          <section class="panel">
            <h2><el-icon aria-hidden="true"><List /></el-icon>任务与计划</h2>
            <strong>{{ data.tasks.length }} 项任务</strong>
            <small>{{ data.plans.length }} 项计划</small>
            <small v-for="plan in data.plans.filter(item => item.end).slice(0, 3)" :key="plan.id">{{ plan.name || '关键日期' }} · {{ plan.end }}</small>
          </section>
          <section class="panel" :class="{ 'summary-blocked': preview?.blockers.length }">
            <h2><el-icon aria-hidden="true"><Warning v-if="preview?.blockers.length" /><CircleCheck v-else-if="preview" /><List v-else /></el-icon>提交阻塞项</h2>
            <strong>{{ preview ? preview.blockers.length + ' 项' : '待刷新预览' }}</strong>
            <small>{{ dirty ? '编辑尚未保存' : '当前保存版本' }}</small>
          </section>
        </div>
        <div class="workspace">
          <section class="panel editor">
            <h2>草案编辑</h2>
            <fieldset :disabled="busy || !writable || confirmPending">
              <el-tabs v-model="tab" aria-label="草稿内容">
                <el-tab-pane label="项目与阶段" name="project">
                  <div class="form-grid">
                    <label class="full-width">项目名称<input v-model="data.name" /></label>
                    <label>项目可见性<select v-model="data.visibility"><option value="SHARED">团队可见</option><option value="PRIVATE">私有项目</option></select></label>
                    <label>项目模板<select v-model="data.templateId" @change="mergeTemplate"><option :value="null">无模板</option><option v-if="data.templateId && !options.templates.some(item => item.id === data?.templateId)" :value="data.templateId">当前模板不可用</option><option v-for="item in options.templates" :key="item.id" :value="item.id">{{ item.name }}</option></select></label>
                    <label class="full-width">项目目标<textarea v-model="data.goal" maxlength="1000"></textarea></label>
                    <label>本期交付物<textarea v-model="data.deliverables" maxlength="1000"></textarea></label>
                    <label>验收条件<textarea v-model="data.acceptance" maxlength="1000"></textarea></label>
                    <label class="full-width"><input v-model="data.skipBrief" type="checkbox" /> 跳过生成《立项说明》</label>
                  </div>
                  <h3 class="form-heading">项目阶段</h3>
                  <div v-for="(stage, index) in data.stages" :key="index" class="actions stage-row">
                    <input :value="stage" :aria-label="'阶段 ' + (index + 1)" @change="renameStage(index, $event)" />
                    <el-button :disabled="data.tasks.some(task => task.stage === stage)" @click="removeStage(index)">移除阶段</el-button>
                  </div>
                  <p class="hint">移除阶段前，先迁移或移除该阶段的任务。</p>
                  <el-button @click="data.stages.push('新阶段')">添加阶段</el-button>
                </el-tab-pane>
                <el-tab-pane :label="'任务草案 (' + data.tasks.length + ')'" name="tasks">
                  <div v-if="writable" class="actions task-tools">
                    <el-button @click="selectedTasks = data.tasks.filter(t => !t.ownerId).map(t => t.id)">选中待分配任务</el-button>
                    <div class="actions bulk-tools">
                      <select v-model="bulkOwner" aria-label="批量指定负责人">
                        <option :value="null">选择负责人</option>
                        <option v-for="m in options.members" :key="m.id" :value="m.id">{{ m.name }} · #{{ m.id }}</option>
                      </select>
                      <el-button :disabled="!bulkOwner || !selectedTasks.length" @click="assignSelected">批量分配（{{ selectedTasks.length }}）</el-button>
                    </div>
                  </div>
                  <div v-if="data.tasks.length" class="table-wrap">
                    <table role="table" aria-label="任务草案">
                      <thead role="rowgroup">
                        <tr role="row">
                          <th role="columnheader" scope="col">任务</th>
                          <th role="columnheader" scope="col">阶段</th>
                          <th role="columnheader" scope="col">负责人</th>
                          <th role="columnheader" scope="col">截止日期</th>
                          <th role="columnheader" scope="col">依赖</th>
                          <th role="columnheader" scope="col">来源与依据</th>
                          <th role="columnheader" scope="col">操作</th>
                        </tr>
                      </thead>
                      <tbody role="rowgroup">
                        <tr v-for="task in data.tasks" :key="task.id" role="row" :class="{ 'task-incomplete': !task.title.trim() || !task.stage || !task.ownerId }">
                          <td role="cell" class="task-title">
                            <span class="task-label" aria-hidden="true">任务</span>
                            <div class="task-title-field">
                              <input v-if="writable" v-model="selectedTasks" type="checkbox" :value="task.id" :aria-label="'选择任务 ' + task.title" />
                              <input v-model="task.title" aria-label="任务名称" />
                            </div>
                          </td>
                          <td role="cell" class="task-stage"><span class="task-label" aria-hidden="true">阶段</span><select v-model="task.stage" aria-label="阶段"><option value="">待选</option><option v-if="task.stage && !data.stages.includes(task.stage)" :value="task.stage">{{ task.stage }}（待核对）</option><option v-for="stage in data.stages" :key="stage">{{ stage }}</option></select></td>
                          <td role="cell" class="task-owner"><span class="task-label" aria-hidden="true">负责人</span><select v-model="task.ownerId" aria-label="负责人" @change="changeTaskOwner(task)">
                            <option :value="null">待分配</option><option v-if="task.ownerId && !options.members.some(member => member.id === task.ownerId)" :value="task.ownerId">{{ task.ownerName || task.ownerId }}（待核对）</option><option v-for="member in options.members" :key="member.id" :value="member.id">{{ member.name }} · #{{ member.id }}</option>
                          </select><small v-if="!task.ownerId && task.ownerName">{{ task.ownerName }}（材料提及）</small></td>
                          <td role="cell" class="task-date">
                            <span class="task-label" aria-hidden="true">截止日期</span>
                            <input type="date" aria-label="截止日期" :aria-invalid="invalidDue(task.due)"
                              :value="invalidDue(task.due) ? '' : task.due"
                              @change="setDeadline(task, ($event.target as HTMLInputElement).value)" />
                            <div v-if="invalidDue(task.due)" class="check caution date-warning">
                              无法识别「{{ task.due }}」，请重新选择日期。
                              <el-button size="small" @click="setDeadline(task, '')">不设截止日期</el-button>
                            </div>
                          </td>
                          <td role="cell" class="task-dependency"><span class="task-label" aria-hidden="true">依赖</span><input v-model="task.dependency" aria-label="任务依赖" /></td>
                          <td role="cell" class="task-source"><span class="task-label" aria-hidden="true">来源与依据</span><span class="badge">{{ task.source }}</span><small v-if="task.evidence" class="task-evidence">{{ task.evidence }}</small></td>
                          <td role="cell" class="task-remove"><el-button text size="small" @click="removeTask(task.id)">移除</el-button></td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                  <p v-else class="check hint">暂无任务草案。</p>
                  <el-button class="section-action" :icon="Plus" @click="addTask">补充任务</el-button>
                  <p v-if="data.removed.length" class="hint">已移除任务：{{ data.removed.join('、') }}</p>
                </el-tab-pane>
                <el-tab-pane label="计划与关联" name="plans">
                  <section v-for="(plan, index) in data.plans" :key="plan.id" class="form-grid plan-card">
                    <label>计划类型<select v-model="plan.type"><option value="CYCLE">迭代</option><option value="MODULE">模块</option><option value="MILESTONE">里程碑</option></select></label>
                    <label>名称<input v-model="plan.name" /></label>
                    <label v-if="plan.type !== 'MILESTONE'">开始日期<input v-model="plan.start" type="date" /></label>
                    <label>{{ plan.type === 'MILESTONE' ? '目标日期' : '结束日期' }}<input :value="plan.end" type="date" @change="changePlanEnd(plan, ($event.target as HTMLInputElement).value)" /></label>
                    <div v-if="plan.type === 'MILESTONE' && plan.start && plan.start !== plan.end" class="check caution full-width">
                      原开始日期为 {{ plan.start }}。里程碑只需要一个日期，请重新选择目标日期或采用当前值。
                      <el-button v-if="plan.end" size="small" @click="changePlanEnd(plan, plan.end)">采用当前目标日期</el-button>
                    </div>
                    <label class="full-width">关联任务<select v-model="plan.taskIds" multiple><option v-for="task in data.tasks" :key="task.id" :value="task.id">{{ task.title || '未命名任务' }}</option></select></label>
                    <div class="full-width actions"><el-button text @click="data.plans.splice(index, 1)">移除计划</el-button></div>
                  </section>
                  <el-button class="section-action" :icon="Plus" @click="addPlan">添加计划</el-button>
                  <label>执行计划书补充说明<textarea v-model="data.notes" rows="4"></textarea></label>
                </el-tab-pane>
                <el-tab-pane label="站内文档" name="documents" class="document-preview">
                  <h2>《项目执行计划书》</h2>
                  <pre>{{ preview?.planText || '请刷新预览或保存草稿。' }}</pre>
                  <h2>《立项说明》</h2>
                  <pre>{{ preview?.briefText || '当前预览没有立项说明。' }}</pre>
                </el-tab-pane>
              </el-tabs>
            </fieldset>
          </section>
          <aside class="review-sidebar">
            <section class="panel">
              <h2>提交前核对</h2>
              <div v-if="dirty" class="review-actions">
                <p class="hint">确认前请先保存编辑。</p>
                <el-button v-if="writable" :disabled="busy" @click="checkPreview">刷新当前编辑的预览</el-button>
              </div>
              <template v-if="preview">
                <p v-if="draft.message" class="check caution">{{ draft.message }}</p>
                <p v-if="!preview.blockers.length" class="check check-with-icon complete"><el-icon aria-hidden="true"><CircleCheck /></el-icon><span>无提交阻塞项</span></p>
                <p v-for="(item, index) in preview.blockers" :key="'b' + index" class="check check-with-icon blocked"><el-icon aria-hidden="true"><Warning /></el-icon><span>{{ item }}</span></p>
                <p v-for="(item, index) in preview.warnings" :key="'w' + index" class="check check-with-icon caution"><el-icon aria-hidden="true"><Warning /></el-icon><span>{{ item }}</span></p>
              </template>
            </section>
            <section v-if="preview" class="panel">
              <h2>预计写入</h2>
              <ul v-if="preview.additions.length" class="addition-list">
                <li v-for="(item, index) in preview.additions" :key="index">{{ item }}</li>
              </ul>
              <p v-else class="hint">当前预览没有写入项。</p>
            </section>
          </aside>
        </div>
      </template>
      <p v-else-if="!error" role="status">正在读取草案…</p>
    </template>
  </div>
</template>
<style scoped>
.draft-page {
  --el-color-primary: var(--assistant-accent, #3523d5);
  --draft-panel-padding: 20px;
  color: var(--color-foreground);
  container: draft-page / inline-size;
  min-height: 100%;
  gap: 18px;
}
.draft-nav, .draft-title, .draft-header, .actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
}
.draft-nav { gap: 8px 18px; }
.back {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--color-primary-text, var(--el-color-primary));
  font-size: 13px;
  font-weight: 600;
  text-decoration: none;
}
.back:hover { text-decoration: underline; }
.draft-header {
  justify-content: space-between;
  gap: 12px 20px;
  padding-bottom: 16px;
  border-bottom: 1px solid var(--color-border);
}
.draft-heading { min-width: 0; overflow-wrap: anywhere; }
.draft-title { gap: 8px 12px; }
.draft-heading .v2-subtitle { margin: 5px 0 0; }
.actions { gap: 8px; }
.actions :deep(.el-button) { margin-left: 0; }
.badge {
  display: inline-block;
  max-width: 100%;
  padding: 3px 8px;
  border-radius: 6px;
  color: var(--color-primary-text, #3523a6);
  background: var(--color-muted, #edeaff);
  font-size: 12px;
  font-weight: 600;
  overflow-wrap: anywhere;
}
.hint, small { color: var(--color-muted-foreground, #615d78); }
.hint { margin: 0; font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.summary, .workspace { display: grid; gap: 16px; }
.summary { grid-template-columns: repeat(4, minmax(0, 1fr)); }
.panel {
  min-width: 0;
  padding: var(--draft-panel-padding);
  border: 1px solid var(--color-border, #e7e4f4);
  border-radius: 14px;
  background: var(--color-card, white);
}
.summary .panel {
  display: grid;
  align-content: start;
  gap: 4px;
  padding: 15px 16px;
  overflow-wrap: anywhere;
}
.summary h2 {
  display: flex;
  align-items: center;
  gap: 7px;
  margin: 0;
  color: var(--color-muted-foreground);
  font-size: 13px;
}
.summary h2 .el-icon { flex: none; color: var(--color-primary-text, var(--el-color-primary)); }
.summary strong { font-size: 20px; line-height: 1.35; }
.summary .summary-blocked { border-color: #efc7c5; }
.summary .summary-blocked strong, .summary .summary-blocked .el-icon { color: #922724; }
.workspace { grid-template-columns: minmax(0, 1fr) minmax(220px, 27%); align-items: start; }
.review-sidebar { display: grid; gap: 14px; min-width: 0; }
h2 { margin: 0 0 14px; font-size: 16px; }

.intake-fields { display: grid; gap: 12px; }
.intake-fields small { margin-top: -7px; }
.file-field {
  display: grid;
  gap: 7px;
  padding: 14px;
  border: 1px dashed var(--color-border, #dcd8eb);
  border-radius: 10px;
  background: var(--color-background);
}
.file-field input::file-selector-button {
  margin-inline-end: 8px;
  padding: 5px 8px;
  border: 1px solid var(--color-border, #dcd8eb);
  border-radius: 5px;
  background: var(--color-muted);
  color: inherit;
  font: inherit;
  cursor: pointer;
}
.intake-actions { justify-content: flex-end; margin-top: 16px; }
.intake > label { margin-top: 12px; }
.history-list, .addition-list { display: grid; gap: 8px; padding: 0; margin: 0; list-style: none; }
.history-list a {
  display: grid;
  gap: 4px;
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  color: inherit;
  font-size: 13px;
  text-decoration: none;
  overflow-wrap: anywhere;
}
.history-list a:hover { color: var(--color-primary-text, var(--el-color-primary)); border-color: currentColor; }
.addition-list li {
  padding: 8px 0;
  border-bottom: 1px solid var(--color-border);
  font-size: 13px;
  overflow-wrap: anywhere;
}
.addition-list li:last-child { border-bottom: 0; }
.review-actions { display: grid; justify-items: start; gap: 8px; margin-bottom: 12px; }
.review-actions :deep(.el-button) { max-width: 100%; }
.check {
  margin: 8px 0 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--color-muted, #f3f0ff);
  font-size: 13px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}
.check.blocked { background: #fff1f1; color: #922724; }
.check.caution { background: #fff5dc; color: #7b4d08; }
.check.complete { background: #e8faef; color: #1c6945; }
.intake-policy { margin-top: 16px; }
.check-with-icon { display: flex; align-items: flex-start; gap: 7px; }
.check-with-icon .el-icon { flex: none; margin-top: 3px; }

.editor { container: draft-editor / inline-size; }
.editor > h2 { margin-bottom: 4px; }
.editor :deep(.el-tabs__header) { margin-bottom: 16px; }
.editor :deep(.el-tabs__item) { padding-inline: 12px; }
fieldset { min-width: 0; padding: 0; margin: 0; border: 0; }
.form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
.full-width { grid-column: 1 / -1; }
label { display: grid; align-content: start; gap: 6px; min-width: 0; font-size: 13px; font-weight: 600; }
label:has(input[type="checkbox"]) { display: flex; align-items: center; }
input:not([type="checkbox"]), select, textarea {
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  min-height: 34px;
  padding: 6px 8px;
  border: 1px solid var(--color-border, #dcd8eb);
  border-radius: 7px;
  background: var(--color-card, white);
  color: var(--color-card-foreground, #1d1835);
  font: inherit;
  font-size: 13px;
  font-weight: 400;
}
input:not([type="checkbox"]):focus-visible, select:focus-visible, textarea:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 1px;
}
input[aria-invalid="true"] { border-color: #b35049; }
input[type="checkbox"] { flex: none; margin: 0; accent-color: var(--el-color-primary); }
textarea { resize: vertical; }
.form-grid textarea { min-height: 76px; }
.form-heading {
  padding-top: 16px;
  margin: 16px 0 10px;
  border-top: 1px solid var(--color-border);
  font-size: 14px;
}
.stage-row { flex-wrap: nowrap; margin-bottom: 8px; }
.stage-row input { flex: 1; }
.stage-row + .hint { margin-bottom: 8px; }
.plan-card {
  padding: 14px;
  margin-bottom: 12px;
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-background);
}
.plan-card .check { margin: 0; }
.plan-card .actions { justify-content: flex-end; }
.section-action { margin: 12px 0 0; }
.section-action + .hint, .section-action + label { margin-top: 12px; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; }
.document-preview pre {
  padding: 14px;
  margin: 0 0 18px;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  background: var(--color-background);
  font: inherit;
  line-height: 1.6;
}

.task-tools {
  justify-content: space-between;
  padding: 9px;
  margin-bottom: 12px;
  border: 1px solid var(--color-border);
  border-radius: 9px;
  background: var(--color-background);
}
.bulk-tools { flex: 1; justify-content: flex-end; }
.bulk-tools select { flex: 1 1 130px; width: auto; max-width: 220px; }
.table-wrap { overflow-x: auto; }
table { width: 100%; border-collapse: collapse; table-layout: fixed; text-align: start; font-size: 13px; }
th, td { padding: 9px 6px; vertical-align: top; overflow-wrap: anywhere; }
th { background: var(--color-muted, #f8f7ff); color: var(--color-muted-foreground); font-weight: 600; }
th:nth-child(1) { width: 22%; }
th:nth-child(2) { width: 11%; }
th:nth-child(3) { width: 15%; }
th:nth-child(4) { width: 17%; }
th:nth-child(5) { width: 11%; }
th:nth-child(6) { width: 17%; }
th:nth-child(7) { width: 7%; }
td { border-bottom: 1px solid var(--color-border); }
td small { display: block; margin-top: 5px; }
.task-incomplete > .task-title { box-shadow: inset 2px 0 #ce8835; }
.task-label { display: none; }
.task-title-field { display: flex; align-items: center; gap: 7px; }
.task-title-field input:not([type="checkbox"]) { font-weight: 600; }
.task-evidence { white-space: pre-line; }
.task-remove { text-align: end; }
.task-remove :deep(.el-button) { padding-inline: 4px; }
.date-warning { padding: 8px; }
.date-warning :deep(.el-button) { display: block; margin-top: 6px; }

@container draft-page (max-width: 720px) {
  .workspace { grid-template-columns: minmax(0, 1fr); }
  .summary { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@container draft-page (max-width: 420px) {
  .panel { --draft-panel-padding: 14px; }
  .summary .panel { padding: 11px; }
  .summary strong { font-size: 17px; }
}
@container draft-editor (max-width: 820px) {
  .table-wrap { overflow: visible; }
  table, tbody { display: grid; min-width: 0; }
  tbody { gap: 10px; }
  thead { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
  tbody tr {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) minmax(0, 1.1fr);
    grid-template-areas:
      "title title title"
      "stage owner date"
      "dependency evidence remove";
    gap: 10px 12px;
    padding: 12px;
    border: 1px solid var(--color-border);
    border-radius: 10px;
  }
  tbody .task-incomplete { border-inline-start: 2px solid #ce8835; }
  .task-incomplete > .task-title { box-shadow: none; }
  td { display: block; min-width: 0; padding: 0; border: 0; }
  .task-title { grid-area: title; }
  .task-stage { grid-area: stage; }
  .task-owner { grid-area: owner; }
  .task-date { grid-area: date; }
  .task-dependency { grid-area: dependency; }
  .task-source { grid-area: evidence; }
  .task-remove { grid-area: remove; align-self: end; }
  .task-label { display: block; margin-bottom: 4px; color: var(--color-muted-foreground); font-size: 12px; }
}
@container draft-editor (max-width: 460px) {
  .form-grid { grid-template-columns: minmax(0, 1fr); }
  .task-tools, .bulk-tools { justify-content: flex-start; }
  .bulk-tools { flex-basis: 100%; }
  tbody tr {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    grid-template-areas:
      "title title"
      "stage owner"
      "date dependency"
      "evidence evidence"
      "remove remove";
  }
}
@container draft-editor (max-width: 300px) {
  tbody tr {
    grid-template-columns: minmax(0, 1fr);
    grid-template-areas: "title" "stage" "owner" "date" "dependency" "evidence" "remove";
  }
}
</style>
