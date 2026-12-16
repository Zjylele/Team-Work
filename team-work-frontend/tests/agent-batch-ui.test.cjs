// Run against a Vite dev server or preview with playwright-core installed.
const assert = require('node:assert/strict')
const { before, after, test } = require('node:test')
const { chromium } = require('playwright-core')

const baseURL = process.env.TEAMWORK_TEST_URL || 'http://localhost:5173'
const origin = new URL(baseURL).origin
const batchPath = '/api/agent/batches'
const account = { id: 11, username: 'tester', displayName: '王敏' }
const project = { id: 81, name: '校园活动', visibility: 'SHARED', role: 'OWNER' }
const members = [{ id: 11, name: '王敏' }, { id: 22, name: '李然' }]
const responses = {
  '/api/auth/me': account,
  '/api/auth/csrf': { token: 'mock-token', headerName: 'X-CSRF-TOKEN' },
  '/api/team': { id: 1, name: '测试团队', role: 'CREATOR', inviteCode: null },
  '/api/team/members': [{ ...account, role: 'CREATOR' }],
  '/api/projects': [project],
  '/api/agent/settings/status': { enabled: true, available: true, admin: true },
  [batchPath]: [],
  [`${batchPath}/options`]: { enabled: true, projects: [project], members,
    templates: [], stages: ['开发'], tasks: [] },
}
let browser

before(async () => {
  browser = await chromium.launch({
    channel: process.env.PLAYWRIGHT_CHANNEL || undefined,
    executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined,
  })
})
after(async () => { await browser?.close() })

async function openProposal(t, message, batch) {
  const context = await browser.newContext({ baseURL, serviceWorkers: 'block', viewport: { width: 1360, height: 900 } })
  t.after(() => context.close())
  const writes = []
  await context.route('**/*', async route => {
    const request = route.request()
    const { pathname, origin: requestOrigin } = new URL(request.url())
    const method = request.method()
    if (requestOrigin !== origin) return route.abort()
    if (!pathname.startsWith('/api/')) return route.continue()
    if (method === 'GET') return route.fulfill({ json: responses[pathname] ?? [] })
    if (method === 'POST' && pathname === '/api/agent/runs') {
      const { requestId } = request.postDataJSON()
      return route.fulfill({ json: { requestId, status: 'NO_ACTION', message: '请打开组合操作核对。', batch } })
    }
    writes.push({ method, pathname, body: request.postData() ? request.postDataJSON() : null })
    if (method === 'POST' && pathname === batchPath) {
      return route.fulfill({ json: { id: 'mock-batch', version: 1, data: writes.at(-1).body.data,
        projectId: null, taskIds: [], lines: ['组合预览'] } })
    }
    return route.abort()
  })
  const page = await context.newPage()
  page.setDefaultTimeout(5000)
  await page.goto('/projects')
  await page.getByLabel('输入单项指令').fill(message)
  await page.getByRole('button', { name: '发送指令' }).click()
  await page.getByRole('button', { name: '打开组合操作' }).click()
  const dialog = page.getByRole('dialog', { name: '组合操作' })
  await dialog.getByRole('group', { name: '项目和操作' }).waitFor()
  await dialog.locator('[aria-busy="false"]').waitFor()
  return { dialog, writes }
}

test('对话预填保留未知项目和两条成员操作，禁止保存预览', async t => {
  const { dialog, writes } = await openProposal(t, '把王敏和李然加入不存在的项目', {
    project: '不存在的项目', name: null, visibility: null,
    actions: members.map(({ name }) => ({ type: 'ADD_MEMBER', member: name })),
  })
  const target = dialog.getByRole('combobox', { name: '目标项目', exact: true })
  assert.equal(await target.locator('option:checked').textContent(), '待选择项目 · 不存在的项目')
  const selectedMembers = dialog.getByRole('combobox', { name: '团队成员', exact: true })
  assert.deepEqual(await selectedMembers.evaluateAll(selects => selects.map(select => select.value)), ['11', '22'])
  assert.equal(await dialog.getByRole('button', { name: '保存预览' }).isDisabled(), true)
  assert.equal(await dialog.getByRole('button', { name: '确认执行' }).isDisabled(), true)
  assert.deepEqual(writes, [])
})

test('明确不设截止日期后可保存预览，送出的截止日期为空', async t => {
  const { dialog, writes } = await openProposal(t, '校园活动的开发阶段给王敏创建实现报名，最近完成', {
    project: project.name, name: null, visibility: null,
    actions: [{ type: 'CREATE_TASK', member: account.displayName, stage: '开发', title: '实现报名', due: '最近' }],
  })
  const save = dialog.getByRole('button', { name: '保存预览' })
  const confirm = dialog.getByRole('button', { name: '确认执行' })
  await dialog.getByText('原截止日期「最近」需要确认。请选择日期，或明确留空。', { exact: true }).waitFor()
  assert.equal(await save.isDisabled(), true)
  await dialog.getByRole('button', { name: '不设截止日期' }).click()
  assert.equal(await dialog.getByLabel('截止日期').inputValue(), '')
  assert.equal(await save.isEnabled(), true)
  assert.equal(await confirm.isDisabled(), true)
  assert.deepEqual(writes, [])
  await save.click()
  await dialog.getByRole('heading', { name: '已保存的预览' }).waitFor()
  assert.deepEqual(writes.map(({ method, pathname }) => [method, pathname]), [['POST', batchPath]])
  assert.deepEqual(writes[0].body.data.actions, [{ type: 'CREATE_TASK', memberId: 11,
    stage: '开发', title: '实现报名', due: '', taskId: null }])
})
