<script lang="ts">
export type BatchProposal = {
  project: string | null
  name: string | null
  visibility: string | null
  actions: {
    type: 'ADD_MEMBER' | 'CREATE_TASK' | 'REASSIGN'
    member: string | null
    stage: string | null
    title: string | null
    due: string | null
    task: string | null
  }[]
}
</script>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ApiError, del, get, post } from '../api/http'

type Kind = 'ADD_MEMBER' | 'CREATE_TASK' | 'REASSIGN'
type Action = { type: Kind; memberId: number | null; stage: string; title: string; due: string; taskId: number | null }
type Data = { projectId: number | null; name: string; visibility: 'PRIVATE' | 'SHARED'; templateId: number | null; actions: Action[] }
type Batch = { id: string; version: number; data: Data; lines: string[]; projectId: number | null; taskIds: number[] }
type Named = { id: number; name: string }
type TaskChoice = { id: number; title: string; stage?: string | null; assigneeName: string }
type Options = { projects: Named[]; members: Named[]; templates: (Named & { stages: string[] })[]; stages: string[]; tasks: TaskChoice[]; enabled: boolean }
type ActionHints = {
  member: string
  stage: string
  task: string
  stages: Map<string, string>
  tasks: Map<number, number>
}

const props = defineProps<{ open: boolean; projectId?: number; proposal?: BatchProposal; draftKey?: string }>()
const emit = defineEmits<{ close: [] }>()
const path = '/api/agent/batches'
const actionLabels = { ADD_MEMBER: '添加成员', CREATE_TASK: '创建任务', REASSIGN: '改派任务' }
const options = ref<Options>()
const optionsProjectId = ref<number | null>()
const batches = ref<Batch[]>([])
const batch = ref<Batch>()
const data = ref(freshData())
const busy = ref(false)
const loadingOptions = ref(false)
const error = ref('')
const discard = ref(false)
const needsRefresh = ref(false)
const needsPreview = ref(false)
const projectHint = ref('')
const needsProject = ref(false)
const hints = new WeakMap<Action, ActionHints>()
let seededKey: string | undefined
let optionRequest = 0
let newProjectTemplateId: number | null = null

const receipt = computed(() => batch.value?.projectId != null ? batch.value : undefined)
const dirty = computed(() => !batch.value || JSON.stringify(batch.value.data) !== JSON.stringify(data.value))
const allowed = computed(() => options.value?.enabled === true && !busy.value && !loadingOptions.value && !needsRefresh.value)
const stages = computed(() => data.value.projectId === null
  ? options.value?.templates.find(template => template.id === data.value.templateId)?.stages ?? []
  : options.value?.stages ?? [])
const valid = computed(() => {
  const current = data.value
  const candidates = options.value
  if (needsProject.value || !candidates || optionsProjectId.value !== current.projectId) return false
  if (current.projectId === null) {
    if (!current.name.trim() || (current.templateId != null
      && !candidates.templates.some(template => template.id === current.templateId))) return false
  } else if (!candidates.projects.some(project => project.id === current.projectId)) return false
  if (!current.actions.length) return false
  return current.actions.every(action => candidates.members.some(member => member.id === action.memberId)
    && (action.type !== 'CREATE_TASK' || (action.title.trim() && stages.value.includes(action.stage) && !hasUnresolvedDue(action)))
    && (action.type !== 'REASSIGN' || candidates.tasks.some(task => task.id === action.taskId)))
})
const canSave = computed(() => allowed.value && valid.value && !receipt.value && (dirty.value || needsPreview.value))
const canConfirm = computed(() => allowed.value && valid.value && !!batch.value
  && !dirty.value && !needsPreview.value && !receipt.value)

function freshData(): Data {
  return { projectId: props.projectId ?? null, name: '', visibility: 'PRIVATE', templateId: null, actions: [] }
}

function adopt(saved?: Batch) {
  batch.value = saved
  data.value = saved ? { ...saved.data, actions: saved.data.actions.map(action => ({ ...action })) } : freshData()
  discard.value = false
  error.value = ''
  needsRefresh.value = false
  needsPreview.value = false
  projectHint.value = ''
  needsProject.value = false
  newProjectTemplateId = data.value.templateId
}

