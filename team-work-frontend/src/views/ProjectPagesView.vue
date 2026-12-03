<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { getCalendarContext, isOverdue } from '../api/calendarContext'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CircleCheck, Clock, Document, List, Plus, Search, Warning } from '@element-plus/icons-vue'
import { taskApi } from '../api/client'
import { del, get, post, put } from '../api/http'
import type { Task } from '../api/types'
import { useSessionStore } from '../stores/session'
import { parseProjectPageContent } from '../utils/projectPageContent'
import '../styles/project-workspace.css'

interface Page {
  id: number
  title: string
  content: string
}

const route = useRoute()
const session = useSessionStore()
const projectId = computed(() => Number(route.params.projectId))
const endpoint = computed(() => '/api/projects/' + projectId.value + '/pages')
const pages = ref<Page[]>([])
const tasks = ref<Task[]>([])
const selected = ref<Page>()
const editing = ref(false)
const busy = ref(false)
const loading = ref(false)
const error = ref('')
const title = ref('')
const content = ref('')
const search = ref('')
const drawerOpen = ref(false)
const teamToday = ref<string>()
const calendarFailed = ref(false)
const contentLimit = 16000
const acceptanceTable = [
  '| 功能编号 | 验收操作及预期结果 | 实测结果与证据位置 | 验收人及日期 | 结论 | 修正与复验 |',
  '| --- | --- | --- | --- | --- | --- |',
  '| F1 | 待填写 | 待填写 | 待填写 | 待验收 | 待填写 |',
].join('\n')
const previewBlocks = computed(() => parseProjectPageContent(selected.value?.content || '暂无正文'))

const visiblePages = computed(() => {
  const query = search.value.trim().toLocaleLowerCase()
  return pages.value.filter(page => page.title.toLocaleLowerCase().includes(query))
})
const taskStats = computed(() => {
  const done = tasks.value.filter(task => task.status === 'DONE').length
  const doing = tasks.value.filter(task => task.status === 'DOING').length
  const review = tasks.value.filter(task => task.status === 'REVIEW').length
  const overdue = teamToday.value
    ? tasks.value.filter(task => isOverdue(task, teamToday.value)).length
    : '—'
  const rate = tasks.value.length ? Math.round(done / tasks.value.length * 100) : 0
  return [
    { label: '总任务数', value: tasks.value.length, detail: `${tasks.value.length - done - doing - review} 项待开始`, icon: List, tone: 'indigo' },
    { label: '进行中 / 待验收', value: `${doing} / ${review}`, detail: `${doing + review} 项正在流转`, icon: Clock, tone: 'blue' },
    { label: '已完成交付', value: done, detail: `任务完成率 ${rate}%`, icon: CircleCheck, tone: 'green' },
    { label: '逾期未完成', value: overdue, detail: teamToday.value ? '按团队日期统计' : calendarFailed.value ? '无法获取团队日期' : '正在获取团队日期', icon: Warning, tone: 'amber' },
  ]
})

function preview(page: Page) {
  selected.value = page
  editing.value = false
  drawerOpen.value = true
}

async function load() {
  const url = endpoint.value
  loading.value = true
  error.value = ''
  try {
    const [documents, items] = await Promise.all([get<Page[]>(url), taskApi.list(projectId.value)])
    if (url !== endpoint.value) return
    pages.value = documents
    tasks.value = items
  } catch (cause) {
    if (url === endpoint.value) error.value = cause instanceof Error ? cause.message : '加载失败'
  } finally {
    if (url === endpoint.value) loading.value = false
  }
}

function edit(page?: Page) {
  selected.value = page
  title.value = page?.title ?? ''
  content.value = page?.content ?? ''
  editing.value = true
  drawerOpen.value = true
}

function cancelEdit() {
  editing.value = false
  if (!selected.value) drawerOpen.value = false
}

function insertAcceptanceTable() {
  const next = content.value ? content.value + '\n\n' + acceptanceTable : acceptanceTable
  if (next.length > contentLimit) {
    ElMessage.warning('正文剩余空间不足，无法插入验收表格')
    return
  }
  content.value = next
}

