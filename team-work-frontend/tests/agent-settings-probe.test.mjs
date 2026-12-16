import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { test } from 'node:test'
import { parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'

const require = createRequire(import.meta.url)
const path = new URL('../src/views/v2/AgentSettingsView.vue', import.meta.url)
const { descriptor } = parse(readFileSync(path, 'utf8'))
const script = ts.transpileModule(descriptor.scriptSetup.content, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText
class ApiError extends Error {}

function setup(api) {
  const dependencies = {
    vue: { ...vue, onMounted() {} },
    'element-plus': { ElMessageBox: { confirm: async () => {} } },
    '../../stores/session': { useSessionStore: () => ({}) },
    '../../api/agentDrafts': { draftsApi: { policy: async () => ({}) } },
    '../../api/http': { ApiError },
    '../../api/agentSettings': { agentSettingsApi: api },
  }
  const instance = new Function('require', 'exports', script + '\nreturn { edit, editor, settings, policy, probe, probeNotice, probeError, callsError, load, models, saveProvider, deleteProvider, savePolicy }')(
    name => dependencies[name] ?? require(name), {},
  )
  instance.edit()
  return instance
}

const result = { message: '连接成功', latencyMs: 12 }
const record = { scene: 'TEST', model: 'test-model', success: false }
const initial = { enabled: false, draftApproved: false, draftExternal: false, bindings: {}, calls: [] }

test('editing any connection input or canceling clears prior success', async () => {
  const view = setup({ test: async () => result, load: async () => initial })
  await view.load()
  for (const [field, value] of [
    ['model', 'another-model'], ['protocol', 'ANTHROPIC'], ['baseUrl', 'https://example.invalid'],
    ['apiKey', 'mock-key'], ['clearKey', true], ['timeoutSeconds', 30],
  ]) {
    await view.probe(false)
    assert.match(view.probeNotice.value, /连接成功/)
    view.editor.value[field] = value
    assert.equal(view.probeNotice.value, '')
  }
  await view.probe(false)
  view.editor.value = undefined
  assert.equal(view.probeNotice.value, '')
})

test('stale failures are ignored while the failed attempt still refreshes calls', async () => {
  let rejectTest
  let loads = 0
  const view = setup({
    load: async () => ({ ...initial, calls: loads++ ? [record] : [] }),
    test: () => new Promise((_, reject) => { rejectTest = reject }),
  })
  await view.load()
  view.policy.value.enabled = true
  view.policy.value.bindings.COMMAND = { providerId: 1, model: 'draft-model' }
  const probe = view.probe(false)
  view.editor.value.model = 'another-model'
  rejectTest(new ApiError('测试失败'))
  await probe
  assert.equal(view.probeError.value, '')
  assert.deepEqual(view.settings.value.calls, [record])
  assert.equal(view.policy.value.enabled, true)
  assert.equal(view.policy.value.bindings.COMMAND.model, 'draft-model')
  assert.equal(view.editor.value.model, 'another-model')
})

test('a successful response after cancel and reopen refreshes calls without restoring the old notice', async () => {
  let resolveTest
  let loads = 0
  const success = { ...record, success: true }
  const view = setup({
    load: async () => ({ ...initial, calls: loads++ ? [success] : [] }),
    test: () => new Promise(resolve => { resolveTest = resolve }),
  })
  await view.load()
  const probe = view.probe(false)
  view.editor.value = undefined
  view.edit()
  resolveTest(result)
  await probe
  assert.equal(view.probeNotice.value, '')
  assert.deepEqual(view.settings.value.calls, [success])
})

test('connection and call refresh failures are reported independently', async () => {
  let loads = 0
  const view = setup({
    load: async () => {
      if (loads++ > 0) throw new ApiError('记录读取失败')
      return { ...initial, calls: [record] }
    },
    test: async () => { throw new ApiError('测试失败') },
  })
  await view.load()
  await view.probe(false)
  assert.equal(view.probeError.value, '测试失败')
  assert.match(view.callsError.value, /模型调用记录刷新失败/)
  assert.deepEqual(view.settings.value.calls, [record])
})

test('saving a provider preserves a team draft and adopts untouched server defaults', async () => {
  const command = { providerId: 1, model: 'saved-command' }
  const oldDefault = { providerId: 1, model: 'old-default' }
  const newDefault = { providerId: 1, model: 'new-default' }
  let snapshot = { ...initial, enabled: true, bindings: { COMMAND: command, DEFAULT: oldDefault } }
  let updatedPolicy
  const view = setup({
    load: async () => snapshot,
    saveProvider: async () => {
      snapshot = { ...snapshot, bindings: { COMMAND: command, DEFAULT: newDefault } }
    },
    update: async payload => {
      updatedPolicy = payload
      snapshot = { ...snapshot, ...payload, bindings: { ...payload.bindings, COMMAND: command } }
    },
  })
  await view.load()
  view.policy.value.enabled = false
  view.policy.value.bindings.COMMAND.model = 'draft-command'
  view.saveProvider()
  await new Promise(setImmediate)
  assert.equal(view.settings.value.enabled, true)
  assert.equal(view.policy.value.enabled, false)
  assert.equal(view.policy.value.bindings.COMMAND.model, 'draft-command')
  assert.deepEqual(view.policy.value.bindings.DEFAULT, newDefault)
  view.savePolicy()
  await new Promise(setImmediate)
  assert.equal(updatedPolicy.enabled, false)
  assert.equal(updatedPolicy.bindings.COMMAND.model, 'draft-command')
  assert.equal(view.policy.value.bindings.COMMAND.model, command.model)
})

test('provider deletion and subsequent reload preserve a team draft including an unbinding', async () => {
  const provider = { id: 2, name: 'Unused provider' }
  const command = { providerId: 1, model: 'saved-command' }
  const freshDefault = { providerId: 1, model: 'fresh-default' }
  let snapshot = { ...initial, providers: [provider], bindings: { COMMAND: command } }
  const view = setup({
    load: async () => snapshot,
    deleteProvider: async id => {
      assert.equal(id, provider.id)
      snapshot = { ...snapshot, providers: [] }
    },
  })
  await view.load()
  view.policy.value.draftApproved = true
  delete view.policy.value.bindings.COMMAND
  const editedDocument = { providerId: provider.id, model: 'draft-document' }
  view.policy.value.bindings.DOCUMENT = editedDocument
  await view.deleteProvider(provider)
  await new Promise(setImmediate)
  assert.deepEqual(view.settings.value.providers, [])
  assert.equal(view.policy.value.draftApproved, true)
  assert.equal(view.policy.value.bindings.COMMAND, undefined)
  assert.deepEqual(view.policy.value.bindings.DOCUMENT, editedDocument)
  snapshot = { ...snapshot, bindings: { ...snapshot.bindings, DEFAULT: freshDefault } }
  await view.load()
  assert.equal(view.policy.value.draftApproved, true)
  assert.equal(view.policy.value.bindings.COMMAND, undefined)
  assert.deepEqual(view.policy.value.bindings.DEFAULT, freshDefault)
  assert.deepEqual(view.policy.value.bindings.DOCUMENT, editedDocument)
})

test('model choices are cleared when the endpoint or credentials change, even if refetch fails', async () => {
  let fail = false
  const view = setup({
    models: async () => {
      if (fail) throw new ApiError('获取失败')
      return ['mock-model']
    },
  })
  for (const [field, value] of [
    ['apiKey', 'mock-key-a'], ['apiKey', 'mock-key-b'], ['clearKey', true],
    ['protocol', 'ANTHROPIC'], ['baseUrl', 'https://example.invalid'],
  ]) {
    await view.probe(true)
    assert.deepEqual(view.models.value, ['mock-model'])
    view.editor.value.model = 'mock-model'
    assert.deepEqual(view.models.value, ['mock-model'])
    view.editor.value[field] = value
    assert.deepEqual(view.models.value, [])
    assert.equal(view.editor.value.model, 'mock-model')
  }
  fail = true
  await view.probe(true)
  assert.equal(view.probeError.value, '获取失败')
  assert.deepEqual(view.models.value, [])
})

test('a failed refetch discards previous model choices with unchanged credentials', async () => {
  let rejectRefetch
  let attempts = 0
  const view = setup({
    models: () => attempts++ === 0
      ? Promise.resolve(['old-model'])
      : new Promise((_, reject) => { rejectRefetch = reject }),
  })
  await view.probe(true)
  assert.deepEqual(view.models.value, ['old-model'])
  const refetch = view.probe(true)
  assert.deepEqual(view.models.value, [])
  rejectRefetch(new ApiError('获取失败'))
  await refetch
  assert.equal(view.probeError.value, '获取失败')
  assert.deepEqual(view.models.value, [])
})

test('an in-flight model response cannot restore choices after switching credentials or reopening the editor', async () => {
  let resolveModels
  const view = setup({ models: () => new Promise(resolve => { resolveModels = resolve }) })
  const first = view.probe(true)
  view.editor.value.apiKey = 'mock-key-b'
  resolveModels(['stale-model'])
  await first
  assert.deepEqual(view.models.value, [])
  assert.equal(view.probeNotice.value, '')

  const second = view.probe(true)
  view.editor.value = undefined
  view.edit()
  resolveModels(['stale-model'])
  await second
  assert.deepEqual(view.models.value, [])
  assert.equal(view.probeNotice.value, '')
})
