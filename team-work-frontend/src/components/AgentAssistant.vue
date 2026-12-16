<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ArrowRight, ChatDotSquare, Check, Close, Warning } from '@element-plus/icons-vue'
import AgentBatch, { type BatchProposal } from './AgentBatch.vue'
import { projectApi } from '../api/client'
import { ApiError, del, get, post } from '../api/http'

type Run = {
  requestId: string
  status: 'QUESTION' | 'DONE' | 'ANSWER' | 'NO_ACTION' | 'PROCESSING' | 'FAILED' | 'RETRY'
  message: string
  choices?: { id: string; label: string }[]
  links?: { label: string; to: string }[]
  batch?: BatchProposal | null
}

type Submission = {
  requestId: string
  projectId?: number
  message: string
  previousRunId?: string
  choiceId?: string
  timeZone: string
}

const props = defineProps<{ storageKey: string; projectId?: number; teamName?: string; open: boolean }>()
const emit = defineEmits<{ close: [] }>()
const input = ref<HTMLTextAreaElement>()
const closeButton = ref<HTMLButtonElement>()
const transcript = ref<HTMLElement>()
const projectName = ref('')
const batchOpen = ref(false)
const batchRun = ref<Run>()
const draft = ref('')
const error = ref('')
const busy = ref(false)
const run = ref<Run>()
const submittedText = ref('')
const history = ref<{ message: string; result: Run; choiceId?: string }[]>([])
const pending = ref<Submission>()
const requestId = ref('')
let fallbackRunId = ''
const initialized = ref(false)
const prompts = computed(() => props.projectId
  ? [{ label: '创建任务', text: '给［成员名］在［阶段名］创建任务［任务名］' }, { label: '改派任务', text: '把［任务名］转交给［成员名］' }]
  : [{ label: '创建私有项目', text: '创建一个私有项目，叫［项目名］' }, { label: '添加项目成员', text: '把［成员名］加入［项目名］' }])
const runTitle = computed(() => ({
  QUESTION: '需要补充信息', DONE: '执行回执', ANSWER: '查询结果', NO_ACTION: '助手反馈',
  PROCESSING: '正在处理', FAILED: '执行未完成', RETRY: '可以重试',
})[run.value?.status ?? 'NO_ACTION'])
const access = ref<{ admin: boolean; enabled: boolean; available: boolean }>()
async function refreshAccess() {
  try { access.value = await get('/api/agent/settings/status') }
  catch { access.value = undefined }
}
const inputLocked = computed(() => access.value?.available === false || busy.value || !!pending.value
  || run.value?.status === 'PROCESSING' || (!!requestId.value && !run.value))
let active = true
let poll: ReturnType<typeof setTimeout> | undefined

onBeforeUnmount(() => {
  active = false
  clearTimeout(poll)
})

function runPath(id: string) {
  return `/api/agent/runs/${encodeURIComponent(id)}`
}

function saveId(id: string, fallback = '') {
  requestId.value = id
  fallbackRunId = fallback
  try {
    if (id) sessionStorage.setItem(props.storageKey, JSON.stringify({ id, previous: fallback }))
    else sessionStorage.removeItem(props.storageKey)
  } catch {
    // The conversation remains usable when browser storage is disabled.
  }
}

function accept(result: Run) {
  const isNewExecution = pending.value?.requestId === result.requestId && result.status === 'DONE'
  if (pending.value?.requestId === result.requestId && run.value?.requestId !== result.requestId) {
    if (run.value) {
      history.value = [...history.value.slice(-11), {
        message: submittedText.value, result: run.value, choiceId: pending.value.choiceId,
      }]
    }
    submittedText.value = pending.value.choiceId ? '' : pending.value.message
  }
  run.value = result
  if (result.status !== 'PROCESSING' && result.status !== 'RETRY') {
    pending.value = undefined
    saveId(result.requestId)
  }
  if (result.status === 'DONE' || result.status === 'QUESTION' || result.status === 'ANSWER' || result.status === 'NO_ACTION') {
    draft.value = ''
  }
  if (isNewExecution) window.dispatchEvent(new Event('teamwork:agent-executed'))
  if (result.status === 'PROCESSING' && props.open) {
    clearTimeout(poll)
    poll = setTimeout(() => void checkRun(), 1500)
  }
  scrollToLatest()
}

function scrollToLatest() {
  void nextTick(() => {
    if (transcript.value) transcript.value.scrollTop = transcript.value.scrollHeight
  })
}

