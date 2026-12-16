<script setup lang="ts">
import { computed, onMounted, ref, toRaw, watch } from 'vue'
import { ChatDotSquare, Check, Clock, Connection, DataLine, Lock, Plus, Right, SetUp } from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { useSessionStore } from '../../stores/session'
import { draftsApi, type DraftPolicy } from '../../api/agentDrafts'
import { ApiError } from '../../api/http'
import { agentSettingsApi, type AgentPolicy, type AgentSettings, type Protocol, type Provider, type ProviderInput, type Scene } from '../../api/agentSettings'

const session = useSessionStore()
const settings = ref<AgentSettings>()
const policy = ref<AgentPolicy>()
const retention = ref<DraftPolicy>()
const editor = ref<ProviderInput>()
const hasKey = ref(false)
const models = ref<string[]>([])
const pending = ref(false)
const error = ref('')
const notice = ref('')
const probeNotice = ref('')
const probeError = ref('')
const callsError = ref('')
let editorRevision = 0
let savedPolicy: AgentPolicy | undefined

watch(editor, () => {
  editorRevision++
  probeNotice.value = ''
  probeError.value = ''
}, { deep: true, flush: 'sync' })

watch(() => {
  const current = editor.value
  return [current, current?.id, current?.protocol, current?.baseUrl, current?.apiKey, current?.clearKey]
}, () => { models.value = [] }, { flush: 'sync' })

const scenes: { id: Scene; label: string; fallback: string }[] = [
  { id: 'DEFAULT', label: '默认模型', fallback: '未绑定' },
  { id: 'COMMAND', label: '对话操作与意图识别', fallback: '使用默认模型' },
  { id: 'DOCUMENT', label: '文档立项与材料拆解', fallback: '使用默认模型' },
]
const protocols: { id: Protocol; label: string; url: string }[] = [
  { id: 'OPENAI', label: 'OpenAI 兼容', url: 'https://api.openai.com/v1' },
  { id: 'ANTHROPIC', label: 'Anthropic', url: 'https://api.anthropic.com/v1' },
  { id: 'GEMINI', label: 'Gemini', url: 'https://generativelanguage.googleapis.com/v1beta' },
]
const presets: { name: string; protocol: Protocol; url: string }[] = [
  { name: 'DeepSeek', protocol: 'OPENAI', url: 'https://api.deepseek.com/v1' },
  { name: 'OpenAI', protocol: 'OPENAI', url: protocols[0]!.url },
  { name: 'Claude', protocol: 'ANTHROPIC', url: protocols[1]!.url },
  { name: 'Gemini', protocol: 'GEMINI', url: protocols[2]!.url },
  { name: 'Ollama', protocol: 'OPENAI', url: 'http://127.0.0.1:11434/v1' },
  { name: 'LM Studio', protocol: 'OPENAI', url: 'http://127.0.0.1:1234/v1' },
]
function preset(item: typeof presets[number]) {
  if (!editor.value) return
  Object.assign(editor.value, { name: item.name, protocol: item.protocol, baseUrl: item.url, model: '', apiKey: '' })
  models.value = []
  notice.value = ''
}
const status = computed(() => {
  if (!settings.value) return '正在读取'
  if (settings.value.available) return '已配置对话模型'
  return settings.value.enabled ? '等待配置模型' : '已停用'
})
const providerOptions = computed(() => settings.value?.providers ?? [])

async function run(action: () => Promise<void>) {
  if (pending.value) return
  pending.value = true
  error.value = ''
  notice.value = ''
  probeNotice.value = ''
  probeError.value = ''
  try {
    await action()
  } catch (failure) {
    error.value = failure instanceof ApiError ? failure.message : '暂时无法完成操作，请重试。'
  } finally {
    pending.value = false
  }
}
function copyPolicy(source: AgentPolicy): AgentPolicy {
  return {
    enabled: source.enabled,
    draftApproved: source.draftApproved,
    draftExternal: source.draftExternal,
    bindings: structuredClone(toRaw(source.bindings)),
  }
}
async function load() {
  const current = await agentSettingsApi.load()
  const next = copyPolicy(current)
  const draft = policy.value
  if (savedPolicy && draft) {
    for (const field of ['enabled', 'draftApproved', 'draftExternal'] as const) {
      if (draft[field] !== savedPolicy[field]) next[field] = draft[field]
    }
    for (const { id } of scenes) {
      const saved = savedPolicy.bindings[id]
      const edited = draft.bindings[id]
      if (edited?.providerId === saved?.providerId && edited?.model === saved?.model) continue
      if (edited) next.bindings[id] = { ...edited }
      else delete next.bindings[id]
    }
  }
  savedPolicy = current
  settings.value = current
  policy.value = next
  callsError.value = ''
}
onMounted(() => {
  void run(load)
  void draftsApi.policy().then(value => { retention.value = value }).catch(() => {})
})

