<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowRight, Bottom, Calendar, Delete, Grid, Operation, Plus, Setting, Tickets, Top, TrendCharts, User } from '@element-plus/icons-vue'
import { projectApi, taskApi } from '../../api/client'
import { ApiError, get } from '../../api/http'
import type { ProjectField, ProjectMember, Stage, Task } from '../../api/types'
import { useSessionStore } from '../../stores/session'
import { STATUS_OPTIONS, statusLabel, statusType } from '../../utils/status'

import { PRIORITY_LABELS } from '../../utils/priority'
import type { TaskPriority, TaskStatus } from '../../api/types'

import { getCalendarContext, isOverdue } from '../../api/calendarContext'
import { useTaskFilters } from '../../utils/taskFilters'
import '../../styles/project-settings.css'

const route = useRoute()
const router = useRouter()
const session = useSessionStore()
const projectId = computed(() => Number(route.params.projectId))
const projectName = ref('')
const project = ref<{visibility?: 'SHARED'|'PRIVATE'; role?: string}>({})
const canMaintain = computed(() => Boolean(project.value.role && project.value.role !== 'VIEWER' && session.isCreator))
const sharedViews = ref<{id:number;name:string;scope:'PERSONAL'|'SHARED';configJson:string}[]>([])
const projectFields = ref<ProjectField[]>([])
const appliedView = ref<{ id: number; configJson: string }>()
const fieldTypes = { TEXT: { label: '文本', icon: Tickets }, SINGLE_SELECT: { label: '单选', icon: Operation }, DATE: { label: '日期', icon: Calendar } }
const memberRoles = {
  OWNER: { label: '所有者', description: '管理项目设置、成员与权限。' },
  ADMIN: { label: '管理员', description: '协助维护项目资料与配置。' },
  MEMBER: { label: '成员', description: '参与项目协作与任务推进。' },
  VIEWER: { label: '只读', description: '可查看项目内容。' },
}
const canConfigureFields = computed(() => project.value.role === 'OWNER' || project.value.role === 'ADMIN')
const newFieldType = ref<ProjectField['type']>('TEXT')
const newFieldName = ref('')
const fieldDialog = ref(false)
const fieldSaving = ref(false)
const fieldError = ref('')
const fieldForm = reactive({ name: '', type: newFieldType.value, options: '' })
const memberToAdd = ref<number>()
const projectMembers = ref<ProjectMember[]>([])
const availableMembers = computed(() => session.members.filter(person => !projectMembers.value.some(member => member.accountId === person.id)))
const savingMember = ref(false)
const savingVisibility = ref(false)
const settingsOpen = ref(false)
const settingsTab = ref('stages')
const draggedTask = ref<Task>()
const moving = reactive(new Set<number>())
const defaultViewKey = computed(() => filterStorageKey.value + ':default')
const defaultView = ref<number>()

function openSettings(tab: string) {
  settingsTab.value = tab
  settingsOpen.value = true
}

function setDefaultView() {
  if (!selectedServerView.value) return
  localStorage.setItem(defaultViewKey.value, String(selectedServerView.value))
  defaultView.value = selectedServerView.value
  ElMessage.success('已设为此浏览器的默认视图')
}

function clearDefaultView() {
  localStorage.removeItem(defaultViewKey.value)
  defaultView.value = undefined
}

function canMoveTask(task: Task, target: number | TaskStatus) {
  return typeof target === 'number'
    ? task.stageId !== target
    : task.status !== 'REVIEW' && target !== 'REVIEW' && task.status !== target
}

async function moveTask(task: Task, target: number | TaskStatus) {
  if (moving.has(task.id) || !canMoveTask(task, target)) return
  moving.add(task.id)
  const id = projectId.value
  try {
    const updated = typeof target === 'number'
      ? await taskApi.update(task.id, { stageId: target })
      : await taskApi.correctStatus(task.id, target)
    if (id === projectId.value) tasks.value = tasks.value.map(item => item.id === updated.id ? { ...item, ...updated } : item)
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '无法移动任务')
  } finally {
    moving.delete(task.id)
  }
}

function dropTask(event: DragEvent, target: number | TaskStatus) {
  if (!draggedTask.value || !canMoveTask(draggedTask.value, target)) return
  event.preventDefault()
  void moveTask(draggedTask.value, target)
  draggedTask.value = undefined
}

// Only a confirmed null approver permits creating a task directly in Done.
const approverId = ref<number | null>()
const doneCreationHint = computed(() => {
  if (approverId.value === null) return ''
  if (approverId.value === undefined) return '暂时无法读取审批配置，请刷新后重试。'
  return '请从其他列创建任务并提交验收，审批通过后自动进入已完成。'
})
async function readApprover(id: number) {
  try {
    return (await get<{ approverId: number | null }>(`/api/projects/${id}/workflow`)).approverId
  } catch {
    return undefined
  }
}

const newTaskStatus = ref<TaskStatus>('TODO')
const creatingTask = ref(false)
const stayOnBoard = ref(false)
const stages = ref<Stage[]>([])
const stageNameDrafts = ref<Record<number, string>>({})
const renamingStages = reactive(new Set<number>())
const reorderingStages = ref(false)
const draggedStageId = ref<number>()
const stageDropId = ref<number>()
const tasks = ref<Task[]>([])
const overdueOnly = ref(false)
const mode = ref<'list' | 'board' | 'stage'>('stage')
const stageDialog = ref(false)
const addingStage = ref(false)
const taskDialog = ref(false)
const stageName = ref('')
const taskForm = reactive({
  title: '',
  priority: 'NONE' as TaskPriority,
  startDate: '',
  dueDate: '',
  description: '',
  assigneeId: undefined as number | undefined,
  stageId: undefined as number | undefined,
  assigneeInput: '' as string,
})

const filterStorageKey = computed(() => 'team-work:task-views:' + session.account?.id + ':' + projectId.value)
const { filters } =
  useTaskFilters(filterStorageKey)
