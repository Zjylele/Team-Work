<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { projectApi } from '../api/client'
import { ApiError } from '../api/http'
import type { Project, ProjectTemplate } from '../api/types'

const open = defineModel<boolean>({ required: true })
const emit = defineEmits<{ created: [project: Project] }>()
const router = useRouter()
const saving = ref(false)
const error = ref('')
const templates = ref<ProjectTemplate[]>([])
const loadingTemplates = ref(false)
const templateError = ref(false)
const form = reactive({
  name: '',
  goal: '',
  deliverable: '',
  acceptance: '',
  visibility: 'SHARED' as 'SHARED' | 'PRIVATE',
  templateId: undefined as number | undefined,
})
const ready = computed(() => [form.name, form.goal, form.deliverable, form.acceptance].every(value => value.trim()))

async function loadTemplates() {
  if (loadingTemplates.value) return
  loadingTemplates.value = true
  templateError.value = false
  templates.value = []
  form.templateId = undefined
  try {
    templates.value = await projectApi.templates()
  } catch {
    templateError.value = true
  } finally {
    loadingTemplates.value = false
  }
}

watch(open, (visible) => {
  if (!visible) return
  error.value = ''
  void loadTemplates()
})

async function create() {
  if (saving.value || !ready.value) return
  saving.value = true
  error.value = ''
  let created: Project
  try {
    created = await projectApi.create(form.name.trim(), form.templateId, form.visibility, {
      goal: form.goal.trim(),
      deliverable: form.deliverable.trim(),
      acceptance: form.acceptance.trim(),
    })
  } catch (cause) {
    error.value = cause instanceof ApiError ? cause.message : '无法确认创建结果，请先在项目列表核对。'
    return
  } finally {
    saving.value = false
  }
  emit('created', created)
  open.value = false
  Object.assign(form, { name: '', goal: '', deliverable: '', acceptance: '', visibility: 'SHARED', templateId: undefined })
  ElMessage.success('项目和立项说明已保存')
  await router.push({ name: 'project', params: { projectId: created.id } })
}
</script>

<template>
  <el-dialog v-model="open" title="新建项目 · 填写立项信息" width="min(540px, calc(100vw - 32px))"
    :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving">
    <p class="intro">先写清要交付什么，创建后再添加成员、阶段和任务。</p>
    <el-form id="project-create-form" label-position="top" :disabled="saving" @submit.prevent="create">
      <el-form-item label="项目名称" required>
        <el-input v-model="form.name" maxlength="64" />
      </el-form-item>
      <el-form-item label="项目目标" required>
        <el-input v-model="form.goal" maxlength="1000" placeholder="为谁解决什么问题？" />
      </el-form-item>
      <el-form-item label="本期交付物" required>
        <el-input v-model="form.deliverable" type="textarea" :rows="2" maxlength="1000" placeholder="本期要交付哪些可以检查的成果？" />
      </el-form-item>
      <el-form-item label="验收条件" required>
        <el-input v-model="form.acceptance" type="textarea" :rows="2" maxlength="1000" placeholder="做什么操作、看到什么结果，才算完成？" />
      </el-form-item>
      <el-form-item label="项目可见范围">
        <el-select v-model="form.visibility" class="field">
          <el-option label="团队共享" value="SHARED" />
          <el-option label="私有 · 仅项目成员可见" value="PRIVATE" />
        </el-select>
      </el-form-item>
    <p v-if="templateError" class="template-error" role="status">
      无法加载项目模板。<el-button link type="primary" @click="loadTemplates">重试</el-button>
    </p>
    <details v-else-if="templates.length">
        <summary>从模板创建（可选）</summary>
        <el-form-item label="项目模板">
          <el-select v-model="form.templateId" clearable class="field" :class="{ 'empty-template': form.templateId == null }">
            <el-option v-for="template in templates" :key="template.id" :label="template.name" :value="template.id" />
          </el-select>
        </el-form-item>
      </details>
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    </el-form>
    <template #footer>
      <el-button :disabled="saving" @click="open = false">取消</el-button>
      <el-button type="primary" native-type="submit" form="project-create-form" :disabled="!ready" :loading="saving">创建并继续</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.intro { margin: 0 0 16px; color: var(--el-text-color-secondary); }
.field { width: 100%; }
#project-create-form :deep(input::placeholder),
#project-create-form :deep(textarea::placeholder),
#project-create-form :deep(.empty-template .el-select__placeholder > span) {
  color: #6b7280 !important;
}
.template-error { margin: 0; color: var(--el-text-color-secondary); }
summary { cursor: pointer; }
details[open] summary { margin-bottom: 12px; }
</style>