function edit(provider?: Provider) {
  error.value = ''
  notice.value = ''
  hasKey.value = provider?.hasKey ?? false
  editor.value = provider
    ? { id: provider.id, name: provider.name, protocol: provider.protocol, baseUrl: provider.baseUrl,
        model: provider.model, timeoutSeconds: provider.timeoutSeconds, enabled: provider.enabled,
        apiKey: '', clearKey: false }
    : { name: '', protocol: 'OPENAI', baseUrl: protocols[0]!.url, model: '',
        timeoutSeconds: 20, enabled: true, apiKey: '', clearKey: false }
}
function changeProtocol(protocol: Protocol) {
  if (!editor.value) return
  if (!editor.value.baseUrl || protocols.some(option => option.url === editor.value?.baseUrl)) {
    editor.value.baseUrl = protocols.find(option => option.id === protocol)?.url ?? ''
  }
}
function bind(scene: Scene, providerId: number) {
  if (!policy.value) return
  if (providerId) policy.value.bindings[scene] = { providerId, model: providerOptions.value.find(item => item.id === providerId)?.model ?? '' }
  else delete policy.value.bindings[scene]
}
function savePolicy() {
  if (!policy.value) return
  const payload = copyPolicy(policy.value)
  void run(async () => {
    await agentSettingsApi.update(payload)
    savedPolicy = payload
    await load()
    retention.value = await draftsApi.policy().catch(() => retention.value)
    notice.value = '已保存团队设置。'
  })
}
function saveProvider() {
  const payload = editor.value
  if (!payload) return
  void run(async () => {
    await agentSettingsApi.saveProvider(payload)
    editor.value = undefined
    await load()
    notice.value = '已保存供应商。'
  })
}
async function deleteProvider(provider: Provider) {
  try {
    await ElMessageBox.confirm(`删除供应商「${provider.name}」？删除后可重新添加。`, '删除供应商', {
      type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消',
    })
  } catch {
    return
  }
  void run(async () => {
    await agentSettingsApi.deleteProvider(provider.id)
    if (editor.value?.id === provider.id) editor.value = undefined
    await load()
    notice.value = '已删除供应商。'
  })
}
async function refreshCalls() {
  try {
    const { calls } = await agentSettingsApi.load()
    if (settings.value) settings.value.calls = calls
    callsError.value = ''
  } catch {
    callsError.value = '模型调用记录刷新失败，当前显示上次读取的记录。'
  }
}
function probe(list: boolean) {
  if (!editor.value) return
  const payload = { ...editor.value }
  const revision = editorRevision
  return run(async () => {
    try {
      if (list) {
        models.value = []
        const result = await agentSettingsApi.models(payload)
        if (revision !== editorRevision) return
        models.value = result
        probeNotice.value = result.length ? `已获取 ${result.length} 个模型。` : '供应商未返回可选模型。'
      } else {
        const result = await agentSettingsApi.test(payload)
        if (revision !== editorRevision) return
        probeNotice.value = `${result.message}（${result.latencyMs} ms）`
      }
    } catch (failure) {
      if (revision === editorRevision) {
        probeError.value = failure instanceof ApiError ? failure.message : '暂时无法完成操作，请重试。'
      }
    } finally {
      if (!list) await refreshCalls()
    }
  })
}
function time(value: string) {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN')
}
</script>

