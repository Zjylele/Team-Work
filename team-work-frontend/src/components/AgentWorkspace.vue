<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ChatDotSquare } from '@element-plus/icons-vue'
import { useSessionStore } from '../stores/session'
import AgentAssistant from './AgentAssistant.vue'

const route = useRoute()
const session = useSessionStore()
const launcher = ref<HTMLButtonElement>()
const open = ref(window.matchMedia('(min-width: 1100px)').matches)
const projectId = computed(() => route.name === 'project' ? Number(route.params.projectId) : undefined)
const previewPage = computed(() => route.name === 'agent-draft' || route.name === 'agent-settings')
const scope = computed(() => {
  if (!session.account || !session.team) return ''
  const id = projectId.value
  if (route.name !== 'projects' && !(id && id > 0 && Number.isSafeInteger(id))) return ''
  return `team-work:agent:${session.account.id}:${session.team.id}:${projectId.value ?? 'projects'}`
})

function close() {
  open.value = false
  requestAnimationFrame(() => launcher.value?.focus())
}
</script>

<template>
  <div class="agent-workspace" :class="{ 'agent-workspace--active': scope || previewPage, 'agent-workspace--open': scope && open }">
    <div class="workspace-page"><slot /></div>
    <AgentAssistant v-if="scope" v-show="open" :key="scope" :open="open" :storage-key="scope"
      :project-id="projectId" :team-name="session.team?.name" @close="close" />
    <button v-if="scope && !open" ref="launcher" type="button" class="assistant-launcher"
      aria-controls="project-assistant" @click="open = true">
      <el-icon><ChatDotSquare /></el-icon>项目协作助手
    </button>
  </div>
</template>

<style scoped>
.agent-workspace { min-width: 0; flex: 1; }
.workspace-page { min-width: 0; padding: var(--workspace-padding, 24px 28px); }
.agent-workspace--active { --assistant-accent: #3925d2; min-height: calc(100dvh - var(--assistant-top, 0px)); }
:global([data-theme='light'] .agent-workspace--active) { background: #f8f6fc; }
.assistant-launcher {
  position: fixed; z-index: 20; bottom: 20px; right: 20px; display: flex; align-items: center; gap: 8px;
  padding: 11px 15px; border: 0; border-radius: 10px; color: #fff; background: var(--assistant-accent); cursor: pointer;
  box-shadow: 0 4px 16px #33239135; font: inherit; font-weight: 650;
}
@media (min-width: 1100px) {
  .agent-workspace--open { display: grid; grid-template-columns: minmax(0, 1fr) clamp(315px, 25vw, 410px); align-items: start; }
}
:global([data-theme='dark'] .agent-workspace--active) { --assistant-accent: #a5b4fc; }
:global([data-theme='dark'] .assistant-launcher) { color: #17143d; }
</style>