function seed(proposal: BatchProposal) {
  adopt()
  const project = proposal.project?.trim() ?? ''
  const name = proposal.name?.trim() ?? ''
  data.value = {
    ...freshData(),
    projectId: isCurrentProjectHint(project) || (!project && !name) ? props.projectId ?? null : null,
    name,
    visibility: proposal.visibility === 'SHARED' ? 'SHARED' : 'PRIVATE',
    actions: proposal.actions.map(action => ({
      type: action.type, memberId: null, stage: '', title: action.title ?? '',
      due: action.type === 'CREATE_TASK' ? action.due ?? '' : '', taskId: null,
    })),
  }
  projectHint.value = project
  needsProject.value = data.value.projectId === null && (!!project || !name)
  data.value.actions.forEach((action, index) => {
    const original = proposal.actions[index]!
    const clues = actionHints(action)
    clues.member = original.member ?? ''
    clues.stage = original.stage ?? ''
    clues.task = original.task ?? ''
  })
}

function isCurrentProjectHint(value: string) {
  return value === '当前项目' || value === '本项目' || value === '这个项目'
}

function actionHints(action: Action) {
  const existing = hints.get(action)
  if (existing) return existing
  const created: ActionHints = { member: '', stage: '', task: '', stages: new Map(), tasks: new Map() }
  hints.set(action, created)
  return created
}

function stageScope() {
  const { projectId, templateId } = data.value
  return projectId == null ? `template:${templateId ?? ''}` : `project:${projectId}`
}

function uniqueMatch<T>(values: T[], label: (value: T) => string, text: string) {
  if (!text.trim()) return undefined
  const matches = values.filter(value => label(value).trim() === text.trim())
  return matches.length === 1 ? matches[0] : undefined
}

function matchActions(result: Options) {
  const projectId = data.value.projectId
  for (const action of data.value.actions) {
    const original = hints.get(action)
    if (!original) continue
    if (!result.members.some(member => member.id === action.memberId)) {
      action.memberId = uniqueMatch(result.members, member => member.name, original.member)?.id ?? null
    }
    if (action.type === 'CREATE_TASK' && !stages.value.includes(action.stage)) {
      const preferred = original.stages.get(stageScope()) ?? original.stage
      action.stage = uniqueMatch(stages.value, stage => stage, preferred) ?? ''
    }
    if (action.type === 'REASSIGN' && !result.tasks.some(task => task.id === action.taskId)) {
      const preferred = projectId == null ? undefined : original.tasks.get(projectId)
      const candidates = original.stage.trim()
        ? result.tasks.filter(task => task.stage?.trim() === original.stage.trim())
        : result.tasks
      action.taskId = result.tasks.find(task => task.id === preferred)?.id
        ?? uniqueMatch(candidates, task => task.title, original.task)?.id ?? null
    }
  }
}

function remember(saved: Batch) {
  batches.value = [saved, ...batches.value.filter(entry => entry.id !== saved.id)]
  if (saved.projectId != null) {
    adopt(saved)
  } else {
    batch.value = saved
    needsPreview.value = false
    needsRefresh.value = false
  }
}

function describe(failure: unknown) {
  return failure instanceof ApiError ? failure.message : '暂时无法完成请求，请重试。'
}

async function loadOptions(projectId: number | null) {
  const request = ++optionRequest
  loadingOptions.value = true
  try {
    const result = await get<Options>(path + '/options' + (projectId == null ? '' : `?projectId=${projectId}`))
    if (request === optionRequest && projectId === data.value.projectId) {
      optionsProjectId.value = projectId
      options.value = result
      if (needsProject.value && !isCurrentProjectHint(projectHint.value)) {
        const target = uniqueMatch(result.projects, project => project.name, projectHint.value)
        if (target) {
          needsProject.value = false
          data.value.projectId = target.id
        }
      }
      if (projectId === data.value.projectId) matchActions(result)
    }
  } catch (failure) {
    if (request === optionRequest) {
      options.value = undefined
      error.value = describe(failure)
    }
  } finally {
    if (request === optionRequest) loadingOptions.value = false
  }
}