async function checkRun(retryMissing = false) {
  if (!requestId.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await get<Run>(runPath(requestId.value))
    if (!active) return
    if (result.status === 'RETRY' && retryMissing && pending.value) {
      busy.value = false
      await send(pending.value)
    } else {
      accept(result)
    }
  } catch (failure) {
    if (!active) return
    if (failure instanceof ApiError && failure.status === 404 && retryMissing && pending.value) {
      busy.value = false
      await send(pending.value)
    } else if (failure instanceof ApiError && failure.status === 404 && !pending.value) {
      saveId(fallbackRunId)
      run.value = undefined
      if (requestId.value) {
        busy.value = false
        await checkRun()
      }
      if (active && (!requestId.value || run.value)) {
        error.value = '未找到上次提交，可以重新提交。'
      }
    } else {
      error.value = '暂时无法查询运行结果，请重试。'
    }
  } finally {
    if (active) busy.value = false
  }
}

async function openAssistant() {
  if (!initialized.value) {
    initialized.value = true
    try {
      const saved = sessionStorage.getItem(props.storageKey) ?? ''
      if (saved.startsWith('{')) {
        const record = JSON.parse(saved) as { id: string; previous: string }
        requestId.value = record.id
        fallbackRunId = record.previous ?? ''
      } else {
        requestId.value = saved
      }
    } catch {
      requestId.value = ''
    }
    if (props.projectId) {
      void projectApi.list().then(projects => {
        if (active) projectName.value = projects.find(project => project.id === props.projectId)?.name ?? ''
      }).catch(() => {})
    }
  }
  if (requestId.value && (run.value?.status === 'PROCESSING' || (!pending.value && !run.value))) {
    await checkRun()
  }
}

watch(() => props.open, (isOpen, wasOpen) => {
  if (isOpen) {
      void refreshAccess()
      void openAssistant()
    if (wasOpen === false) void nextTick(() => (inputLocked.value ? closeButton.value : input.value)?.focus())
  } else clearTimeout(poll)
}, { immediate: true })

async function send(submission: Submission) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  pending.value = submission
  const displayedRunId = requestId.value === submission.requestId ? fallbackRunId : run.value?.requestId ?? ''
  saveId(submission.requestId, displayedRunId)
  try {
    const result = await post<Run>('/api/agent/runs', submission)
    if (active) {
      accept(result)
    }
  } catch (failure) {
    if (!active) return
    if (failure instanceof ApiError && (failure.status === 503
      || (failure.status >= 400 && failure.status < 500))) {
      if (failure.status !== 503 || run.value?.status !== 'RETRY'
        || run.value.requestId !== submission.requestId) {
        pending.value = undefined
        saveId(displayedRunId)
      }
      error.value = failure.message
    } else {
      error.value = '暂时无法确认提交结果，请查询后重试。'
    }
  } finally {
    if (active) busy.value = false
  }
}