const assigneeFilter = ref<number>()
const stageFilter = ref<number>()
const dueRange = ref<[string, string]>()
const showAdvancedFilters = ref(false)
const hasAdvancedFilters = computed(() => Boolean(
  filters.status || filters.priority || assigneeFilter.value || stageFilter.value || dueRange.value || overdueOnly.value,
))
const currentViewConfigJson = computed(() => JSON.stringify({
  search: filters.search,
  status: filters.status || '',
  priority: filters.priority || '',
  mode: mode.value,
  assigneeId: assigneeFilter.value || undefined,
  stageId: stageFilter.value || undefined,
  dueRange: dueRange.value ?? undefined,
  overdueOnly: overdueOnly.value,
}))
const selectedServerView = computed(() =>
  appliedView.value?.configJson === currentViewConfigJson.value ? appliedView.value?.id : undefined,
)
const currentViewSelection = computed(() =>
  selectedServerView.value ?? (filters.search || hasAdvancedFilters.value ? undefined : 'all'),
)
const assignableMembers = computed(() => session.members.filter(person => {
  const role = projectMembers.value.find(member => member.accountId === person.id)?.role
  return role !== 'VIEWER' && (project.value.visibility !== 'PRIVATE' || role || person.id === session.account?.id)
}))
const memberNames = computed(() => new Map(session.members.map(person => [person.id, person.displayName])))
function hasLeftTeam(id: number) {
  return session.membersFromApi && !memberNames.value.has(id)
}
const assignees = computed(() => {
  // Saved filters outlive assignments. Keep historical task owners selectable.
  const names = new Map(tasks.value.map(task => [task.assigneeId, task.assigneeName]))
  const selected = assigneeFilter.value
  if (selected !== undefined && !names.has(selected)) names.set(selected, memberNames.value.get(selected) ?? '')
  for (const [id, name] of names) {
    if (hasLeftTeam(id)) names.set(id, name ? name + '（已退队）' : '已退队成员')
    else if (!name) names.set(id, memberNames.value.get(id) ?? '原负责人（成员状态未知）')
  }
  return names
})
const isDefaultView = computed(() => selectedServerView.value !== undefined && selectedServerView.value === defaultView.value)
function clearDepartedAssignee() {
  if (isDefaultView.value) clearDefaultView()
  assigneeFilter.value = undefined
}

function resetDetailFilters() {
  assigneeFilter.value = undefined
  stageFilter.value = undefined
  dueRange.value = undefined
}

watch(filterStorageKey, () => {
  resetDetailFilters()
  overdueOnly.value = false
  showAdvancedFilters.value = false
})

const filteredTasks = computed(() => {
  const search = filters.search.trim().toLowerCase()
  return tasks.value.filter((task) =>
    (!search || [task.title, task.assigneeName, task.description].some((text) => text?.toLowerCase().includes(search))) &&
    (!filters.status || task.status === filters.status) &&
    (!filters.priority || task.priority === filters.priority) &&
    (!assigneeFilter.value || task.assigneeId === assigneeFilter.value) &&
    (!stageFilter.value || task.stageId === stageFilter.value) &&
    (!dueRange.value || (task.dueDate && task.dueDate >= dueRange.value[0] && task.dueDate <= dueRange.value[1])),
  ).filter((task) => !overdueOnly.value || isOverdue(task, teamToday.value))
})
const statusCounts = computed(() => STATUS_OPTIONS.map((status) => ({
  ...status,
  count: tasks.value.filter((task) => task.status === status.value).length,
})))
const overdueCount = computed(() => tasks.value.filter((task) => isOverdue(task, teamToday.value)).length)
function drillStatus(status: string) {
  overdueOnly.value = false
  filters.status = filters.status === status ? '' : status
  filters.search = ''
  filters.priority = ''
  resetDetailFilters()
  mode.value = 'list'
}

function drillOverdue() {
  overdueOnly.value = !overdueOnly.value
  filters.status = ''
  filters.search = ''
  filters.priority = ''
  resetDetailFilters()
  mode.value = 'list'
}
const boardColumns = computed(() => mode.value === 'stage'
  ? stages.value.map((stage) => ({
    value: stage.id,
    label: stage.name,
    tasks: filteredTasks.value.filter((task) => task.stageId === stage.id),
  }))
  : STATUS_OPTIONS.map((status) => ({
    ...status,
    tasks: filteredTasks.value.filter((task) => task.status === status.value),
  })))
const taskMoveTargets = computed(() => boardColumns.value.filter(column => column.value !== 'REVIEW'))


function rememberFromTasks() {
  for (const task of tasks.value) {
    session.rememberPerson({ id: task.assigneeId, displayName: task.assigneeName })
  }
}

let loadVersion = 0
async function load(resetView = false) {
  const version = ++loadVersion
  const id = projectId.value
  if (resetView) {
    project.value = {}
    projectName.value = ''
    sharedViews.value = []
    appliedView.value = undefined
    defaultView.value = undefined
    mode.value = 'stage'
    stages.value = []
    stageNameDrafts.value = {}
    draggedStageId.value = undefined
    stageDropId.value = undefined
    tasks.value = []
    projectMembers.value = []
    approverId.value = undefined
    projectFields.value = []
    fieldDialog.value = false
    newFieldName.value = ''
    newFieldType.value = 'TEXT'
    fieldError.value = ''
    settingsOpen.value = false
    stageDialog.value = false
    taskDialog.value = false
    stageName.value = ''
    memberToAdd.value = undefined
  }
  try {
    const [projects, nextStages, nextTasks, views, fields, members, approver] = await Promise.all([
      projectApi.list(), projectApi.stages(id), taskApi.list(id),
      projectApi.views(id).catch(() => []),
      projectApi.fields(id).catch(() => []),
      projectApi.members(id).catch(() => []),
      readApprover(id),
      // Another user may have left the team while this tab was on a different page.
      resetView ? session.loadMembers().catch(() => undefined) : undefined,
    ])
    if (version !== loadVersion) return
    const current = projects.find(item => item.id === id)
    project.value = current ?? {}
    projectName.value = current?.name ?? ''
    sharedViews.value = views
    projectFields.value = fields
    projectMembers.value = members
    approverId.value = approver
    stages.value = nextStages
    if (resetView) {
      defaultView.value = Number(localStorage.getItem(defaultViewKey.value)) || undefined
      if (defaultView.value !== undefined) selectView(defaultView.value)
    } else {
      ignoreMissingStageFilter()
    }
    tasks.value = nextTasks
    rememberFromTasks()
  } catch (error) {
    if (version === loadVersion) ElMessage.error(error instanceof ApiError ? error.message : '无法加载项目')
  }
}

async function setVisibility(value: 'SHARED' | 'PRIVATE') {
  if (savingVisibility.value || project.value.role !== 'OWNER' || project.value.visibility === value) return
  const id = projectId.value
  savingVisibility.value = true
  try {
    await projectApi.setVisibility(id, value)
    if (id !== projectId.value) return
    project.value = { ...project.value, visibility: value }
    ElMessage.success('项目可见范围已更新')
  } catch (error) {
    if (id === projectId.value) ElMessage.error(error instanceof ApiError ? error.message : '无法更新可见范围')
  } finally {
    savingVisibility.value = false
  }
}
async function createSavedView() {
  try {
    const { value: name } = await ElMessageBox.prompt('视图名称', '保存当前视图')
    const { value: scope } = await ElMessageBox.prompt('输入 PERSONAL 或 SHARED', '视图范围', {
      inputValue: 'PERSONAL',
      inputValidator: value => ['PERSONAL', 'SHARED'].includes(value.toUpperCase()) || '请输入 PERSONAL 或 SHARED',
    })
    const configJson = currentViewConfigJson.value
    const view = await projectApi.saveView(projectId.value, {
      name: name.trim(),
      scope: scope.toUpperCase() as 'PERSONAL' | 'SHARED',
      configJson,
    })
    sharedViews.value.push(view)
    appliedView.value = { id: view.id, configJson }
    ElMessage.success('视图已保存')
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      ElMessage.error(error instanceof ApiError ? error.message : '保存视图失败')
    }
  }
}