async function refresh(initial = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const id = batch.value?.id
    const next = await get<Batch[]>(path)
    batches.value = next
    const previous = id ? next.find(entry => entry.id === id) : undefined
    if (previous && (previous.projectId != null
      || (previous.version !== batch.value?.version && !dirty.value && !needsRefresh.value))) {
      if (previous.projectId != null && !receipt.value) window.dispatchEvent(new Event('teamwork:agent-executed'))
      adopt(previous)
    }
    else if (initial && !props.proposal && !id && !data.value.actions.length && !data.value.name.trim()) {
      const candidate = next.find(entry => entry.projectId == null
        && (props.projectId == null || entry.data.projectId === props.projectId))
      if (candidate) adopt(candidate)
    }
    if (needsRefresh.value && id && !previous) adopt()
    if (needsRefresh.value && previous && previous.projectId == null) {
      batch.value = previous
      needsRefresh.value = false
      needsPreview.value = true
    }
    await loadOptions(data.value.projectId)
  } catch (failure) {
    error.value = describe(failure)
  } finally {
    busy.value = false
  }
}

watch([() => props.open, () => props.draftKey], ([open, key]) => {
  if (!open) return
  if (props.proposal && key !== seededKey) {
    seed(props.proposal)
    seededKey = key
  }
  void refresh(true)
}, { immediate: true })
watch(() => data.value.projectId, projectId => { if (props.open) void loadOptions(projectId) })

function select(savedId: string) {
  adopt(batches.value.find(entry => entry.id === savedId))
}

const projectChoice = computed({
  get: () => needsProject.value ? '' : data.value.projectId,
  set: (choice: number | null | '') => {
    if (choice === (needsProject.value ? '' : data.value.projectId)) return
    rememberChoices()
    if (data.value.projectId == null && !needsProject.value) newProjectTemplateId = data.value.templateId
    needsProject.value = choice === ''
    data.value.projectId = choice === '' ? null : choice
    data.value.templateId = choice === null ? newProjectTemplateId : null
    for (const action of data.value.actions) {
      action.stage = ''
      action.taskId = null
    }
    if (options.value && optionsProjectId.value === data.value.projectId) matchActions(options.value)
  },
})

function rememberChoices() {
  const projectId = data.value.projectId
  const scope = stageScope()
  for (const action of data.value.actions) {
    const original = actionHints(action)
    if (action.type === 'CREATE_TASK' && action.stage) {
      original.stages.set(scope, action.stage)
      original.stage = action.stage
    }
    const task = options.value?.tasks.find(task => task.id === action.taskId)
    if (projectId != null && action.type === 'REASSIGN' && task) {
      original.tasks.set(projectId, task.id)
      original.task = task.title
      original.stage = task.stage ?? ''
    }
    original.member = options.value?.members.find(member => member.id === action.memberId)?.name || original.member
  }
}

const templateChoice = computed({
  get: () => data.value.templateId,
  set: (templateId: number | null) => {
    rememberChoices()
    data.value.templateId = templateId
    for (const action of data.value.actions) action.stage = ''
    if (options.value) matchActions(options.value)
  },
})

function add() {
  data.value.actions.push({ type: 'ADD_MEMBER', memberId: null, stage: '', title: '', due: '', taskId: null })
}

function changeType(action: Action) {
  hints.delete(action)
  action.stage = ''
  action.title = ''
  action.due = ''
  action.taskId = null
}

function isCalendarDate(value: string) {
  if (!/^(?!0000)\d{4}-\d{2}-\d{2}$/.test(value)) return false
  const date = new Date(`${value}T00:00:00Z`)
  return !Number.isNaN(date.getTime()) && date.toISOString().slice(0, 10) === value
}

function hasUnresolvedDue(action: Action) {
  return !!action.due && !isCalendarDate(action.due)
}

function updateDue(action: Action, value: string) {
  if (isCalendarDate(value) || (value === '' && !hasUnresolvedDue(action))) action.due = value
}

function move(index: number, amount: number) {
  const actions = data.value.actions
  const from = actions[index]
  const to = actions[index + amount]
  if (from && to) {
    actions[index] = to
    actions[index + amount] = from
  }
}

