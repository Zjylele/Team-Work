import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import ts from 'typescript'

class ApiError extends Error {
  constructor(status) {
    super(`API ${status}`)
    this.status = status
  }
}

function component(name, exports, dependencies) {
  const file = readFileSync(new URL(`../src/components/${name}.vue`, import.meta.url), 'utf8')
  const script = file.split('<script setup lang="ts">')[1].split('</script>')[0]
    .replace(/^import .*$/gm, '')
  const setup = new Function(...Object.keys(dependencies),
    ts.transpile(script + `\nreturn { ${exports} }`, { module: ts.ModuleKind.None }))
  return { ...setup(...Object.values(dependencies)), file }
}

const projects = [{ id: 1, name: '同名项目' }, { id: 2, name: '同名项目' }, { id: 3, name: '唯一项目' },
  { id: 4, name: '当前项目' }, { id: 5, name: '本项目' }, { id: 6, name: '这个项目' }]
const members = [{ id: 3, name: '小李' }, { id: 4, name: '小李' }, { id: 5, name: '小周' }]
const templates = [
  { id: 10, name: '交付', stages: ['需求', '开发', '验收'] },
  { id: 11, name: '常规', stages: ['开发', '验收'] },
]
const tasks = [
  { id: 7, title: '同名任务', stage: '开发', assigneeName: '小李' },
  { id: 8, title: '同名任务', stage: '验收', assigneeName: '小李' },
]
const settle = () => new Promise(resolve => setImmediate(resolve))

async function batchEditor(proposal, projectId, projectTasks = tasks) {
  const props = reactive({ open: true, draftKey: 'run-1', proposal, projectId })
  const calls = []
  const events = []
  let saved
  const state = component('AgentBatch',
    'data, valid, batch, projectChoice, templateChoice, hints, save, confirm, updateDue',
    {
      computed, ref, watch, ApiError,
      defineProps: () => props, defineEmits: () => () => {},
      window: { dispatchEvent: event => events.push(event.type) },
      get: async path => {
        if (!path.includes('/options')) return saved ? [saved] : []
        const project = Number(new URL(path, 'http://local').searchParams.get('projectId'))
        return { projects, members, templates, stages: project === 1 ? ['开发', '验收'] : ['开发'],
          tasks: project === 1 ? projectTasks : project === 2 ? [projectTasks[0]] : [], enabled: true }
      },
      post: async (path, body) => {
        calls.push({ path, body: JSON.parse(JSON.stringify(body)) })
        if (path.endsWith('/confirm')) return { ...saved, projectId: saved.data.projectId, taskIds: [7] }
        saved = { id: 'test', version: (saved?.version ?? 0) + 1,
          data: JSON.parse(JSON.stringify(body.data)), lines: ['预览'], projectId: null }
        return saved
      },
    })
  await settle()
  return { ...state, calls, events, props }
}

test('目标项目重名或不存在时保留线索并禁止保存预览', async () => {
  for (const project of ['同名项目', '找不到的项目']) {
    const editor = await batchEditor({ project, actions: [{ type: 'ADD_MEMBER', member: '小周' }] }, 1)
    assert.equal(editor.projectChoice.value, '')
    assert.equal(editor.valid.value, false)
    await editor.save()
    assert.equal(editor.calls.length, 0)
  }
})

test('当前项目指代绑定详情页项目，列表页出现同名项目时仍需手选', async () => {
  for (const project of ['当前项目', '本项目', '这个项目']) {
    const proposal = { project, actions: [{ type: 'ADD_MEMBER', member: '小周' }] }
    const detail = await batchEditor(proposal, 1)
    assert.equal(detail.projectChoice.value, 1)
    await detail.save()
    assert.equal(detail.calls[0].body.data.projectId, 1)

    const list = await batchEditor(proposal)
    assert.equal(list.projectChoice.value, '')
    await list.save()
    assert.equal(list.calls.length, 0)
  }
})

test('指定既有项目的提议同时带有新项目名时仍需确认目标', async () => {
  const editor = await batchEditor({
    project: '找不到的项目', name: '相近名称', actions: [{ type: 'ADD_MEMBER', member: '小周' }],
  })
  assert.equal(editor.projectChoice.value, '')
  await editor.save()
  assert.equal(editor.calls.length, 0)
  editor.projectChoice.value = null
  await settle()
  await editor.save()
  assert.equal(editor.calls.length, 1)
  assert.equal(editor.calls[0].body.data.projectId, null)
  assert.equal(editor.calls[0].body.data.name, '相近名称')
})