function ignoreMissingStageFilter() {
  const stageId = stageFilter.value
  if (!stageId || stages.value.some(stage => stage.id === stageId)) return

  const viewId = selectedServerView.value
  stageFilter.value = undefined
  if (viewId !== undefined) {
    appliedView.value = { id: viewId, configJson: currentViewConfigJson.value }
  }
  ElMessage.warning(viewId === undefined ? '已清除已删除的阶段筛选' : '已忽略保存视图中已删除的阶段筛选')
}

function selectView(id: number | 'all') {
  if (id === 'all') {
    appliedView.value = undefined
    Object.assign(filters, { search: '', status: '', priority: '' })
    resetDetailFilters()
    overdueOnly.value = false
    return
  }
  const view = sharedViews.value.find(item => item.id === id)
  if (!view) return
  try {
    const config = JSON.parse(view.configJson)
    Object.assign(filters, {
      search: config.search || '',
      status: config.status || '',
      priority: config.priority || '',
    })
    assigneeFilter.value = config.assigneeId ?? undefined
    stageFilter.value = config.stageId ?? undefined
    dueRange.value = config.dueRange ?? undefined
    overdueOnly.value = config.overdueOnly === true
    if (['list', 'board', 'stage'].includes(config.mode)) mode.value = config.mode
    appliedView.value = { id, configJson: currentViewConfigJson.value }
    ignoreMissingStageFilter()
  } catch {
    ElMessage.error('视图配置无效')
  }
}
async function deleteServerView() {
  const view = sharedViews.value.find(item => item.id === selectedServerView.value)
  if (!view) return
  try {
    await ElMessageBox.confirm(`删除视图“${view.name}”？`, '删除视图')
    await projectApi.removeView(projectId.value, view.id)
    sharedViews.value = sharedViews.value.filter(item => item.id !== view.id)
    if (appliedView.value?.id === view.id) appliedView.value = undefined
    if (defaultView.value === view.id) clearDefaultView()
    ElMessage.success('视图已删除')
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      ElMessage.error(error instanceof ApiError ? error.message : '删除视图失败')
    }
  }
}
function submitFieldDraft() {
  if (fieldSaving.value) return
  Object.assign(fieldForm, { name: newFieldName.value, type: newFieldType.value, options: '' })
  fieldError.value = ''
  if (fieldForm.type === 'SINGLE_SELECT') {
    fieldDialog.value = true
    return
  }
  void addProjectField()
}

async function addProjectField() {
  if (fieldSaving.value) return

  const name = fieldForm.name.trim()
  const type = fieldForm.type
  fieldError.value = ''
  if (!name || name.length > 64) {
    fieldError.value = '字段名称必须为 1 到 64 个字符'
    return
  }

  let options: { label: string }[] | undefined
  if (type === 'SINGLE_SELECT') {
    const labels = fieldForm.options.split(/\r?\n/).map(label => label.trim()).filter(Boolean)
    if (!labels.length || labels.length > 50) {
      fieldError.value = '请填写 1 到 50 个非空选项'
      return
    }
    if (labels.some(label => label.length > 64)) {
      fieldError.value = '每个选项最多 64 个字符'
      return
    }
    if (new Set(labels).size !== labels.length) {
      fieldError.value = '选项不可重复'
      return
    }
    options = labels.map(label => ({ label }))
  }

  const id = projectId.value
  fieldSaving.value = true
  try {
    const field = await projectApi.addField(id, { name, type, options })
    if (id !== projectId.value) return
    projectFields.value.push(field)
    newFieldName.value = ''
    fieldDialog.value = false
    ElMessage.success('字段已添加')
  } catch (error) {
    if (id === projectId.value) fieldError.value = error instanceof ApiError ? error.message : '无法添加字段'
  } finally {
    fieldSaving.value = false
  }
}

async function saveMemberRole(accountId: number, role: ProjectMember['role'], adding = false) {
  if (savingMember.value || project.value.role !== 'OWNER') return
  const id = projectId.value
  savingMember.value = true
  try {
    await projectApi.setMemberRole(id, accountId, role)
    const members = await projectApi.members(id)
    if (id !== projectId.value) return
    projectMembers.value = members
    if (adding) memberToAdd.value = undefined
    ElMessage.success(adding ? '成员已加入项目' : '成员角色已更新')
  } catch (error) {
    if (id === projectId.value) ElMessage.error(error instanceof ApiError ? error.message : '无法保存成员角色')
  } finally {
    savingMember.value = false
  }
}

function addMember() {
  if (memberToAdd.value !== undefined) void saveMemberRole(memberToAdd.value, 'MEMBER', true)
}

async function addStage() {
  const name = stageName.value.trim()
  if (!name || addingStage.value || reorderingStages.value) return
  const id = projectId.value
  addingStage.value = true
  try {
    const stage = await projectApi.addStage(id, name)
    if (id !== projectId.value) return
    stages.value.push(stage)
    stageDialog.value = false
    stageName.value = ''
    ElMessage.success('阶段已添加')
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '无法添加阶段')
  } finally {
    addingStage.value = false
  }
}

async function renameStage(stage: Stage, draft: string) {
  if (renamingStages.has(stage.id)) return

  const name = draft.trim()
  if (!name || name === stage.name) {
    delete stageNameDrafts.value[stage.id]
    if (!name) ElMessage.error('请填写阶段名称')
    return
  }

  const id = projectId.value
  renamingStages.add(stage.id)
  try {
    const updated = await projectApi.updateStage(stage.id, { name })
    if (id !== projectId.value) return
    const currentStage = stages.value.find(item => item.id === updated.id)
    if (currentStage) currentStage.name = updated.name
    ElMessage.success('阶段已更新')
  } catch (error) {
    if (id === projectId.value) {
      ElMessage.error(error instanceof ApiError ? error.message : '无法更新阶段')
    }
  } finally {
    if (id === projectId.value) delete stageNameDrafts.value[stage.id]
    renamingStages.delete(stage.id)
  }
}