async function save() {
  if (!canSave.value) return
  busy.value = true
  error.value = ''
  try {
    remember(await post<Batch>(path, { id: batch.value?.id, version: batch.value?.version, data: data.value }))
  } catch (failure) {
    error.value = describe(failure)
    if (failure instanceof ApiError && failure.status === 409) needsRefresh.value = true
  } finally {
    busy.value = false
  }
}

async function confirm() {
  const current = batch.value
  if (!canConfirm.value || !current) return
  busy.value = true
  error.value = ''
  try {
    remember(await post<Batch>(`${path}/${current.id}/confirm`, { version: current.version }))
    window.dispatchEvent(new Event('teamwork:agent-executed'))
  } catch (failure) {
    error.value = describe(failure)
    if (!(failure instanceof ApiError) || failure.status === 404 || failure.status === 409 || failure.status >= 500) {
      needsRefresh.value = true
      error.value += ' 请先刷新并核对回执，再尝试提交。'
    }
  } finally {
    busy.value = false
  }
}

async function abandon() {
  const current = batch.value
  if (!current || receipt.value || busy.value || needsRefresh.value) return
  busy.value = true
  error.value = ''
  try {
    await del(`${path}/${current.id}?version=${current.version}`)
    batches.value = batches.value.filter(entry => entry.id !== current.id)
    adopt()
  } catch (failure) {
    error.value = describe(failure)
    if (failure instanceof ApiError && failure.status === 409) needsRefresh.value = true
  } finally {
    busy.value = false
    discard.value = false
  }
}
</script>

