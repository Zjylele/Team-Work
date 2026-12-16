<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { projectApi } from '../api/client'
import { ApiError } from '../api/http'
import type { Project } from '../api/types'
import { useSessionStore } from '../stores/session'
import ProjectCreateDialog from '../components/ProjectCreateDialog.vue'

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
  <div>
    <div class="head">
      <h1>项目</h1>
      <div v-if="session.isCreator">
        <RouterLink :to="{ name: 'agent-draft' }">从文档建项目</RouterLink>
        <el-button type="primary" style="margin-inline-start: 12px" @click="dialog = true">新建项目</el-button>
      </div>
    </div>
    <div class="grid">
      <el-card
        v-for="project in projects"
        :key="project.id"
        shadow="never"
        class="item"
        @click="router.push(`/projects/${project.id}`)"
      >
        {{ project.name }} <el-tag size="small">{{ project.visibility==='PRIVATE'?'私人':'共享' }}</el-tag><el-tag v-if="project.role" size="small" type="info">{{project.role}}</el-tag>
        <el-button
          v-if="session.isCreator"
          link
          aria-label="重命名项目"
          @click.stop="rename(project)"
          @keydown.enter.stop
        >
          重命名
        </el-button>
      </el-card>
      <div v-if="!projects.length" class="empty">还没有项目</div>
    </div>
    <ProjectCreateDialog v-model="dialog" @created="projects.push($event)" />
  </div>
</template>

<style scoped>
.head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 16px;
}
h1 {
  margin: 0;
  font-size: 22px;
}
.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 12px;
}
.item {
  border-radius: 8px;
  cursor: pointer;
}
.item:hover {
  border-color: #3f76ff;
}
.empty {
  color: #6b7280;
}
</style>