async function moveStage(index: number, delta: number) {
  if (reorderingStages.value || addingStage.value || renamingStages.size) return
  const target = index + delta
  if (target < 0 || target >= stages.value.length) return

  const stageIds = stages.value.map(stage => stage.id)
  const [stageId] = stageIds.splice(index, 1)
  if (stageId === undefined) return
  stageIds.splice(target, 0, stageId)

  const id = projectId.value
  reorderingStages.value = true
  try {
    const updatedStages = await projectApi.reorderStages(id, stageIds)
    if (id === projectId.value) stages.value = updatedStages
  } catch (error) {
    if (id === projectId.value) {
      ElMessage.error(error instanceof ApiError ? error.message : '无法调整顺序')
    }
  } finally {
    reorderingStages.value = false
  }
}

function startStageDrag(event: DragEvent, stageId: number) {
  if (!canMaintain.value || reorderingStages.value || addingStage.value || renamingStages.size) {
    event.preventDefault()
    return
  }
  draggedStageId.value = stageId
  event.dataTransfer?.setData('text/plain', String(stageId))
  if (event.dataTransfer) event.dataTransfer.effectAllowed = 'move'
}

function hoverStage(event: DragEvent, stageId: number) {
  if (draggedStageId.value === undefined) return
  event.preventDefault()
  stageDropId.value = stageId
}

function clearStageDrag() {
  draggedStageId.value = undefined
  stageDropId.value = undefined
}

function dropStage(event: DragEvent, index: number) {
  if (draggedStageId.value === undefined) return
  event.preventDefault()
  const source = stages.value.findIndex(stage => stage.id === draggedStageId.value)
  clearStageDrag()
  if (source !== -1 && source !== index) void moveStage(source, index - source)
}

async function removeStage(stage: Stage) {
  const id = projectId.value
  try {
    await projectApi.deleteStage(stage.id)
    if (id !== projectId.value) return
    stages.value = stages.value.filter(item => item.id !== stage.id)
    ignoreMissingStageFilter()
    await load()
  } catch (error) {
    if (id === projectId.value) ElMessage.error(error instanceof ApiError ? error.message : '无法删除阶段')
  }
}

function openTaskDialog(stageId = stages.value[0]?.id, status: TaskStatus = 'TODO', keepBoard = false) {
  if (!stageId) {
    stageDialog.value = true
    return
  }
  stayOnBoard.value = keepBoard
  newTaskStatus.value = status
  taskForm.title = ''
  taskForm.priority = 'NONE'
  taskForm.startDate = ''
  taskForm.dueDate = ''
  taskForm.description = ''
  taskForm.assigneeId = session.account?.id
  taskForm.stageId = stageId
  taskForm.assigneeInput = ''
  taskDialog.value = true
}

async function createTask() {
  if (creatingTask.value) return
  let assigneeId = taskForm.assigneeId
  if (!session.membersFromApi && taskForm.assigneeInput) {
    assigneeId = Number(taskForm.assigneeInput)
  }
  if (!taskForm.title.trim()) {
    ElMessage.error('请填写任务标题')
    return
  }
  if (!assigneeId || !taskForm.stageId) {
    ElMessage.error('请指定负责人和阶段')
    return
  }
  const id = projectId.value
  const initialStatus = newTaskStatus.value
  if (initialStatus === 'REVIEW') return
  creatingTask.value = true
  try {
    if (initialStatus === 'DONE') {
      // The project workflow may have changed while the dialog was open.
      const approver = await readApprover(id)
      if (id !== projectId.value || !taskDialog.value || newTaskStatus.value !== 'DONE') return
      approverId.value = approver
      if (doneCreationHint.value) return
    }
    const created = await taskApi.create(id, {
      title: taskForm.title.trim(),
      priority: taskForm.priority,
      startDate: taskForm.startDate,
      dueDate: taskForm.dueDate,
      description: taskForm.description || undefined,
      assigneeId,
      stageId: taskForm.stageId,
      initialStatus: initialStatus === 'TODO' ? undefined : initialStatus,
    })
    if (id !== projectId.value) return
    tasks.value.push(created)
    taskDialog.value = false
    if (stayOnBoard.value) {
      ElMessage.success('任务已创建')
    } else {
      await router.push(`/tasks/${created.id}`)
    }
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '无法创建任务')
  } finally {
    creatingTask.value = false
  }
}

watch(projectId, () => void load(true), { immediate: true })
const teamToday = ref<string>()
const refreshFromAssistant = () => void load()
onMounted(() => {
  window.addEventListener('teamwork:agent-executed', refreshFromAssistant)
  void getCalendarContext().then(context => { teamToday.value = context.today }).catch(() => { teamToday.value = undefined })
})
onBeforeUnmount(() => window.removeEventListener('teamwork:agent-executed', refreshFromAssistant))
const deleting = ref(false)