<template>
  <el-dialog class="agent-surface" :model-value="open" title="组合操作" width="min(720px, calc(100vw - 24px))" top="4dvh"
    append-to-body :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy"
    @close="emit('close')">
    <div class="batch-body" :aria-busy="busy || loadingOptions">
      <div class="batch-tools">
        <label class="batch-field">已保存的草案与回执
          <select :value="batch?.id ?? ''" :disabled="busy" @change="select(($event.target as HTMLSelectElement).value)">
            <option value="">新建组合</option>
            <option v-for="item in batches" :key="item.id" :value="item.id">
              {{ item.projectId != null ? '回执' : '草案' }} ·
              {{ item.data.name || options?.projects.find(project => project.id === item.data.projectId)?.name || item.id.slice(0, 8) }}
            </option>
          </select>
        </label>
        <el-button :disabled="busy" @click="refresh()">刷新</el-button>
      </div>

      <p v-if="error" class="batch-error" role="alert">{{ error }}</p>
      <p v-if="options && !options.enabled && !receipt" class="batch-note">当前团队未开放组合操作。</p>
      <fieldset v-if="!receipt && options?.enabled" class="batch-editor" :disabled="!allowed">
        <legend>项目和操作</legend>
        <div class="batch-grid">
          <label class="batch-field">目标项目
            <select v-model="projectChoice">
              <option v-if="needsProject" value="" disabled>待选择项目{{ projectHint ? ` · ${projectHint}` : '' }}</option>
              <option :value="null">新建项目</option>
              <option v-for="project in options.projects" :key="project.id" :value="project.id">{{ project.name }} · #{{ project.id }}</option>
            </select>
          </label>
          <template v-if="data.projectId === null && !needsProject">
            <label class="batch-field">项目名称<input v-model="data.name" type="text" maxlength="64"></label>
            <label class="batch-field">可见范围
              <select v-model="data.visibility"><option value="PRIVATE">私有</option><option value="SHARED">团队共享</option></select>
            </label>
            <label class="batch-field">项目模板
              <select v-model="templateChoice">
                <option :value="null">无模板</option>
                <option v-for="template in options.templates" :key="template.id" :value="template.id">{{ template.name }}</option>
              </select>
            </label>
          </template>
        </div>
        <p v-if="data.projectId === null && !needsProject" class="batch-note">新项目的阶段来自模板。指派任务前，先在上方顺序中添加该成员。</p>
        <ol v-if="data.actions.length" class="batch-actions">
          <li v-for="(action, index) in data.actions" :key="index">
            <div class="batch-grid">
              <label class="batch-field">操作
                <select v-model="action.type" @change="changeType(action)">
                  <option value="ADD_MEMBER">{{ actionLabels.ADD_MEMBER }}</option>
                  <option value="CREATE_TASK">{{ actionLabels.CREATE_TASK }}</option>
                  <option v-if="data.projectId !== null || action.type === 'REASSIGN'" value="REASSIGN">{{ actionLabels.REASSIGN }}</option>
                </select>
              </label>
              <label class="batch-field">{{ action.type === 'ADD_MEMBER' ? '团队成员' : '负责人' }}
                <select v-model="action.memberId">
                  <option :value="null">待选择成员{{ hints.get(action)?.member ? ` · ${hints.get(action)?.member}` : '' }}</option>
                  <option v-for="member in options.members" :key="member.id" :value="member.id">{{ member.name }} · #{{ member.id }}</option>
                </select>
              </label>
              <template v-if="action.type === 'CREATE_TASK'">
                <label class="batch-field">任务名称<input v-model="action.title" type="text" maxlength="128"></label>
                <label class="batch-field">阶段
                  <select v-model="action.stage">
                    <option value="">待选择阶段{{ hints.get(action)?.stage ? ` · ${hints.get(action)?.stage}` : '' }}</option>
                    <option v-for="stage in stages" :key="stage" :value="stage">{{ stage }}</option>
                  </select>
                </label>
                <div class="batch-due">
                  <label class="batch-field">截止日期
                    <input type="date" :value="hasUnresolvedDue(action) ? '' : action.due"
                      :aria-invalid="hasUnresolvedDue(action)"
                      @input="updateDue(action, ($event.target as HTMLInputElement).value)">
                  </label>
                  <div v-if="hasUnresolvedDue(action)" class="batch-date-hint">
                    <p class="batch-note">原截止日期「{{ action.due }}」需要确认。请选择日期，或明确留空。</p>
                    <el-button size="small" @click="action.due = ''">不设截止日期</el-button>
                  </div>
                </div>
              </template>
              <label v-if="action.type === 'REASSIGN'" class="batch-field batch-field-wide">现有任务
                <select v-model="action.taskId">
                  <option :value="null">待选择任务{{ hints.get(action)?.task ? ` · ${hints.get(action)?.task}` : '' }}{{ hints.get(action)?.stage ? ` · ${hints.get(action)?.stage}` : '' }}</option>
                  <option v-for="task in options.tasks" :key="task.id" :value="task.id">
                    {{ task.title }}{{ task.stage ? ` · ${task.stage}` : '' }} · #{{ task.id }}{{ task.assigneeName ? ` · ${task.assigneeName}` : '' }}
                  </option>
                </select>
              </label>
            </div>
            <div class="batch-row-buttons">
              <el-button size="small" :disabled="!index" @click="move(index, -1)">上移</el-button>
              <el-button size="small" :disabled="index === data.actions.length - 1" @click="move(index, 1)">下移</el-button>
              <el-button size="small" @click="data.actions.splice(index, 1)">移除</el-button>
            </div>
          </li>
        </ol>
        <el-button class="batch-add" :disabled="data.actions.length >= 50" @click="add">添加操作</el-button>
      </fieldset>

      <section v-if="batch" class="batch-preview" :class="{ 'batch-receipt': receipt }" aria-live="polite">
        <h3>{{ receipt ? '执行回执' : '已保存的预览' }}</h3>
        <p v-if="(dirty || needsPreview) && !receipt" class="batch-note">请重新保存预览后确认。</p>
        <ol><li v-for="(line, index) in batch.lines" :key="index">{{ line }}</li></ol>
        <div v-if="receipt" class="batch-links">
          <RouterLink :to="`/projects/${receipt.projectId}`" @click="emit('close')">打开项目</RouterLink>
          <RouterLink v-for="(taskId, index) in receipt.taskIds" :key="taskId" :to="`/tasks/${taskId}`"
            @click="emit('close')">打开任务 {{ index + 1 }}</RouterLink>
        </div>
      </section>

      <div v-if="discard" class="batch-discard" role="group" aria-label="确认放弃草案">
        <span>确定放弃这份已保存的草案？</span>
        <el-button type="danger" :disabled="busy" @click="abandon">确定放弃</el-button>
        <el-button :disabled="busy" @click="discard = false">取消</el-button>
      </div>
    </div>
    <template #footer>
      <div v-if="!receipt" class="batch-footer">
        <el-button v-if="batch" class="discard-trigger" :disabled="busy || needsRefresh" @click="discard = true">放弃草案</el-button>
        <el-button :disabled="!canSave" @click="save">保存预览</el-button>
        <el-button type="primary" :disabled="!canConfirm" @click="confirm">确认执行</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.batch-body {
  display: grid;
  gap: 16px;
  max-height: clamp(6rem, calc(96dvh - 8rem), 68dvh);
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 2px 4px;
}
.batch-tools {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: end;
  gap: 8px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.batch-tools .el-button { min-height: 36px; }
.batch-footer, .batch-row-buttons, .batch-links, .batch-discard {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
:is(.batch-footer, .batch-row-buttons, .batch-discard) :deep(.el-button) { margin: 0; }
.batch-editor, .batch-preview {
  min-width: 0;
  margin: 0;
  padding: 12px;
  border: 1px solid var(--el-border-color);
  border-radius: 10px;
}
.batch-editor legend {
  padding-inline: 6px;
  color: var(--el-text-color-primary);
  font-size: 14px;
  font-weight: 600;
}
.batch-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); align-items: start; gap: 12px; }
.batch-field { display: grid; min-width: 0; gap: 4px; font-size: 13px; line-height: 1.5; }
.batch-grid > .batch-field:only-child, .batch-field-wide { grid-column: 1 / -1; }
.batch-field :is(input, select) {
  box-sizing: border-box;
  min-width: 0;
  width: 100%;
  min-height: 36px;
  padding: 6px 8px;
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  background: var(--el-fill-color-blank);
  color: var(--el-text-color-primary);
  text-overflow: ellipsis;
  font: inherit;
}
.batch-field [aria-invalid='true'] { border-color: var(--el-color-warning); }
.batch-due { min-width: 0; }
.batch-date-hint { margin-top: 6px; }
.batch-note { color: var(--el-text-color-secondary); margin: 0; line-height: 1.55; overflow-wrap: anywhere; }
.batch-editor > .batch-note, .batch-preview > .batch-note { margin-top: 8px; }
.batch-date-hint .batch-note { margin-bottom: 6px; }
.batch-error { color: var(--el-color-danger); margin: 0; overflow-wrap: anywhere; }
.batch-actions { display: grid; gap: 10px; margin: 12px 0 0; padding-inline-start: 22px; }
.batch-actions > li {
  min-width: 0;
  padding: 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  background: var(--el-fill-color-light);
}
.batch-actions > li::marker { color: var(--el-text-color-secondary); font-weight: 600; }
.batch-row-buttons { margin-top: 10px; }
.batch-add { margin-top: 12px; }
.batch-preview { background: var(--el-fill-color-light); }
.batch-preview.batch-receipt { border-color: var(--el-color-success-light-5); background: var(--el-color-success-light-9); }
.batch-preview h3 { margin: 0; color: var(--el-text-color-primary); font-size: 15px; }
.batch-preview ol { margin: 10px 0 0; padding-inline-start: 22px; }
.batch-preview li { overflow-wrap: anywhere; line-height: 1.55; }
.batch-preview li + li { margin-top: 4px; }
.batch-links { margin-top: 12px; }
.batch-links a { color: var(--el-color-primary); }
.batch-discard {
  padding: 10px 12px;
  border: 1px solid var(--el-color-danger-light-7);
  border-radius: 8px;
}
.batch-discard span { flex: 1 0 100%; }
.batch-footer { justify-content: end; }
.batch-footer .discard-trigger { margin-inline-end: auto; }
@media (max-width: 520px) {
  .batch-body { gap: 12px; }
  .batch-grid { grid-template-columns: minmax(0, 1fr); gap: 10px; }
  .batch-field :is(input, select) { font-size: 16px; }
}
@media (max-width: 360px) {
  .batch-footer .discard-trigger { flex-basis: 100%; }
  .batch-footer .el-button { flex-grow: 1; }
}
</style>