async function save() {
  if (!title.value.trim() || busy.value) return
  busy.value = true
  const url = endpoint.value
  try {
    const body = { title: title.value.trim(), content: content.value }
    if (selected.value) {
      await put<void>(url + '/' + selected.value.id, body)
      if (url === endpoint.value) selected.value = { ...selected.value, ...body }
    } else {
      const page = await post<Page>(url, body)
      if (url === endpoint.value) selected.value = page
    }
    if (url !== endpoint.value) return
    editing.value = false
    await load()
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? cause.message : '保存失败')
  } finally {
    busy.value = false
  }
}

async function remove(page: Page) {
  if (busy.value) return
  busy.value = true
  const url = endpoint.value
  try {
    await ElMessageBox.confirm('删除后无法恢复。', '删除项目文档', {
      confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning',
    })
    if (url !== endpoint.value) return
    await del<void>(url + '/' + page.id)
    if (url !== endpoint.value) return
    selected.value = undefined
    drawerOpen.value = false
    await load()
  } catch (cause) {
    if (cause !== 'cancel' && cause !== 'close') {
      ElMessage.error(cause instanceof Error ? cause.message : '删除失败')
    }
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  try {
    teamToday.value = (await getCalendarContext()).today
  } catch {
    calendarFailed.value = true
  }
})

watch(projectId, () => {
  pages.value = []
  tasks.value = []
  selected.value = undefined
  editing.value = false
  drawerOpen.value = false
  search.value = ''
  void load()
}, { immediate: true })
</script>