async function removeProject() {
  if (!canMaintain.value || deleting.value) return
  deleting.value = true
  const id = projectId.value
  try {
    await ElMessageBox.confirm('删除项目将同时删除所有阶段、任务及其评论和通知，且无法恢复。', '确认删除项目', {
      confirmButtonText: '确认删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
    if (id !== projectId.value) return
    await projectApi.remove(id)
    if (id !== projectId.value) return
    ElMessage.success('项目已删除')
    await router.replace('/projects')
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      ElMessage.error(error instanceof Error ? error.message : '删除失败')
    }
  } finally {
    deleting.value = false
  }
}
</script>

<template>
  <div class="v2-page">
    <header class="project-header">
      <div class="project-title">
        <router-link to="/projects">← 返回</router-link>
        <h1>{{ projectName || '项目详情' }}</h1>
        <el-tag v-if="project.role" size="small">{{ project.role }}</el-tag>
        <el-tag size="small" :type="project.visibility === 'PRIVATE' ? 'info' : 'success'">{{ project.visibility === 'PRIVATE' ? '私人项目' : '团队共享' }}</el-tag>
      </div>
      <div class="actions">
        <button v-if="projectMembers.length" class="avatar-stack" type="button" aria-label="查看项目成员与角色" @click="openSettings('members')">
          <span v-for="member in projectMembers.slice(0, 4)" :key="member.accountId" class="avatar" :title="member.displayName">{{ member.displayName.slice(0, 2) }}</span>
          <span v-if="projectMembers.length > 4" class="avatar">+{{ projectMembers.length - 4 }}</span>
        </button>
        <el-button @click="openSettings('stages')">⚙ 项目设置</el-button>
        <el-button v-if="canMaintain && tasks.length && stages.length" type="primary" @click="openTaskDialog()">＋ 新建任务</el-button>
      </div>
    </header>

    <section v-if="canMaintain && !tasks.length" class="project-setup v2-card" aria-label="继续录入项目">
      <div>
        <h2>{{ stages.length ? '录入首项任务' : '为项目添加阶段' }}</h2>
        <p>{{ stages.length ? '选择一个阶段，写明任务目标和负责人。' : '先建一个能承接近期工作的阶段。需要分派给他人时，可以先添加协作成员。' }}</p>
      </div>
      <div class="actions">
        <el-button v-if="project.role === 'OWNER'" @click="openSettings('members')">添加协作成员</el-button>
        <el-button v-if="stages.length" type="primary" @click="openTaskDialog(undefined, 'TODO', true)">新建首项任务</el-button>
        <el-button v-else type="primary" @click="stageDialog = true">添加阶段</el-button>
      </div>
    </section>

    <nav class="project-views" aria-label="项目视图">
      <button v-for="view in [{ key: 'stage', label: '阶段看板' }, { key: 'board', label: '状态看板' }, { key: 'list', label: '列表' }] as const"
        :key="view.key" type="button" :aria-pressed="mode === view.key" @click="mode = view.key">{{ view.label }}</button>
      <router-link :to="{ name: 'project-timeline', params: { projectId } }">时间线与里程碑</router-link>
      <router-link :to="{ name: 'project-planning', params: { projectId } }">项目计划</router-link>
      <router-link :to="{ name: 'project-pages', params: { projectId } }">项目文档</router-link>
      <el-dropdown trigger="click" @command="router.push({ name: $event, params: { projectId } })">
        <el-button>更多</el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="project-pages">文档与统计</el-dropdown-item>
            <el-dropdown-item command="project-operations">工时与审批</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </nav>

    <section v-if="mode === 'list'" class="review-panel" aria-label="项目概况">
      <div class="project-overview">
      <button v-for="item in statusCounts" :key="item.value" type="button" class="overview-card"
        :class="{ active: filters.status === item.value && !overdueOnly }"
        :aria-pressed="filters.status === item.value && !overdueOnly" @click="drillStatus(item.value)">
        <span>{{ item.label }}</span><strong>{{ item.count }}</strong>
      </button>
      <button type="button" class="overview-card" :class="{ active: overdueOnly }" :aria-pressed="overdueOnly" @click="drillOverdue">
        <span>逾期任务</span><strong>{{ overdueCount }}</strong>
      </button>
      </div>
    </section>

    <div v-if="tasks.length || mode === 'list'" class="task-filters">
      <el-input v-model="filters.search" aria-label="搜索任务" placeholder="搜索任务、说明或负责人" clearable />
      <el-button :aria-expanded="showAdvancedFilters" aria-controls="project-task-filters" @click="showAdvancedFilters = !showAdvancedFilters">
        {{ showAdvancedFilters ? '收起筛选' : hasAdvancedFilters ? '更多筛选（已应用）' : '更多筛选' }}
      </el-button>
    </div>
    <el-alert v-if="assigneeFilter !== undefined && hasLeftTeam(assigneeFilter)" type="warning" :closable="false"
      title="所选负责人已退队，仍可查看其历史任务。">
      <el-button link type="primary" @click="clearDepartedAssignee">
        {{ isDefaultView ? '清除负责人筛选并取消默认' : '清除负责人筛选' }}
      </el-button>
    </el-alert>
    <div v-show="showAdvancedFilters && (tasks.length || mode === 'list')" id="project-task-filters" class="task-filters task-filters-advanced">
      <el-select v-model="filters.status" aria-label="筛选状态" placeholder="所有状态" clearable>
        <el-option v-for="item in STATUS_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-select v-model="filters.priority" aria-label="筛选优先级" placeholder="所有优先级" clearable>
        <el-option v-for="(label, value) in PRIORITY_LABELS" :key="value" :label="label" :value="value" />
      </el-select>
      <el-select v-model="assigneeFilter" aria-label="筛选负责人" placeholder="所有负责人" clearable filterable>
        <el-option v-for="[id, name] in assignees" :key="id" :label="name" :value="id" />
      </el-select>
      <el-select v-model="stageFilter" aria-label="筛选阶段" placeholder="所有阶段" clearable>
        <el-option v-for="stage in stages" :key="stage.id" :label="stage.name" :value="stage.id" />
      </el-select>
      <el-date-picker v-model="dueRange" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="截止日期从" end-placeholder="截止日期到" />
      <el-select :model-value="currentViewSelection" aria-label="保存的视图" placeholder="未保存的筛选" @change="selectView">
        <el-option label="全部任务" value="all" />
        <el-option v-for="view in sharedViews" :key="view.id" :label="`${view.name} · ${view.scope === 'SHARED' ? '共享' : '个人'}`" :value="view.id" />
      </el-select>
      <el-button @click="createSavedView">保存当前视图</el-button>
      <el-button v-if="defaultView !== undefined && (currentViewSelection === 'all' || selectedServerView === defaultView)"
        @click="clearDefaultView">取消默认</el-button>
      <el-button v-else :disabled="!selectedServerView" @click="setDefaultView">设为默认</el-button>
      <el-button :disabled="!selectedServerView" @click="deleteServerView">移除所选视图</el-button>
      <el-button v-if="overdueOnly" @click="overdueOnly = false">清除逾期筛选</el-button>
    </div>
    <el-drawer v-model="settingsOpen" title="项目设置" class="project-settings-drawer" size="min(592px, 100vw)"
      @closed="clearStageDrag">
      <template #header="{ titleId }">
        <div class="settings-heading">
          <h2 :id="titleId" class="settings-title">项目设置</h2>
          <p v-if="projectName" class="settings-project">{{ projectName }}</p>
        </div>
      </template>

      <el-tabs v-model="settingsTab" class="settings-tabs">
        <el-tab-pane name="stages">
          <template #label>
            <span class="settings-tab-label"><el-icon aria-hidden="true"><Grid /></el-icon>项目阶段</span>
          </template>
          <section class="settings-section" aria-label="阶段流程配置">
            <header class="settings-section-head">
              <div>
                <h3>阶段流程配置</h3>
                <p class="settings-description">调整阶段顺序会同步更新阶段看板。</p>
              </div>
              <el-button v-if="canMaintain" class="settings-primary" type="primary" :icon="Plus"
                :disabled="reorderingStages" @click="stageDialog = true">添加阶段</el-button>
            </header>
            <ol v-if="stages.length" class="settings-stage-list">
              <li v-for="(stage, index) in stages" :key="stage.id" class="stage-row"
                :data-drop-target="stageDropId === stage.id && draggedStageId !== stage.id"
                @dragover="hoverStage($event, stage.id)" @drop="dropStage($event, index)">
                <span v-if="canMaintain" class="settings-stage-grip" title="拖动调整阶段顺序" aria-hidden="true"
                  :draggable="!reorderingStages && !addingStage && !renamingStages.size"
                  @dragstart="startStageDrag($event, stage.id)" @dragend="clearStageDrag"></span>
                <span class="settings-stage-number" aria-hidden="true">{{ index + 1 }}</span>
                <el-input v-if="canMaintain" :model-value="stageNameDrafts[stage.id] ?? stage.name"
                  :aria-label="`阶段 ${index + 1} 名称`" maxlength="64"
                  :disabled="reorderingStages || renamingStages.has(stage.id)"
                  @update:model-value="stageNameDrafts[stage.id] = $event" @change="renameStage(stage, $event)" />
                <span v-else>{{ stage.name }}</span>
                <div v-if="canMaintain" class="settings-stage-actions">
                  <el-button class="settings-icon-button" text :icon="Top" aria-label="上移" title="上移阶段"
                    :disabled="reorderingStages || addingStage || renamingStages.size > 0 || index === 0"
                    @click="moveStage(index, -1)" />
                  <el-button class="settings-icon-button" text :icon="Bottom" aria-label="下移" title="下移阶段"
                    :disabled="reorderingStages || addingStage || renamingStages.size > 0 || index === stages.length - 1"
                    @click="moveStage(index, 1)" />
                  <el-button class="settings-icon-button settings-icon-danger" text :icon="Delete" aria-label="删除空阶段"
                    :title="tasks.some(task => task.stageId === stage.id) ? '请先移出阶段中的任务' : '删除空阶段'"
                    :disabled="reorderingStages || renamingStages.has(stage.id) || tasks.some(task => task.stageId === stage.id)"
                    @click="removeStage(stage)" />
                </div>
              </li>
            </ol>
            <p v-else class="settings-empty">暂无项目阶段</p>
          </section>
        </el-tab-pane>

        <el-tab-pane name="fields">
          <template #label>
            <span class="settings-tab-label"><el-icon aria-hidden="true"><Operation /></el-icon>自定义字段</span>
          </template>
          <section class="settings-section" aria-label="项目自定义字段">
            <header class="settings-section-head">
              <div>
                <h3>项目字段定义</h3>
                <p class="settings-description">为项目任务补充需要跟踪的信息。</p>
              </div>
            </header>
            <form v-if="canConfigureFields" class="settings-card settings-field-form" @submit.prevent="submitFieldDraft">
              <h4 class="settings-inline-heading">新增项目字段</h4>
              <div class="settings-inline-form">
                <el-input v-model="newFieldName" aria-label="字段名称" placeholder="字段名称（如：拾获地点）"
                  maxlength="64" :disabled="fieldSaving" />
                <el-select v-model="newFieldType" aria-label="字段类型" :disabled="fieldSaving">
                  <el-option v-for="(type, key) in fieldTypes" :key="key" :label="type.label" :value="key" />
                </el-select>
                <el-button class="settings-primary" type="primary" native-type="submit" :icon="Plus"
                  :loading="fieldSaving">添加字段</el-button>
              </div>
              <el-alert v-if="fieldError && !fieldDialog" :title="fieldError" type="error" :closable="false" show-icon />
            </form>
            <div>
              <h4 class="settings-list-heading">项目字段（{{ projectFields.length }}）</h4>
              <ul v-if="projectFields.length" class="settings-list">
                <li v-for="field in projectFields" :key="field.id" class="settings-list-row">
                  <el-icon aria-hidden="true"><component :is="fieldTypes[field.type].icon" /></el-icon>
                  <span>{{ field.name }}</span>
                  <span class="settings-type-tag">{{ fieldTypes[field.type].label }}</span>
                </li>
              </ul>
              <p v-else class="settings-empty">暂无自定义字段</p>
            </div>
          </section>
        </el-tab-pane>

        <el-tab-pane name="members">
          <template #label>
            <span class="settings-tab-label"><el-icon aria-hidden="true"><User /></el-icon>成员与角色</span>
          </template>
          <section class="settings-section" aria-label="项目成员">
            <header class="settings-section-head">
              <div>
                <h3>项目成员与角色</h3>
                <p class="settings-description">管理参与本项目的团队成员及其操作权限。</p>
              </div>
            </header>
            <form v-if="project.role === 'OWNER'" class="settings-card settings-inline-form" @submit.prevent="addMember">
              <el-select v-model="memberToAdd" filterable aria-label="添加团队成员"
                :class="{ 'settings-member-picker-empty': memberToAdd === undefined }"
                :placeholder="availableMembers.length ? '添加团队成员' : '暂无可添加的团队成员'" :disabled="savingMember">
                <el-option v-for="person in availableMembers" :key="person.id" :label="person.displayName" :value="person.id" />
              </el-select>
              <el-button class="settings-primary" type="primary" native-type="submit" :icon="User"
                :disabled="memberToAdd === undefined" :loading="savingMember">添加</el-button>
            </form>
            <div>
              <h4 class="settings-list-heading">项目成员列表（{{ projectMembers.length }}）</h4>
              <ul v-if="projectMembers.length" class="settings-list">
                <li v-for="member in projectMembers" :key="member.accountId" class="settings-list-row settings-member-row">
                  <span class="settings-avatar" :data-owner="member.role === 'OWNER'" aria-hidden="true">{{ member.displayName.slice(0, 2) }}</span>
                  <div class="settings-member-info">
                    <strong>{{ member.displayName }}</strong>
                    <span class="settings-description">{{ memberRoles[member.role].description }}</span>
                  </div>
                  <el-select v-if="project.role === 'OWNER' && member.role !== 'OWNER'" :model-value="member.role"
                    class="settings-member-role" :aria-label="`${member.displayName}的项目角色`" :disabled="savingMember"
                    @change="saveMemberRole(member.accountId, $event)">
                    <el-option :label="memberRoles.ADMIN.label" value="ADMIN" />
                    <el-option :label="memberRoles.MEMBER.label" value="MEMBER" />
                    <el-option :label="memberRoles.VIEWER.label" value="VIEWER" />
                  </el-select>
                  <span v-else class="settings-readonly-role">{{ memberRoles[member.role].label }}</span>
                </li>
              </ul>
              <p v-else class="settings-empty">暂无项目成员</p>
            </div>
          </section>
        </el-tab-pane>

        <el-tab-pane name="general">
          <template #label>
            <span class="settings-tab-label"><el-icon aria-hidden="true"><Setting /></el-icon>常规</span>
          </template>
          <section class="settings-section" aria-label="常规设置">
            <div class="settings-card settings-visibility">
              <div>
                <h3>项目可见范围</h3>
                <p class="settings-description">决定团队内其他成员是否可以浏览本项目。</p>
              </div>
              <el-select :model-value="project.visibility || 'SHARED'" aria-label="项目可见范围"
                :disabled="project.role !== 'OWNER' || savingVisibility" @change="setVisibility">
                <el-option label="团队共享" value="SHARED" />
                <el-option label="仅项目成员可见" value="PRIVATE" />
              </el-select>
            </div>
            <div>
              <h3 class="settings-list-heading">扩展配置</h3>
              <div class="settings-links">
                <router-link class="settings-card settings-link" :to="{ name: 'project-planning', params: { projectId } }">
                  <el-icon aria-hidden="true"><Grid /></el-icon>
                  <span><strong>周期与模块</strong><span class="settings-description">管理迭代、模块和里程碑。</span></span>
                  <el-icon aria-hidden="true"><ArrowRight /></el-icon>
                </router-link>
                <router-link class="settings-card settings-link" :to="{ name: 'project-operations', params: { projectId } }">
                  <el-icon aria-hidden="true"><TrendCharts /></el-icon>
                  <span><strong>计划基线与运营</strong><span class="settings-description">管理项目基线、审批和工时。</span></span>
                  <el-icon aria-hidden="true"><ArrowRight /></el-icon>
                </router-link>
              </div>
            </div>
            <div v-if="canMaintain" class="settings-card settings-danger">
              <div>
                <h3>删除项目</h3>
                <p class="settings-description">删除后，项目中的阶段、任务及相关记录无法恢复。</p>
              </div>
              <el-button class="settings-danger-button" type="danger" :loading="deleting"
                @click="removeProject">删除项目</el-button>
            </div>
          </section>
        </el-tab-pane>
      </el-tabs>

      <template #footer>
        <div class="settings-footer">
          <span class="settings-description">更改会自动保存至当前项目。</span>
          <el-button class="settings-close" @click="settingsOpen = false">关闭</el-button>
        </div>
      </template>
    </el-drawer>

    <div v-if="mode === 'list'" class="v2-table-panel">
      <el-table :data="filteredTasks" empty-text="没有匹配的任务">
        <el-table-column prop="title" label="标题" min-width="140" />
        <el-table-column label="优先级" width="100">
        <template #default="{ row }">{{ PRIORITY_LABELS[row.priority as TaskPriority] }}</template>
      </el-table-column>
      <el-table-column prop="dueDate" label="截止日期" width="155">
        <template #default="{ row }">
          {{ row.dueDate || '—' }}
          <el-tag v-if="isOverdue(row, teamToday)" size="small" type="danger">逾期</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="assigneeName" label="负责人" width="140" />
        <el-table-column label="阶段" width="140">
          <template #default="{ row }">
            {{ stages.find((item) => item.id === row.stageId)?.name || row.stageId }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="120">
          <template #default="{ row }">
            <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="router.push(`/tasks/${row.id}`)">打开</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div v-else class="board" aria-label="任务看板">
      <section v-for="column in boardColumns" :key="column.value" class="col" :data-status="column.value"
        @dragover="draggedTask && canMoveTask(draggedTask, column.value) && $event.preventDefault()" @drop="dropTask($event, column.value)">
        <div class="col-title">
          <span>{{ column.label }}</span><span class="count">{{ column.tasks.length }}</span>
          <el-button v-if="canMaintain && stages.length && column.value !== 'REVIEW' && (column.value !== 'DONE' || !doneCreationHint)"
            link :aria-label="'在' + column.label + '新建任务'"
            @click="typeof column.value === 'number' ? openTaskDialog(column.value, 'TODO', true) : openTaskDialog(undefined, column.value)">＋</el-button>
        </div>
        <p v-if="canMaintain && column.value === 'DONE' && doneCreationHint" class="column-empty">{{ doneCreationHint }}</p>
        <article v-for="task in column.tasks" :key="task.id" class="task-card"
          :draggable="canMaintain && (mode === 'stage' || task.status !== 'REVIEW')" @dragstart="draggedTask = task; $event.dataTransfer?.setData('text/plain', String(task.id))" @dragend="draggedTask = undefined">
          <div class="task-top">
            <span>#{{ task.id }}</span>
            <el-tag size="small" :type="task.priority === 'URGENT' ? 'danger' : statusType(task.status)">
              {{ task.priority === 'URGENT' ? '紧急' : statusLabel(task.status) }}
            </el-tag>
          </div>
          <router-link class="task-title" :to="`/tasks/${task.id}`">{{ task.title }}</router-link>
          <p v-if="task.description" class="task-description">{{ task.description }}</p>
          <div class="meta">
            <span class="assignee"><span class="avatar" aria-hidden="true">{{ task.assigneeName?.slice(0, 2) || '?' }}</span>{{ task.assigneeName }}</span>
            <span :class="{ overdue: isOverdue(task, teamToday) }">{{ isOverdue(task, teamToday) ? '逾期 · ' : '' }}{{ task.dueDate || '未设置截止日期' }}</span>
          </div>
          <div class="task-top">
            <span>{{ PRIORITY_LABELS[task.priority] }}</span>
            <div v-if="canMaintain" class="task-actions">
              <el-button v-if="canMoveTask(task, 'DONE')" link size="small" :disabled="moving.has(task.id)" @click="moveTask(task, 'DONE')">✓ 完成</el-button>
              <el-dropdown v-if="mode === 'stage' || task.status !== 'REVIEW'" trigger="click" @command="moveTask(task, $event)">
                <el-button link size="small" :disabled="moving.has(task.id)">移动</el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item v-for="target in taskMoveTargets" :key="target.value" :command="target.value"
                      :disabled="target.value === column.value">{{ target.label }}</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </div>
        </article>
        <p v-if="!column.tasks.length" class="column-empty">暂无任务</p>
      </section>
      <el-button v-if="canMaintain && stages.length && mode === 'stage'" class="add-stage" @click="stageDialog = true">＋ 添加阶段</el-button>
      <p v-if="!boardColumns.length" class="column-empty">暂无阶段</p>
    </div>

    <el-dialog v-model="fieldDialog" append-to-body title="添加项目字段" width="min(420px, calc(100vw - 32px))"
      @closed="fieldError = ''"
      :show-close="!fieldSaving" :close-on-click-modal="false" :close-on-press-escape="!fieldSaving">
      <el-form label-position="top" :disabled="fieldSaving" @submit.prevent="addProjectField">
        <el-form-item label="字段名称" for="project-field-name">
          <el-input id="project-field-name" v-model="fieldForm.name" maxlength="64" />
        </el-form-item>
        <el-form-item v-if="fieldForm.type === 'SINGLE_SELECT'" label="选项" for="project-field-options">
          <el-input id="project-field-options" v-model="fieldForm.options" type="textarea" :rows="4"
            placeholder="每行填写一个选项，最多 50 项" />
        </el-form-item>
      </el-form>
      <el-alert v-if="fieldError" :title="fieldError" type="error" :closable="false" />
      <template #footer>
        <el-button :disabled="fieldSaving" @click="fieldDialog = false">取消</el-button>
        <el-button type="primary" :loading="fieldSaving" @click="addProjectField">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="stageDialog" append-to-body title="添加阶段" width="min(360px, calc(100vw - 32px))">
      <el-input v-model="stageName" aria-label="阶段名称" placeholder="阶段名称" maxlength="64" @keyup.enter="addStage" />
      <template #footer>
        <el-button @click="stageDialog = false">取消</el-button>
        <el-button type="primary" :disabled="!stageName.trim() || reorderingStages" :loading="addingStage" @click="addStage">添加</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="taskDialog" title="新建任务" width="min(440px, calc(100vw - 32px))">
      <el-alert v-if="newTaskStatus === 'DONE' && doneCreationHint" type="warning" :title="doneCreationHint" :closable="false" />
      <p v-else class="task-number-hint">任务编号由系统生成，创建后显示在看板卡片上。</p>
      <el-form label-position="top">
        <el-form-item label="标题" required>
          <el-input v-model="taskForm.title" maxlength="128" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="taskForm.description" type="textarea" :rows="3" maxlength="2000" placeholder="写明要交付的成果和完成条件" />
        </el-form-item>
        <el-form-item label="阶段" required>
          <el-select v-model="taskForm.stageId" style="width: 100%">
            <el-option v-for="stage in stages" :key="stage.id" :label="stage.name" :value="stage.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="负责人" required>
          <el-select
            v-if="session.membersFromApi || session.members.length"
            v-model="taskForm.assigneeId"
            style="width: 100%"
          >
            <el-option
              v-for="person in assignableMembers"
              :key="person.id"
              :label="`${person.displayName} (#${person.id})`"
              :value="person.id"
            />
          </el-select>
          <el-input
            v-if="!session.membersFromApi"
            v-model="taskForm.assigneeInput"
            placeholder="或填写已知用户 ID"
            style="margin-top: 8px"
          />
        </el-form-item>
        <details class="task-planning">
          <summary>排期和优先级（可选）</summary>
          <el-form-item label="优先级">
            <el-select v-model="taskForm.priority">
              <el-option v-for="(label, value) in PRIORITY_LABELS" :key="value" :value="value" :label="label" />
            </el-select>
          </el-form-item>
          <el-form-item label="开始日期"><el-input v-model="taskForm.startDate" type="date" /></el-form-item>
          <el-form-item label="截止日期"><el-input v-model="taskForm.dueDate" type="date" /></el-form-item>
        </details>
      </el-form>
      <template #footer>
        <el-button @click="taskDialog = false">取消</el-button>
        <el-button type="primary" :disabled="!taskForm.title.trim() || (newTaskStatus === 'DONE' && !!doneCreationHint)"
          :loading="creatingTask" @click="createTask">创建任务</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.v2-page { max-width: none; min-width: 0; color: #17233a; }
.project-header, .project-title, .actions, .project-views, .project-overview {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.project-header { justify-content: space-between; padding: 8px 0 14px; }
.project-setup {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 16px;
  padding: 16px;
  margin-bottom: 12px;
}
.project-setup h2 { margin: 0 0 5px; font-size: 16px; }
.project-setup p { margin: 0; color: var(--el-text-color-secondary); font-size: 14px; }
.project-title h1 { margin: 0; font-size: 24px; overflow-wrap: anywhere; }
.project-title a { border-radius: 7px; background: #eef2f8; color: #445573; padding: 5px 9px; text-decoration: none; }
.avatar-stack { display: flex; background: none; border: 0; cursor: pointer; padding: 0 4px; }
.avatar {
  display: inline-grid;
  place-items: center;
  flex: none;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: #514bd7;
  color: #fff;
  font-size: 11px;
}
.avatar-stack .avatar { width: 34px; height: 34px; border: 2px solid white; margin-left: -6px; }
.avatar-stack .avatar:nth-child(even) { background: #087f79; }
.project-views { border-bottom: 1px solid #dfe6f1; gap: 6px; }
.project-views button, .project-views a {
  padding: 11px 9px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  font: inherit;
  color: #445573;
  text-decoration: none;
  cursor: pointer;
}
.project-views button[aria-pressed="true"] { border-bottom-color: #514bd7; color: #4039ce; font-weight: 700; }
.review-panel { margin: 14px 0 10px; }
.overview-card {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 10px;
  border: 1px solid #dfe6f1;
  border-radius: 8px;
  background: #fff;
  color: #435777;
  cursor: pointer;
}
.overview-card.active { border-color: #514bd7; color: #4039ce; background: #eef0ff; }
.task-filters {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  padding: 12px 0;
  border-bottom: 1px solid #dfe6f1;
}
.task-filters-advanced { padding-top: 0; }
.task-filters > .el-select { width: 150px; }
.task-filters > .el-input { width: min(100%, 250px); }
.actions :deep(.el-button), .task-filters :deep(.el-button) { margin-left: 0; }
.board {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  overflow-x: auto;
  padding: 18px 2px 16px;
}
.col {
  flex: 1 0 235px;
  min-width: 0;
  min-height: 112px;
  padding: 11px;
  border: 1px solid #dfe6f1;
  border-radius: 15px;
  background: #f0f3f9;
  --status-color: #7788a3;
}
.add-stage { flex: none; }
.task-number-hint { margin: 0 0 14px; font-size: 13px; }
.task-planning summary { cursor: pointer; }
.task-planning[open] summary { margin-bottom: 12px; }
.col[data-status="DOING"] { --status-color: #347af0; }
.col[data-status="REVIEW"] { --status-color: #bd7200; }
.col[data-status="DONE"] { --status-color: #13805b; }
.col-title, .task-top, .meta, .assignee, .task-actions {
  display: flex;
  align-items: center;
  gap: 7px;
}
.col-title { margin-bottom: 10px; font-size: 14px; font-weight: 700; }
.col-title::before { content: ''; width: 8px; height: 8px; border-radius: 50%; background: var(--status-color); }
.col-title .el-button { margin-left: auto; }
.count { background: #e1e7f3; border-radius: 10px; padding: 1px 7px; }
.task-card { position: relative;
  padding: 12px;
  margin-bottom: 9px;
  border: 1px solid #dfe6f1;
  border-radius: 12px;
  background: #fff;
  box-shadow: 0 1px 2px #2433500d;
}
.task-card:hover { border-color: #aaa7ee; }
.task-card:focus-within { border-color: #7773cb; }
.task-top, .meta { justify-content: space-between; flex-wrap: wrap; color: #526583; font-size: 12px; }
.task-title { display: inline-block; margin-top: 7px; color: #17233a; font-weight: 700; overflow-wrap: anywhere; text-decoration: none; }
.task-description { margin: 6px 0 0; color: #526583; font-size: 13px; overflow: hidden; display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 2; overflow-wrap: anywhere; }
.meta { border-top: 1px solid #edf0f6; margin-top: 10px; padding: 8px 0; }
.overdue { color: #b42639; font-weight: 700; }
.column-empty { color: #526583; font-size: 13px; }
.v2-table-panel { overflow-x: auto; }
</style>