test('成员重名或不存在时保留姓名线索', async () => {
  const editor = await batchEditor({
    project: '唯一项目',
    actions: ['小李', '缺失成员', '小周'].map(member => ({ type: 'ADD_MEMBER', member })),
  })
  const actions = editor.data.value.actions
  assert.equal(editor.projectChoice.value, 3)
  assert.deepEqual(actions.map(action => action.memberId), [null, null, 5])
  assert.deepEqual(actions.slice(0, 2).map(action => editor.hints.get(action).member), ['小李', '缺失成员'])
  assert.equal(editor.valid.value, false)
})

test('改派使用阶段筛选同名任务，并保留未匹配的阶段线索', async () => {
  const editor = await batchEditor({
    actions: [
      { type: 'REASSIGN', member: '小周', task: '同名任务', stage: '验收' },
      { type: 'REASSIGN', member: '小周', task: '同名任务' },
      { type: 'REASSIGN', member: '小周', task: '同名任务', stage: '维护' },
    ],
  }, 1)
  const actions = editor.data.value.actions
  assert.deepEqual(actions.map(action => action.taskId), [8, null, null])
  assert.equal(editor.hints.get(actions[2]).stage, '维护')
  assert.match(editor.file, /task\.stage/)
})

test('旧版任务选项缺少阶段时仍可手选改派对象', async () => {
  const editor = await batchEditor({
    actions: [{ type: 'REASSIGN', member: '小周', task: '同名任务', stage: '开发' }],
  }, 1, [{ id: 7, title: '同名任务' }])
  const [action] = editor.data.value.actions
  assert.equal(action.taskId, null)
  action.taskId = 7
  assert.equal(editor.valid.value, true)
})

test('切换项目并返回时保留手选成员、任务和阶段', async () => {
  const editor = await batchEditor({
    actions: [
      { type: 'REASSIGN', member: '小李', task: '同名任务', stage: '开发' },
      { type: 'CREATE_TASK', member: '小周', title: '实现首页', stage: '开发', due: '2026-12-20' },
    ],
  }, 1)
  const [reassign, create] = editor.data.value.actions
  reassign.memberId = 4
  reassign.taskId = 8
  create.stage = '验收'
  editor.projectChoice.value = 2
  await settle()
  assert.equal(reassign.taskId, null)
  editor.projectChoice.value = 1
  await settle()
  assert.equal(reassign.taskId, 8)
  assert.equal(reassign.memberId, 4)
  assert.equal(create.stage, '验收')
  assert.equal(create.due, '2026-12-20')
})