<template>
  <section v-loading="loading" class="project-workspace project-pages">
    <RouterLink class="back-button" :to="{ name: 'project', params: { projectId } }">返回</RouterLink>
    <header class="pw-header">
      <h1>项目文档与交付统计</h1>
      <el-button v-if="session.isCreator" :icon="Plus" :disabled="busy || editing" type="primary" @click="edit()">新建文档</el-button>
    </header>
    <div v-if="error" class="docs-error">
      <el-alert :title="error" type="error" :closable="false" />
      <el-button :disabled="loading" @click="load">重试</el-button>
    </div>
    <template v-else-if="!loading || pages.length || tasks.length">
      <section class="docs-overview" aria-labelledby="docs-overview-title">
        <header class="pw-panel-head">
          <h2 id="docs-overview-title">任务交付概览</h2>
        </header>
        <div class="pw-stats">
          <div v-for="stat in taskStats" :key="stat.label" class="pw-stat">
            <div class="docs-stat-label">
              <span>{{ stat.label }}</span>
              <el-icon class="docs-icon" :data-tone="stat.tone"><component :is="stat.icon" /></el-icon>
            </div>
            <strong>{{ stat.value }}</strong>
            <small>{{ stat.detail }}</small>
          </div>
        </div>
      </section>
      <section class="pw-panel docs-library" aria-labelledby="docs-library-title">
        <header class="pw-panel-head docs-library-head">
          <div>
            <h2 id="docs-library-title">项目知识库</h2>
            <p class="pw-muted">共 {{ pages.length }} 份文档</p>
          </div>
          <el-input v-model="search" class="docs-search" :prefix-icon="Search" placeholder="搜索文档标题" aria-label="搜索文档标题" clearable />
        </header>
        <el-empty v-if="!visiblePages.length" :image-size="84" :description="search.trim() ? '没有匹配的文档' : '暂无项目文档'" />
        <ul v-else class="docs-list">
          <li v-for="page in visiblePages" :key="page.id" class="docs-row">
            <button type="button" class="docs-entry" :disabled="busy || editing" @click="preview(page)">
              <el-icon class="docs-icon"><Document /></el-icon>
              <span>
                <strong>{{ page.title }}</strong>
                <small v-if="page.content.trim()" class="pw-muted">{{ page.content.trim() }}</small>
              </span>
              <span class="docs-preview">预览</span>
            </button>
          </li>
        </ul>
      </section>
    </template>

    <el-drawer v-model="drawerOpen" size="min(100%, 680px)"
      :title="editing ? (selected ? '编辑文档' : '新建文档') : '文档预览'"
      :close-on-click-modal="!editing && !busy" :close-on-press-escape="!busy"
      :show-close="!busy" @close="editing = false">
        <el-form v-if="editing" label-position="top" @submit.prevent="save">
          <el-form-item label="标题" required>
            <el-input v-model="title" maxlength="120" :disabled="busy" />
          </el-form-item>
          <el-form-item label="正文">
            <div class="page-editor">
              <div class="editor-toolbar">
                <el-button size="small" :disabled="busy" @click="insertAcceptanceTable">插入验收表格</el-button>
                <span>可编辑或粘贴 Markdown 表格，保存后查看表格效果。</span>
              </div>
              <el-input v-model="content" aria-label="正文" type="textarea" :rows="10" :maxlength="contentLimit" :disabled="busy" />
            </div>
          </el-form-item>
          <el-button type="primary" native-type="submit" :loading="busy" :disabled="!title.trim()">保存</el-button>
          <el-button :disabled="busy" @click="cancelEdit">取消</el-button>
        </el-form>
        <article v-else-if="selected">
          <h2>{{ selected.title }}</h2>
          <template v-for="(block, index) in previewBlocks" :key="index">
            <p v-if="block.kind === 'text'" class="page-content">{{ block.text }}</p>
            <div v-else class="page-table">
              <table>
                <thead><tr><th v-for="(header, column) in block.headers" :key="column" scope="col">{{ header }}</th></tr></thead>
                <tbody>
                  <tr v-for="(row, rowIndex) in block.rows" :key="rowIndex">
                    <td v-for="(cell, column) in row" :key="column">{{ cell }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </template>
          <template v-if="session.isCreator">
            <el-button :disabled="busy" @click="edit(selected)">编辑</el-button>
            <el-button type="danger" plain :loading="busy" @click="remove(selected)">删除</el-button>
          </template>
        </article>
    </el-drawer>
  </section>
</template>

<style scoped>
.project-pages { min-height: 200px; }
.docs-overview { display: grid; gap: 12px; }
.docs-error { display: flex; align-items: center; gap: 12px; }
.docs-stat-label { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-size: 14px; font-weight: 600; }
.docs-icon { width: 36px; height: 36px; flex: 0 0 36px; border-radius: 9px; background: var(--pw-tint); color: var(--pw-accent); font-size: 18px; }
.docs-icon[data-tone='blue'] { background: color-mix(in srgb, #0284c7 12%, var(--pw-card)); color: #0284c7; }
.docs-icon[data-tone='green'] { background: color-mix(in srgb, #059669 12%, var(--pw-card)); color: #059669; }
.docs-icon[data-tone='amber'] { background: color-mix(in srgb, #d97706 12%, var(--pw-card)); color: #d97706; }
.docs-library-head { padding: 18px 20px; border-bottom: 1px solid var(--pw-border); }
.docs-library-head p { margin: 4px 0 0; }
.docs-search { width: min(100%, 300px); }
.docs-list { padding: 0; margin: 0; list-style: none; }
.docs-row + .docs-row { border-top: 1px solid var(--pw-border); }
.docs-entry {
  display: grid;
  width: 100%;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  border: 0;
  padding: 15px 20px;
  background: transparent;
  color: inherit;
  cursor: pointer;
  font: inherit;
  text-align: left;
}
.docs-row:last-child .docs-entry { border-radius: 0 0 14px 14px; }
.docs-entry:hover:not(:disabled) { background: var(--pw-tint); }
.docs-entry:focus-visible { outline: 2px solid var(--pw-accent); outline-offset: -2px; }
.docs-entry:disabled { cursor: default; }
.docs-entry strong { display: block; overflow-wrap: anywhere; font-size: 14px; }
.docs-entry small { display: block; margin-top: 3px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.docs-preview { color: var(--pw-accent); font-size: 13px; font-weight: 600; }

.page-editor { width: 100%; }
.editor-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 12px; margin-bottom: 8px; }
.editor-toolbar span { font-size: 13px; line-height: 1.5; }
.page-table { overflow-x: auto; margin: 12px 0; }
.page-table table { width: 100%; border-collapse: collapse; }
.page-table th, .page-table td {
  min-width: 80px;
  padding: 8px 10px;
  border: 1px solid var(--pw-border);
  overflow-wrap: anywhere;
  text-align: left;
  vertical-align: top;
}
.page-table th { background: var(--pw-tint); }
.page-content {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.7;
}
</style>
