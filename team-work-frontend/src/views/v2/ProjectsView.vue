<script setup lang="ts">
import { Folder } from '@element-plus/icons-vue'
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { projectApi } from '../../api/client'
import { ApiError } from '../../api/http'
import type { Project } from '../../api/types'
import { useSessionStore } from '../../stores/session'
import ProjectCreateDialog from '../../components/ProjectCreateDialog.vue'

const session = useSessionStore()
const router = useRouter()
const projects = ref<Project[]>([])
const dialog = ref(false)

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

onMounted(load)
</script>

<template>
  <div class="v2-page">
    <header class="v2-page-header">
      <div>
        <h1 class="v2-title">项目</h1>
        <p class="v2-subtitle">按项目组织阶段与任务</p>
      </div>
      <el-button v-if="session.isCreator" type="primary" @click="dialog = true">新建项目</el-button>
    </header>

    <div v-if="projects.length" class="project-cards v2-stagger">
      <div
        v-for="project in projects"
        :key="project.id"
        class="v2-card v2-card--clickable v2-project-tile"
        role="button"
        tabindex="0"
        @click="router.push(`/projects/${project.id}`)"
        @keydown.enter.self="router.push(`/projects/${project.id}`)"
        @keydown.space.self.prevent
        @keyup.space.self.prevent="router.push(`/projects/${project.id}`)"
      >
        <div class="project-heading">
          <span class="project-icon"><el-icon><Folder /></el-icon></span>
          <strong :title="project.name">{{ project.name }}</strong>
        </div>
        <div class="project-footer">
          <div class="project-properties">
            <el-tag size="small">{{ project.visibility === 'PRIVATE' ? '私人' : '共享' }}</el-tag>
            <el-tag v-if="project.role" size="small" type="info">{{ project.role }}</el-tag>
          </div>
          <el-button
            v-if="session.isCreator"
            class="project-rename"
            link
            aria-label="重命名项目"
            @click.stop="rename(project)"
            @keydown.enter.stop
          >
            重命名
          </el-button>
        </div>
      </div>
    </div>
    <div v-else class="v2-empty">还没有项目</div>

    <ProjectCreateDialog v-model="dialog" @created="projects.push($event)" />
  </div>
</template>

<style scoped>
.project-cards {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
}

.v2-project-tile {
  box-sizing: border-box;
  flex: 0 0 auto;
  inline-size: max-content;
  max-inline-size: 100%;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  grid-template-rows: 1fr auto;
  gap: 12px;
  min-width: 0;
  padding: 12px 14px;
}

.project-heading {
  display: flex;
  align-items: center;
  align-self: start;
  gap: 12px;
  min-width: 0;
}

.project-heading strong {
  min-width: 0;
  overflow-wrap: anywhere;
}

.project-footer,
.project-properties {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}

.project-rename {
  margin-inline-start: auto;
}

.project-icon { display: grid; place-items: center; flex: 0 0 34px; height: 34px; background: #eaf1ff; border-radius: 7px; }
</style>
