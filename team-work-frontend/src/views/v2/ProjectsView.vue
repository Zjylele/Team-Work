<script setup lang="ts">
import { Document, Folder, Search } from '@element-plus/icons-vue'
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { projectApi } from '../../api/client'
import { ApiError } from '../../api/http'
import type { Project } from '../../api/types'
import { useSessionStore } from '../../stores/session'
import ProjectCreateDialog from '../../components/ProjectCreateDialog.vue'
import { agentDraftStorageKey } from '../../components/agentDraftStorage'

const session = useSessionStore()
const projects = ref<Project[]>([])
const dialog = ref(false)
const hasDraft = ref(false)
const query = ref('')
const filter = ref<'ALL' | 'SHARED' | 'PRIVATE'>('ALL')
const roleLabels = { OWNER: '所有者', ADMIN: '管理员', MEMBER: '成员', VIEWER: '只读成员' }
const filters = computed(() => [
  { value: 'ALL', label: '全部项目', count: projects.value.length },
  { value: 'SHARED', label: '团队可见', count: projects.value.filter(project => project.visibility !== 'PRIVATE').length },
  { value: 'PRIVATE', label: '私有项目', count: projects.value.filter(project => project.visibility === 'PRIVATE').length },
] as const)
const visibleProjects = computed(() => {
  const term = query.value.trim().toLocaleLowerCase()
  return projects.value.filter(project => (filter.value === 'ALL' || (project.visibility ?? 'SHARED') === filter.value)
    && project.name.toLocaleLowerCase().includes(term))
})

async function load() {
  try {
    projects.value = await projectApi.list()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '无法加载项目')
  }
}

async function rename(project: Project) {
  try {
    const { value } = await ElMessageBox.prompt('输入新的项目名称', '重命名项目', {
      inputValue: project.name,
      inputValidator: (value) => value.trim().length > 0 && value.trim().length <= 64,
      inputErrorMessage: '请输入 1–64 个字符',
      confirmButtonText: '保存',
      cancelButtonText: '取消',
    })
    const updated = await projectApi.rename(project.id, value.trim())
    projects.value = projects.value.map((item) => item.id === updated.id ? updated : item)
    ElMessage.success('项目名称已更新')
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      ElMessage.error(error instanceof ApiError ? error.message : '重命名失败')
    }
  }
}

onMounted(() => {
  void load()
  try {
    hasDraft.value = !!sessionStorage.getItem(agentDraftStorageKey(session.account?.id, session.team?.id))
  } catch {
    hasDraft.value = false
  }
  window.addEventListener('teamwork:agent-executed', load)
})
onBeforeUnmount(() => window.removeEventListener('teamwork:agent-executed', load))
</script>

<template>
  <div class="v2-page">
    <header class="v2-page-header">
      <div>
        <h1 class="v2-title">项目</h1>
        <p class="v2-subtitle">共 {{ projects.length }} 个可见项目</p>
      </div>
      <div v-if="session.isCreator" class="project-actions">
        <RouterLink class="document-entry" :to="{ name: 'agent-draft' }"><el-icon><Document /></el-icon>从文档建项目</RouterLink>
        <el-button type="primary" @click="dialog = true">＋ 新建项目</el-button>
      </div>
    </header>

    <div class="project-filters">
      <div role="group" aria-label="筛选项目可见性" class="filters">
        <button v-for="item in filters" :key="item.value" type="button" :aria-pressed="filter === item.value"
          @click="filter = item.value">{{ item.label }} ({{ item.count }})</button>
      </div>
      <el-input v-model="query" clearable placeholder="搜索项目名称" aria-label="搜索项目名称" :prefix-icon="Search" />
    </div>
    <div v-if="visibleProjects.length" class="project-table-scroll">
      <table class="project-table">
        <thead><tr><th scope="col">项目名称</th><th scope="col">可见性</th><th scope="col">我的角色</th><th v-if="session.isCreator" scope="col">操作</th></tr></thead>
        <tbody>
          <tr v-for="project in visibleProjects" :key="project.id">
            <th scope="row">
              <RouterLink :to="{ name: 'project', params: { projectId: project.id } }">
                <el-icon><Folder /></el-icon><strong>{{ project.name }}</strong>
              </RouterLink>
            </th>
            <td><span class="visibility">{{ project.visibility === 'PRIVATE' ? '私有项目' : '团队可见' }}</span></td>
            <td>{{ project.role ? roleLabels[project.role] : '—' }}</td>
            <td v-if="session.isCreator"><el-button link aria-label="重命名项目" @click="rename(project)">重命名</el-button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else class="v2-empty">{{ projects.length ? '没有匹配的项目' : '还没有项目' }}</div>
    <section v-if="hasDraft && session.isCreator" class="saved-draft">
      <el-icon><Document /></el-icon>
      <div><strong>已保存的立项示例草案</strong><small>前端预览 · 保存在当前标签页</small></div>
      <RouterLink class="document-entry" :to="{ name: 'agent-draft' }">继续编辑草案</RouterLink>
    </section>

    <ProjectCreateDialog v-model="dialog" @created="projects.push($event)" />
  </div>
</template>

<style scoped>
.v2-page { gap: 18px; }
.project-actions, .filters { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.document-entry { display: inline-flex; align-items: center; gap: 6px; color: var(--color-primary-text); background: var(--color-muted); border: 1px solid var(--color-border); border-radius: 8px; padding: 7px 10px; text-decoration: none; font-weight: 650; font-size: 13px; }
.document-entry:hover { border-color: var(--color-primary); }
.project-filters { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; }
.project-filters .el-input { max-width: 17rem; }
.filters button { border: 1px solid var(--color-border); background: var(--color-card); color: inherit; padding: 5px 10px; border-radius: 1rem; font: inherit; font-size: 13px; cursor: pointer; }
.filters button[aria-pressed='true'] { color: var(--color-primary-text); background: var(--color-muted); border-color: transparent; }
.project-table-scroll { border: 1px solid var(--color-border); border-radius: 12px; overflow-x: auto; background: var(--color-card); }
.project-table { border-collapse: collapse; width: 100%; text-align: left; font-size: 13px; }
.project-table th, .project-table td { padding: 13px 12px; }
.project-table thead { color: var(--color-muted-foreground); background: var(--color-muted); }
.project-table tbody tr { border-top: 1px solid var(--color-border); }
.project-table tbody tr:hover { background: var(--color-background); }
.project-table tbody th { width: 46%; }
.project-table td { white-space: nowrap; }
.project-table a { display: inline-flex; align-items: center; gap: 8px; color: inherit; text-decoration: none; }
.project-table a:hover { color: var(--color-primary-text); text-decoration: underline; }
.project-table a .el-icon { color: var(--color-primary-text); flex: none; }
.project-table a strong { overflow-wrap: anywhere; }
.visibility { display: inline-block; padding: 3px 8px; border-radius: 1rem; background: var(--color-muted); color: var(--color-primary-text); font-size: 12px; }
.saved-draft { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; padding: 14px; background: var(--color-card); border: 1px solid var(--color-border); border-radius: 12px; }
.saved-draft > .el-icon { color: var(--color-primary-text); font-size: 20px; }
.saved-draft div { flex: 1; }
.saved-draft small { display: block; color: var(--color-muted-foreground); margin-top: 3px; }
</style>