function newRequestId() {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

function submit(choice?: { id: string; label: string }) {
  const message = choice?.label ?? draft.value.trim()
  if (!message || inputLocked.value) return
  scrollToLatest()
  void send({
    requestId: newRequestId(),
    projectId: props.projectId,
    message,
    previousRunId: run.value?.status === 'QUESTION' ||
      (run.value?.status === 'DONE' && /刚才|这个项目/.test(message)) ? run.value.requestId : undefined,
    choiceId: choice?.id,
    timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
  })
}

async function startNew() {
  if (busy.value || pending.value || run.value?.status === 'PROCESSING') return
  if (run.value?.status === 'QUESTION') {
    busy.value = true
    try {
      await del<void>(runPath(run.value.requestId))
    } catch (failure) {
      if (!(failure instanceof ApiError && failure.status === 404)) {
        if (active) error.value = '暂时无法结束当前补问，请重试。'
        return
      }
    } finally {
      if (active) busy.value = false
    }
  }
  if (!active) return
  run.value = undefined
  submittedText.value = ''
  history.value = []
  error.value = ''
  draft.value = ''
  saveId('')
  await nextTick()
  input.value?.focus()
}

function usePrompt(text: string) {
  draft.value = text
  void nextTick(() => input.value?.focus())
}

function openBatch(result?: Run) {
  batchRun.value = result
  batchOpen.value = true
}

function isLocalLink(to: string) {
  return to.startsWith('/') && !to.startsWith('//') && !to.includes('\\')
}
</script>

<template>
  <aside id="project-assistant" class="agent-panel agent-surface" aria-labelledby="agent-title" @keydown.esc.stop="emit('close')">
    <header class="agent-header">
      <div class="agent-heading">
        <div class="assistant-mark" aria-hidden="true"><el-icon><ChatDotSquare /></el-icon></div>
        <h2 id="agent-title">项目协作助手</h2>
        <button ref="closeButton" class="close-button" type="button" aria-label="关闭助手" @click="emit('close')">
          <el-icon><Close /></el-icon>
        </button>
      </div>
      <div class="agent-context">
        <p v-if="projectId" class="scope-chip">当前项目：{{ projectName || `#${projectId}` }}</p>
        <p v-else class="scope-chip">作用范围：{{ teamName || '团队' }} · 项目列表</p>
        <RouterLink class="assistant-settings" :to="{ name: 'agent-settings' }" @click="emit('close')">智能体设置</RouterLink>
      </div>
    </header>

    <div v-if="access && !access.available" class="setup-hint" role="status">
      <strong>{{ access.enabled ? '尚未配置可用的对话模型' : '团队智能体已暂停' }}</strong>
      <p v-if="access.enabled">仍可手动填写组合操作。文档立项支持本地规则提取。</p>
      <RouterLink v-if="access.admin" :to="{ name: 'agent-settings' }">{{ access.enabled ? '配置模型' : '管理团队启停' }}</RouterLink>
      <span v-else>请联系团队创建者。</span>
      <button type="button" class="small-button" @click="refreshAccess">刷新状态</button>
    </div>
    <div ref="transcript" class="agent-transcript" aria-live="polite" aria-relevant="additions text">
      <div v-if="!run && !busy && !error" class="agent-empty">
        <p>{{ projectId ? '可以添加项目成员、创建并分派任务，或改派已有任务。' : '可以创建项目，也可以为明确指定的项目添加成员。' }}</p>
        <p>也可以查询项目数量、进度、待办、逾期任务和团队分工，或请助手给出建议。</p>
      </div>

      <template v-for="turn in history" :key="turn.result.requestId">
        <p v-if="turn.message" class="user-message">{{ turn.message }}</p>
        <article class="run-card" :data-status="turn.result.status">
          <header><strong>{{ turn.result.status === 'QUESTION' ? '补问信息' : turn.result.status === 'DONE' ? '执行回执' : turn.result.status === 'ANSWER' ? '查询结果' : '助手反馈' }}</strong></header>
          <p class="result-message">{{ turn.result.message }}</p>
          <button v-if="turn.result.batch || turn.result.message.includes('组合操作')" class="small-button"
            type="button" @click="openBatch(turn.result)">打开组合操作</button>
          <div v-if="turn.result.links?.length" class="agent-links">
            <template v-for="link in turn.result.links" :key="link.to">
              <RouterLink v-if="isLocalLink(link.to)" :to="link.to" @click="emit('close')">{{ link.label }} <el-icon><ArrowRight /></el-icon></RouterLink>
            </template>
          </div>
          <div v-if="turn.choiceId" class="selected-choice">
            <el-icon><Check /></el-icon>{{ turn.result.choices?.find(choice => choice.id === turn.choiceId)?.label }}
          </div>
        </article>
      </template>

      <p v-if="submittedText" class="user-message">{{ submittedText }}</p>
      <article v-if="run" class="run-card" :data-status="run.status">
        <header>
          <el-icon v-if="run.status === 'DONE'" class="receipt-icon"><Check /></el-icon>
          <el-icon v-else-if="run.status === 'QUESTION'" class="question-icon"><Warning /></el-icon>
          <strong>{{ runTitle }}</strong>
          <small v-if="run.status === 'DONE'" :title="run.requestId">#{{ run.requestId.slice(0, 8) }}</small>
        </header>
        <p class="result-message">{{ run.message }}</p>
        <button v-if="run.batch || run.message.includes('组合操作')" class="small-button" type="button" @click="openBatch(run)">打开组合操作</button>
        <div v-if="run.status === 'QUESTION' && run.choices?.length" class="agent-choices">
          <button v-for="choice in run.choices" :key="choice.id" type="button"
            :disabled="busy || !!pending" @click="submit(choice)">
            {{ choice.label }} <el-icon><ArrowRight /></el-icon>
          </button>
        </div>
        <div v-if="run.links?.length" class="agent-links">
          <template v-for="link in run.links" :key="link.to">
            <RouterLink v-if="isLocalLink(link.to)" :to="link.to" @click="emit('close')">
              {{ link.label }} <el-icon><ArrowRight /></el-icon>
            </RouterLink>
          </template>
        </div>
      </article>

      <p v-if="busy" class="processing">正在处理…</p>
      <p v-if="error" class="agent-error" role="alert">{{ error }}</p>
      <button v-if="(pending && run?.status !== 'PROCESSING') || (error && requestId && (!run || run.status === 'PROCESSING'))"
        class="small-button" type="button" :disabled="busy" @click="checkRun(!!pending)">
        {{ pending ? '查询并重试提交' : '重新查询' }}
      </button>
      <p v-if="run?.status === 'RETRY' && !pending" class="processing">请重新输入原指令后提交。</p>
    </div>

    <footer class="agent-composer">
      <div class="composer-tools">
        <button class="prompt batch-prompt" type="button" @click="openBatch()">组合操作</button>
        <template v-if="run?.status !== 'QUESTION'">
          <button v-for="prompt in prompts" :key="prompt.label" type="button" class="prompt"
            :disabled="inputLocked" @click="usePrompt(prompt.text)">{{ prompt.label }}</button>
        </template>
        <button v-if="run" type="button" class="new-turn" :disabled="busy || !!pending || run.status === 'PROCESSING'"
          @click="startNew">另起指令</button>
      </div>
      <form @submit.prevent="submit()">
        <label class="visually-hidden" for="agent-message">{{ run?.status === 'QUESTION' ? '回答补问' : '输入单项指令' }}</label>
        <textarea id="agent-message" ref="input" v-model="draft" rows="2" maxlength="1500"
          :placeholder="run?.status === 'QUESTION' ? '补充信息或选择候选…' : '输入一项项目协作指令…'"
          :disabled="inputLocked" @keydown.ctrl.enter.prevent="submit()" @keydown.meta.enter.prevent="submit()" />
        <button type="submit" class="send-button" :disabled="!draft.trim() || inputLocked"
          :aria-label="run?.status === 'QUESTION' ? '发送回答' : '发送指令'">
          <el-icon><ArrowRight /></el-icon>
        </button>
      </form>
    </footer>
    <AgentBatch :open="open && batchOpen" :project-id="projectId" :proposal="batchRun?.batch ?? undefined"
      :draft-key="batchRun?.requestId" @close="batchOpen = false" />
  </aside>
</template>

<style scoped>
.setup-hint { margin: 12px var(--assistant-gutter) 0; padding: 12px; border-radius: 10px; background: var(--assistant-tint); font-size: 13px; line-height: 1.6; }
.setup-hint p { margin: 5px 0; }
.setup-hint button { margin-left: 10px; }
.agent-panel {
  --assistant-border: var(--color-border, #ddd7ec);
  --assistant-tint: var(--color-muted, #f4f0ff);
  --assistant-ink: var(--color-foreground, #1d1835);
  --assistant-muted: var(--color-muted-foreground, #605879);
  --assistant-gutter: 16px;
  position: sticky; top: var(--assistant-top, 0px); display: flex; flex-direction: column;
  height: calc(100dvh - var(--assistant-top, 0px)); min-width: 0; min-height: 0;
  background: var(--color-card, #fff); color: var(--assistant-ink);
  border-inline-start: 1px solid var(--assistant-border); z-index: 12;
}
.agent-header, .agent-composer { flex: none; padding-inline: var(--assistant-gutter); }
.agent-header {
  display: grid;
  gap: 8px;
  padding-block: 12px;
  border-block-end: 1px solid var(--assistant-border);
}
.agent-heading, .agent-context {
  display: grid;
  align-items: center;
  gap: 8px;
}
.agent-heading { grid-template-columns: auto minmax(0, 1fr) auto; }
.agent-context { grid-template-columns: minmax(0, 1fr) auto; }
.agent-heading h2 { margin: 0; font-size: 17px; line-height: 1.4; }
.scope-chip {
  justify-self: start;
  margin: 0;
  padding: 4px 8px;
  border-radius: 6px;
  background: var(--assistant-tint);
  color: var(--assistant-muted);
  font-size: 12px;
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.assistant-settings {
  padding: 6px 2px;
  border-radius: 4px;
  color: var(--assistant-accent, #3523d5);
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}
.assistant-settings:hover { text-decoration: underline; }
.assistant-mark { width: 32px; height: 32px; display: grid; place-items: center; border-radius: 8px; background: var(--assistant-tint); color: var(--assistant-accent); font-size: 17px; }
.close-button { display: grid; place-items: center; width: 36px; height: 36px; border: 0; border-radius: 8px; background: transparent; color: var(--assistant-muted); cursor: pointer; }
.close-button:hover { background: var(--assistant-tint); color: var(--assistant-ink); }
.agent-transcript {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: var(--assistant-gutter);
  display: flex;
  flex-direction: column;
  gap: 12px;
  overscroll-behavior: contain;
}
.agent-transcript > * { flex-shrink: 0; }
.agent-empty {
  display: grid;
  gap: 6px;
  padding: 2px 0 2px 12px;
  border-inline-start: 2px solid var(--assistant-border);
}
.agent-empty p, .processing { margin: 0; }
.agent-empty p, .processing { color: var(--assistant-muted); font-size: 13px; line-height: 1.6; }
.user-message { align-self: end; max-width: 90%; background: var(--assistant-accent); color: var(--color-on-primary, white); font-size: 14px; padding: 11px 14px; border-radius: 13px 13px 4px 13px; margin: 0; overflow-wrap: anywhere; white-space: pre-wrap; }
.run-card { padding: 13px; border: 1px solid var(--assistant-border); border-radius: 12px; font-size: 13px; }
.run-card[data-status='QUESTION'], .run-card[data-status='NO_ACTION'] { background: var(--assistant-tint); }
.run-card > header { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.run-card > header strong { font-size: 14px; }
.run-card > header small { margin-inline-start: auto; color: var(--assistant-muted); }
.receipt-icon { color: #168351; }
.question-icon { color: #a85a00; }
.result-message { margin: 8px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.6; }
.run-card[data-status='DONE'] { border-block-start: 2px solid #168351; }
.agent-choices { display: grid; gap: 7px; margin-top: 9px; }
.agent-choices button, .selected-choice {
  display: flex; align-items: center; justify-content: space-between; gap: 5px; width: 100%; border: 1px solid var(--assistant-border);
  padding: 8px; border-radius: 7px; background: var(--color-card, #fff); color: inherit; font: inherit; text-align: left; overflow-wrap: anywhere;
}
.agent-choices button:hover { border-color: var(--assistant-accent); }
.selected-choice { justify-content: start; margin-top: 8px; color: var(--assistant-accent); }
.agent-links { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 10px; }
.agent-links a { display: inline-flex; align-items: center; gap: 3px; padding: 4px 8px; border-radius: 6px; color: var(--assistant-accent); background: var(--assistant-tint); text-decoration: none; font-weight: 650; }
.agent-links a:hover { text-decoration: underline; }
.agent-composer {
  padding-block: 10px max(12px, env(safe-area-inset-bottom));
  border-block-start: 1px solid var(--assistant-border);
}
.composer-tools { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin-bottom: 8px; }
.agent-panel button { cursor: pointer; }
.agent-panel button:disabled { opacity: .55; cursor: default; }
.prompt, .new-turn, .small-button {
  min-height: 28px;
  color: var(--assistant-accent, #3523d5);
  background: var(--assistant-tint);
  border: 1px solid transparent;
  border-radius: 7px;
  padding: 4px 8px;
  font: inherit;
  font-size: 12px;
  line-height: 1.4;
}
.batch-prompt, .small-button { border-color: var(--assistant-border); background: transparent; }
.new-turn { margin-inline-start: auto; background: transparent; color: var(--assistant-muted); }
.composer-tools button:enabled:hover, .small-button:enabled:hover { border-color: var(--assistant-accent); }
.small-button { align-self: start; }
.run-card > .small-button { margin-top: 10px; }
.agent-composer form { display: flex; align-items: end; gap: 8px; padding: 6px; border: 1px solid var(--assistant-border); border-radius: 10px; background: var(--assistant-tint); }
.agent-composer form:focus-within { border-color: var(--assistant-accent); }
.agent-composer textarea { min-width: 0; flex: 1; border: 0; outline: 0; resize: vertical; max-height: 7rem; background: transparent; color: inherit; padding: 4px; font: inherit; font-size: 14px; line-height: 1.5; }
.send-button { width: 36px; height: 36px; flex: none; display: grid; place-items: center; border: 0; border-radius: 8px; background: var(--assistant-accent); color: var(--color-on-primary, #fff); }
.agent-error { color: var(--color-destructive, #a12424); margin: 0; font-size: 13px; }
.visually-hidden { position: absolute; width: 1px; height: 1px; padding: 0; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
@media (max-width: 1099px) {
  .agent-panel { position: fixed; inset: 0 0 0 auto; width: min(410px, 100vw); height: 100dvh; z-index: 40; box-shadow: 0 0 22px #21173f33; }
}
@media (max-width: 420px) {
  .agent-panel { --assistant-gutter: 12px; }
  .agent-composer textarea { font-size: 16px; }
}
</style>