test('模糊截止日期保留原文，选择具体日期后才能保存', async () => {
  const editor = await batchEditor({
    actions: [{ type: 'CREATE_TASK', member: '小周', title: '实现首页', stage: '开发', due: '最近' }],
  }, 1)
  const [action] = editor.data.value.actions
  assert.equal(action.due, '最近')
  assert.equal(editor.valid.value, false)
  await editor.save()
  assert.equal(editor.calls.length, 0)
  assert.match(editor.file, /原截止日期「{{ action\.due }}」/)
  assert.match(editor.file, /@input="updateDue\(action,/)
  editor.updateDue(action, '')
  assert.equal(action.due, '最近')
  assert.equal(editor.valid.value, false)
  editor.updateDue(action, '2028-02-29')
  await editor.save()
  assert.equal(editor.calls[0].body.data.actions[0].due, '2028-02-29')
})

test('不存在的日历日期可以明确留空后保存', async () => {
  const editor = await batchEditor({
    actions: [{ type: 'CREATE_TASK', member: '小周', title: '实现首页', stage: '开发', due: '2026-02-29' }],
  }, 1)
  const [action] = editor.data.value.actions
  assert.equal(editor.valid.value, false)
  await editor.save()
  assert.equal(editor.calls.length, 0)
  assert.match(editor.file, /@click="action\.due = ''">不设截止日期/)
  action.due = ''
  await editor.save()
  assert.equal(editor.calls[0].body.data.actions[0].due, '')
})

test('切换模板时保留仍有效的手选阶段，并在返回时恢复原选择', async () => {
  const editor = await batchEditor({
    name: '新项目',
    actions: [{ type: 'CREATE_TASK', member: '小周', title: '实现首页', stage: '开发' }],
  })
  const [action] = editor.data.value.actions
  editor.templateChoice.value = 10
  action.stage = '验收'
  editor.templateChoice.value = 11
  assert.equal(action.stage, '验收')
  await editor.save()
  editor.props.open = false
  await settle()
  editor.props.open = true
  await settle()
  editor.templateChoice.value = 10
  action.stage = '需求'
  editor.templateChoice.value = 11
  assert.equal(action.stage, '验收')
  editor.templateChoice.value = 10
  assert.equal(action.stage, '需求')
})

test('保存预览后人工确认，修改失效的负责人会阻止确认', async () => {
  const editor = await batchEditor({ actions: [{ type: 'ADD_MEMBER', member: '小周' }] }, 1)
  await editor.confirm()
  assert.equal(editor.calls.length, 0)
  await editor.save()
  assert.equal(editor.calls.length, 1)
  assert.equal(editor.batch.value.id, 'test')
  assert.deepEqual(editor.events, [])
  editor.data.value.actions[0].memberId = 999
  assert.equal(editor.valid.value, false)
  await editor.confirm()
  assert.equal(editor.calls.length, 1)
  editor.data.value.actions[0].memberId = 5
  await editor.confirm()
  assert.deepEqual(editor.calls[1], {
    path: '/api/agent/batches/test/confirm', body: { version: 1 },
  })
  assert.deepEqual(editor.events, ['teamwork:agent-executed'])
  assert.match(editor.file, /:disabled="!canConfirm" @click="confirm"/)
})

function assistant(saved, reply) {
  const props = reactive({ open: true, storageKey: 'assistant' })
  const storage = new Map([['assistant', saved]])
  const calls = []
  const answer = { requestId: 'answer-1', status: 'ANSWER', message: '查询成功',
    links: [{ label: '打开任务', to: '/tasks/7' }] }
  const state = component('AgentAssistant',
    'run, history, inputLocked, draft, submit, isLocalLink',
    {
      computed, ref, watch, nextTick, onBeforeUnmount: () => {}, ApiError,
      defineProps: () => props, defineEmits: () => () => {},
      sessionStorage: {
        getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value),
        removeItem: key => storage.delete(key),
      },
      crypto: { randomUUID: () => 'next-1' },
      window: { dispatchEvent: () => assert.fail('查询结果不应触发写入事件') },
      get: async path => path.endsWith('/settings/status') ? { available: true } : answer,
      post: async (_path, body) => {
        calls.push(body)
        return reply(body)
      },
    })
  return { ...state, calls, storage, answer }
}

test('查询结果中的站内链接可打开并保留查询恢复入口', async () => {
  const editor = assistant('answer-1', () => assert.fail('打开链接不应提交指令'))
  await settle()
  const [link] = editor.run.value.links
  assert.equal(link.to, '/tasks/7')
  assert.equal(editor.isLocalLink(link.to), true)
  assert.match(editor.file, /:to="link.to" @click="emit\('close'\)"/)
  const reopened = assistant(editor.storage.get('assistant'), () => assert.fail('恢复结果不应提交指令'))
  await settle()
  assert.deepEqual(reopened.run.value, editor.answer)
})

test('恢复 ANSWER 链接，下一条指令独立提交，历史保留查询结果', async () => {
  const editor = assistant(JSON.stringify({ id: 'answer-1', previous: '' }),
    body => ({ requestId: body.requestId, status: 'NO_ACTION', message: '下一条' }))
  await settle()
  assert.deepEqual(editor.run.value, editor.answer)
  assert.equal(editor.isLocalLink(editor.run.value.links[0].to), true)
  assert.equal(editor.isLocalLink('//external.example'), false)
  assert.equal(editor.inputLocked.value, false)
  editor.draft.value = '查询这个项目'
  editor.submit()
  await settle()
  assert.equal(editor.calls[0].previousRunId, undefined)
  assert.deepEqual(editor.history.value[0].result, editor.answer)
  assert.equal(editor.inputLocked.value, false)
})

test('ANSWER 后提交被拒绝时保留会话恢复入口', async () => {
  const editor = assistant(JSON.stringify({ id: 'answer-1', previous: '' }), () => {
    throw new ApiError(503)
  })
  await settle()
  editor.draft.value = '查询这个项目'
  editor.submit()
  await settle()
  assert.equal(editor.calls[0].previousRunId, undefined)
  assert.equal(JSON.parse(editor.storage.get('assistant')).id, 'answer-1')
  assert.deepEqual(editor.run.value, editor.answer)
})