<template>
  <div class="v2-page settings-page agent-surface">
    <header class="settings-header spread">
      <div>
        <div class="line">
          <h1 class="v2-title">团队智能体</h1>
          <span v-if="settings" class="badge" :class="{ success: settings.available }">{{ status }}</span>
        </div>
        <p class="v2-subtitle">{{ session.team?.name || '团队' }} · 模型接入与使用记录</p>
      </div>
      <div v-if="settings" class="line">
        <RouterLink class="project-link" to="/projects">前往项目使用 <el-icon><Right /></el-icon></RouterLink>
        <el-button v-if="settings.admin && policy" type="primary" native-type="submit" form="agent-policy"
          :icon="Check" :loading="pending">保存团队设置</el-button>
      </div>
    </header>
    <p v-if="error && !editor" role="alert" :class="{ 'desktop-feedback': settings?.admin }">{{ error }}</p>
    <p v-if="notice" role="status" class="desktop-feedback">{{ notice }}</p>
    <el-button v-if="!settings && error" :loading="pending" @click="run(load)">重新读取</el-button>
    <template v-if="settings">
      <section class="panel mode-banner spread">
        <div class="mode-info">
          <span class="model-mark"><el-icon><ChatDotSquare /></el-icon></span>
          <div>
            <h2>项目协作助手</h2>
            <p v-if="settings.enabled" class="hint modes">
              <span v-if="settings.available && (settings.bindings.COMMAND || settings.bindings.DEFAULT)">
                对话 · {{ (settings.bindings.COMMAND || settings.bindings.DEFAULT)?.model }}
              </span>
              <span>文档立项 · {{ settings.draftExternal && settings.documentAvailable ? '模型拆解，失败时回退本地规则' : '本地规则提取' }}</span>
            </p>
            <p v-else class="hint">团队创建者启用后，可在项目页使用助手。</p>
          </div>
        </div>
        <el-switch v-if="settings.admin && policy" v-model="policy.enabled" :disabled="pending"
          aria-label="启用团队智能体" active-text="启用团队智能体" />
      </section>

      <div v-if="settings.admin && policy" class="settings-grid">
        <div class="column">
          <section class="panel">
            <div class="spread">
              <h2><el-icon><Connection /></el-icon>模型供应商</h2>
              <el-button :disabled="pending" :icon="Plus" @click="edit()">{{ settings.providers.length ? '添加供应商' : '添加首个供应商' }}</el-button>
            </div>
            <p v-if="!settings.providers.length" class="hint">添加供应商，获取或填写模型 ID，测试连接并保存。首个启用的供应商会自动绑定默认场景。确认场景后，开启智能体并保存团队设置。</p>
            <div v-for="provider in settings.providers" :key="provider.id" class="provider spread">
              <div>
                <div class="line">
                  <strong>{{ provider.name }}</strong>
                  <span class="badge" :class="{ success: provider.enabled }">{{ provider.enabled ? '已启用' : '已停用' }}</span>
                </div>
                <p class="hint">{{ provider.model || '未填写模型' }} · {{ provider.hasKey ? '已保存密钥' : '无密钥' }}</p>
              </div>
              <div class="line">
                <el-button link type="primary" :disabled="pending" @click="edit(provider)">编辑</el-button>
                <el-button link type="danger" :disabled="pending" @click="deleteProvider(provider)">删除</el-button>
              </div>
            </div>
            <p v-if="settings.providers.length" class="hint">删除前请先解除场景绑定并保存团队设置。</p>
            <p v-if="!settings.encryptionReady" role="alert">本机主密钥初始化失败。请检查服务账户能否写入 ~/.team-work/model-master.key，或设置 TEAM_WORK_MODEL_MASTER_KEY 为 Base64 编码的 32 字节密钥后重启服务。</p>
          </section>

          <form id="agent-policy" class="panel" @submit.prevent="savePolicy">
            <h2><el-icon><SetUp /></el-icon>场景绑定</h2>
            <p class="hint">保存后对新请求生效。请在供应商编辑窗口测试连接。</p>
            <fieldset :disabled="pending" aria-label="场景绑定">
              <div class="binding labels" aria-hidden="true"><span>使用场景</span><span>供应商</span><span>模型 ID</span></div>
              <div v-for="scene in scenes" :key="scene.id" class="binding">
                <label :for="'binding-' + scene.id">{{ scene.label }}</label>
                <template v-for="binding in [policy.bindings[scene.id]]" :key="scene.id">
                  <el-select :id="'binding-' + scene.id" :class="{ unbound: !binding }" :model-value="binding?.providerId ?? 0" @update:model-value="bind(scene.id, $event)">
                    <el-option :value="0" :label="scene.fallback" />
                    <el-option v-for="provider in providerOptions" :key="provider.id" :value="provider.id"
                      :label="provider.name + (provider.enabled ? '' : '（停用）')" :disabled="!provider.enabled" />
                    <el-option v-if="binding && !providerOptions.some(provider => provider.id === binding.providerId)"
                      :value="binding.providerId" label="供应商已删除，请重新选择" disabled />
                  </el-select>
                  <el-input v-if="binding" :key="binding.providerId" v-model="binding.model" :aria-label="scene.id === 'DEFAULT' ? '默认模型 ID' : scene.label + '模型 ID'" required placeholder="填写模型 ID" />
                </template>
              </div>
            </fieldset>
            <p v-if="settings.legacy" class="hint">部署环境已提供备用模型。未绑定场景或默认模型时可使用部署配置。</p>
          </form>
        </div>
        <div class="column">
          <section class="panel privacy">
            <h2><el-icon><Lock /></el-icon>数据外发</h2>
            <p class="hint">对话操作会将当前指令和必要的补问信息发送给配置的模型。</p>
            <el-checkbox v-model="policy.draftApproved" :disabled="pending"
              @change="!policy.draftApproved && (policy.draftExternal = false)">允许提交获准的工作材料</el-checkbox>
            <el-checkbox v-model="policy.draftExternal" :disabled="pending || !policy.draftApproved">允许将材料发送给所选模型拆解</el-checkbox>
            <p class="hint note">启用模型拆解后，提交的材料会发送给对应供应商。正式计划书根据保存的草案生成。</p>
          </section>
          <section class="panel retention">
            <h2><el-icon><Clock /></el-icon>数据留存</h2>
            <dl v-if="retention">
              <div class="spread"><dt>草案保留期</dt><dd>{{ retention.draftDays }} 天</dd></div>
              <div class="spread"><dt>创建回执保留期</dt><dd>{{ retention.receiptDays }} 天</dd></div>
            </dl>
            <p class="hint">保存草案编辑后，系统会清除原始材料。</p>
          </section>
        </div>
        <el-button class="mobile-save" type="primary" native-type="submit" form="agent-policy"
          :icon="Check" :loading="pending">保存团队设置</el-button>
        <p v-if="error && !editor" class="mobile-feedback" role="alert">{{ error }}</p>
        <p v-if="notice" class="mobile-feedback" role="status">{{ notice }}</p>
      </div>

      <section class="panel calls">
        <h2><el-icon><DataLine /></el-icon>{{ settings.admin ? '团队模型调用记录' : '我的模型调用记录' }}
          <span class="count">{{ settings.calls.length }}</span>
        </h2>
        <p v-if="callsError" role="alert">{{ callsError }}</p>
        <p v-else-if="!settings.calls.length" class="hint">暂无调用记录。</p>
        <div v-if="settings.calls.length" class="call-history" tabindex="0" role="region" aria-label="模型调用记录">
          <table role="table" aria-label="模型调用记录">
            <thead role="rowgroup">
              <tr role="row">
                <th role="columnheader" scope="col">调用时间</th>
                <th role="columnheader" scope="col">使用场景</th>
                <th role="columnheader" scope="col">模型 ID</th>
                <th role="columnheader" scope="col">耗时</th>
                <th role="columnheader" scope="col">结果</th>
              </tr>
            </thead>
            <tbody role="rowgroup">
              <tr role="row" v-for="(call, index) in settings.calls" :key="index">
                <td role="cell">{{ time(call.createdAt) }}</td>
                <td role="cell">{{ scenes.find(scene => scene.id === call.scene)?.label ?? (call.scene === 'TEST' ? '连接测试' : call.scene) }}</td>
                <td role="cell">{{ call.model }}</td>
                <td role="cell">{{ call.latencyMs }} ms</td>
                <td role="cell"><span class="badge" :class="call.success ? 'success' : 'failure'">{{ call.success ? '成功' : '失败' }}</span></td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <el-dialog v-if="settings.admin" :model-value="!!editor" :title="editor?.id ? '编辑供应商' : '添加供应商'"
        width="min(610px, calc(100vw - 28px))" top="5vh" :close-on-click-modal="false"
        :close-on-press-escape="!pending" :show-close="!pending" @update:model-value="editor = undefined">
        <form v-if="editor" class="provider-form" @submit.prevent="saveProvider">
          <fieldset :disabled="pending">
            <template v-if="!editor.id">
              <div class="line presets">
                <el-button v-for="item in presets" :key="item.name" size="small" @click="preset(item)">{{ item.name }}</el-button>
              </div>
              <p class="hint">选择预设可填入地址，也可手动填写兼容网关。切换预设会清空密钥和模型名称。</p>
            </template>
            <div class="fields">
              <div>
                <label for="provider-name">供应商名称</label>
                <el-input id="provider-name" v-model="editor.name" required />
              </div>
              <div>
                <label for="provider-protocol">接口协议</label>
                <el-select id="provider-protocol" v-model="editor.protocol" @change="changeProtocol">
                  <el-option v-for="item in protocols" :key="item.id" :label="item.label" :value="item.id" />
                </el-select>
              </div>
            </div>
            <label for="provider-url">API 基础地址</label>
            <el-input id="provider-url" v-model="editor.baseUrl" type="url" required />
            <p class="hint">填写含版本号的基础地址。模型需能按指令返回 JSON。</p>
            <details class="hint">
              <summary>如何接入本地服务？</summary>
              本地地址指后端所在机器。部署时用 TEAM_WORK_MODEL_ALLOWED_ORIGINS 放行具体来源，例如 http://127.0.0.1:11434，多个来源用逗号分隔。无需认证的本地服务可留空密钥。
            </details>
            <label for="provider-key">API 密钥</label>
            <el-input id="provider-key" v-model="editor.apiKey" type="password" autocomplete="new-password"
              :disabled="editor.clearKey" :placeholder="hasKey ? '留空继续使用已保存密钥' : '按供应商要求填写'" />
            <el-checkbox v-if="hasKey" v-model="editor.clearKey" @change="editor.apiKey = ''">清除已保存密钥</el-checkbox>
            <div class="fields">
              <div>
                <label for="provider-model">默认模型</label>
                <el-input id="provider-model" v-model="editor.model" required placeholder="输入模型 ID 或从下方选择" />
                <el-select v-if="models.length" v-model="editor.model" aria-label="选择已获取模型" filterable placeholder="选择模型">
                  <el-option v-for="model in models" :key="model" :label="model" :value="model" />
                </el-select>
              </div>
              <div>
                <label for="provider-timeout">请求超时（秒）</label>
                <el-input-number id="provider-timeout" v-model="editor.timeoutSeconds" :min="1" :max="120" />
              </div>
            </div>
            <el-checkbox v-model="editor.enabled">启用供应商</el-checkbox>
            <p v-if="error || probeError" role="alert">{{ error || probeError }}</p>
            <p v-if="probeNotice" role="status">{{ probeNotice }}</p>
            <div class="spread footer">
              <div class="line">
                <el-button :disabled="pending || !editor.baseUrl" @click="probe(true)">获取模型</el-button>
                <el-button :disabled="pending || !editor.baseUrl || !editor.model || !editor.name" @click="probe(false)">测试连接</el-button>
              </div>
              <div class="line">
                <el-button :disabled="pending" @click="editor = undefined">取消</el-button>
                <el-button type="primary" native-type="submit" :disabled="pending">保存供应商</el-button>
              </div>
            </div>
          </fieldset>
        </form>
      </el-dialog>
    </template>
  </div>
</template>

<style scoped>
.settings-page {
  --accent: var(--color-primary-text);
  --line: color-mix(in srgb, var(--color-border) 92%, var(--accent));
  --soft: color-mix(in srgb, var(--color-muted) 60%, var(--color-card));
  --el-color-primary: var(--accent);
  --el-text-color-regular: var(--color-foreground);
  --el-border-color: var(--line);
  --el-border-radius-base: 8px;
  container: settings / inline-size;
  color: var(--color-foreground);
  overflow-wrap: anywhere;
}
.spread, .line { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.spread { justify-content: space-between; }
.line :deep(.el-button + .el-button) { margin-left: 0; }
.settings-header .line { gap: 14px; }
.settings-header :deep(.el-button), .project-link { height: 38px; padding: 0 16px; }
.project-link {
  display: inline-flex; align-items: center; gap: 6px; box-sizing: border-box;
  color: var(--accent); background: var(--color-card); text-decoration: none;
  border: 1px solid var(--line); border-radius: 8px; font-size: 14px; font-weight: 500;
}
.project-link:hover { background: var(--soft); }
.panel {
  min-width: 0; padding: 18px 20px; background: var(--color-card);
  border: 1px solid var(--line); border-radius: 14px;
}
h2 { display: flex; gap: 8px; align-items: center; font-size: 16px; line-height: 24px; margin: 0; }
h2 .el-icon { color: var(--accent); font-size: 18px; }
.hint { font-size: 13px; line-height: 1.6; color: var(--color-muted-foreground); margin: 8px 0 0; }
.mode-banner, .settings-grid, .calls { margin-top: 18px; }
.modes { display: flex; flex-wrap: wrap; gap: 0 16px; }
.mobile-save, .mobile-feedback { display: none; }
.mode-info { display: flex; gap: 12px; align-items: center; flex: 1 1 290px; min-width: 0; }
.mode-info .hint, .provider .hint { margin-top: 3px; }
.model-mark {
  display: grid; place-items: center; width: 42px; height: 42px; flex-shrink: 0;
  background: var(--color-muted); color: var(--accent); border-radius: 11px; font-size: 22px;
}
.badge, .count {
  display: inline-flex; gap: 6px; align-items: center; font-size: 12px; font-weight: 500;
  line-height: 20px; padding: 1px 9px; border-radius: 20px; white-space: nowrap;
  background: var(--color-muted); color: var(--accent);
}
.badge::before { content: ''; width: 6px; height: 6px; border-radius: 50%; background: currentColor; }
.success, [role=status] { background: #def8ed; color: #076443; }
.failure, [role=alert] { background: #ffeded; color: #ac2222; }
[role=alert], [role=status] { font-size: 14px; border-radius: 8px; padding: 10px 12px; }
.settings-grid { display: grid; grid-template-columns: minmax(0, 1.6fr) minmax(296px, 1fr); gap: 18px; }
.column { display: grid; gap: 18px; align-content: start; min-width: 0; }
.provider { margin-top: 12px; padding: 12px 14px; border-radius: 10px; background: var(--soft); }
.provider strong { font-size: 15px; }
fieldset { min-width: 0; padding: 0; border: 0; margin: 0; }
.binding {
  display: grid; align-items: center; gap: 10px; font-size: 14px;
  grid-template-columns: 1fr 1fr 1.15fr; margin-top: 12px;
}
.binding > * { min-width: 0; }
.binding .unbound { grid-column: span 2; }
.labels { color: var(--color-muted-foreground); font-size: 13px; margin: 18px 0 -4px; }
.privacy :deep(.el-checkbox) { display: flex; white-space: normal; height: auto; margin: 15px 0; }
.privacy :deep(.el-checkbox__label) { line-height: 1.5; }
.note { padding: 10px 12px; background: var(--soft); border-radius: 8px; }
dl { margin: 6px 0 0; font-size: 14px; }
dl div { padding: 12px 0; border-bottom: 1px solid var(--color-border); }
dd { margin: 0; font-weight: 600; }
.call-history { max-height: 320px; overflow: auto; margin-top: 14px; border-radius: 9px; }
table { width: 100%; border-spacing: 0; font-size: 14px; font-variant-numeric: tabular-nums; }
th, td { text-align: left; padding: 10px 12px; border-bottom: 1px solid var(--color-border); }
th { position: sticky; top: 0; background: var(--soft); font-size: 13px; font-weight: 500; }
td:first-child { color: var(--color-muted-foreground); white-space: nowrap; }
td:nth-child(3) { max-width: 26ch; }
td:nth-last-child(-n+2), th:nth-last-child(-n+2) { text-align: right; white-space: nowrap; }
tbody tr:hover { background: var(--soft); }
.fields { display: grid; grid-template-columns: minmax(0, 1.5fr) minmax(160px, 1fr); gap: 16px; }
.provider-form label:not(.el-checkbox) { display: block; margin: 12px 0 6px; }
.provider-form .el-input-number, .provider-form .el-select, .binding .el-select { width: 100%; }
.provider-form .el-input + .el-select { margin-top: 8px; }
summary { cursor: pointer; color: var(--accent); }
.footer { border-top: 1px solid var(--color-border); padding-top: 14px; margin-top: 10px; }
@container settings (max-width: 780px) {
  .settings-grid { grid-template-columns: minmax(0, 1fr); }
  .settings-header .el-button, .desktop-feedback { display: none; }
  .mobile-feedback { display: block; margin: 0; }
  .mobile-save { display: flex; height: 40px; }
}
@container settings (max-width: 690px) {
  .panel { padding: 16px; }
  .settings-header .line { gap: 8px; }
  .settings-header :deep(.el-button), .project-link { padding: 0 10px; }
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(100%); width: 1px; height: 1px; overflow: hidden; }
  tr { display: grid; gap: 5px; grid-template-columns: minmax(0, 1fr) auto; border-bottom: 1px solid var(--color-border); padding: 10px 0; }
  td { padding: 0; border: 0; align-self: center; }
  td:first-child { grid-column: span 2; font-size: 12px; }
  td:nth-child(3) { grid-area: 3 / 1; color: var(--color-muted-foreground); max-width: none; }
  td:nth-child(4) { grid-area: 3 / 2; }
}
@container settings (max-width: 475px) {
  .binding { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px; }
  .binding label { grid-column: span 2; }
  .labels { display: none; }
}
@media (max-width: 500px) {
  .fields { grid-template-columns: minmax(0, 1fr); gap: 0; }
}
</style>
