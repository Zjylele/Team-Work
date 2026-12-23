// Run against a Vite dev server or preview with playwright-core installed.
const assert = require('node:assert/strict')
const { before, after, test } = require('node:test')
const { chromium } = require('playwright-core')

const baseURL = process.env.TEAMWORK_TEST_URL || 'http://localhost:5173'
const draftPath = '/api/agent/drafts/test-draft'
const evidence = '任务：实现报名页面\n负责人：王敏\n截止日期：2026-12-16'
const account = { id: 11, username: 'tester', displayName: '王敏' }
const preview = { blockers: [], warnings: [], planText: '', briefText: '', additions: [] }
let browser

before(async () => {
  browser = await chromium.launch({
    channel: process.env.PLAYWRIGHT_CHANNEL || undefined,
    executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined,
  })
})
after(async () => { await browser?.close() })

async function openDraft(t, plans = [{ id: 'p1', type: 'MILESTONE', name: '首轮验收（2026-12-18）',
  start: '', end: '2026-12-18', taskIds: ['t1', 't2'] }], due = '2026-12-16', extractionWarning = '') {
  const context = await browser.newContext({ baseURL, serviceWorkers: 'block' })
  t.after(() => context.close())
  const page = await context.newPage()
  page.setDefaultTimeout(5000)
  let draft = {
    id: 'test-draft', version: 1, status: 'EDITING', message: '', receipt: null,
    preview: { ...preview, warnings: extractionWarning ? [extractionWarning] : [] },
    updatedAt: '2026-12-11T00:00:00',
    data: {
      name: '校园活动', visibility: 'PRIVATE', templateId: null, skipBrief: false,
      goal: '实现报名', deliverables: '报名页面', acceptance: '可提交报名', notes: '',
      stages: ['开发'], removed: [], extractionWarning,
      tasks: [
        { id: 't1', title: '实现报名页面', stage: '开发', ownerId: 11, ownerName: '王敏',
          due, source: '原文明确', evidence, dependency: '' },
        { id: 't2', title: '核验报名', stage: '开发', ownerId: null, ownerName: '',
          due: '', source: '手工补充', evidence: '', dependency: '' },
      ],
      plans,
    },
  }
  const calls = []
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (request.method() === 'POST' && path === draftPath + '/preview') {
      calls.push(request.postDataJSON())
      return route.fulfill({ json: preview })
    }
    if (request.method() === 'PUT' && path === draftPath) {
      const body = request.postDataJSON()
      calls.push(body)
      draft = { ...draft, version: draft.version + 1, data: body.data }
      return route.fulfill({ json: draft })
    }
    if (request.method() !== 'GET') {
      calls.push(request.postDataJSON())
      return route.abort()
    }
    const responses = {
      '/api/auth/me': account,
      '/api/auth/csrf': { token: 'mock-token', headerName: 'X-CSRF-TOKEN' },
      '/api/team': { id: 1, name: '测试团队', role: 'CREATOR', inviteCode: null },
      '/api/team/members': [{ ...account, role: 'CREATOR' }],
      '/api/agent/drafts/options': { members: [{ id: 11, name: '王敏' }, { id: 22, name: '李然' }], templates: [] },
      '/api/agent/drafts/policy': { enabled: true, external: false, approved: true, draftDays: 7, receiptDays: 30 },
      [draftPath]: draft,
    }
    return route.fulfill({ json: responses[path] ?? [] })
  })
  await page.goto('/projects/agent-draft?draft=test-draft')
  await page.getByRole('button', { name: '保存草稿' }).waitFor()
  return { page, calls }
}

async function openTasks(page) {
  await page.getByRole('tab', { name: /任务草案/ }).click()
  return page.getByRole('row').filter({ has: page.getByRole('checkbox', { name: '选择任务 实现报名页面' }) })
}

async function projectEdits(page, calls) {
  await page.getByRole('button', { name: '刷新当前编辑的预览' }).click()
  await page.getByText('无提交阻塞项', { exact: true }).waitFor()
  assert.equal(calls.length, 1)
  return calls[0].data
}

test('材料被截断时确认框再次提示遗漏范围，取消不创建项目', async t => {
  const { page, calls } = await openDraft(t, [], '', '任务已截断，仅提取前 50 项。')
  await page.getByText('任务已截断，仅提取前 50 项。', { exact: true }).waitFor()
  const dialog = page.waitForEvent('dialog')
  const click = page.getByRole('button', { name: '确认并创建' }).click()
  const confirm = await dialog
  const message = confirm.message()
  await confirm.dismiss()
  await click
  assert.match(message, /任务.*50/)
  assert.match(message, /预览/)
  assert.equal(calls.length, 0)
})

test('单行改派在预览请求中标为用户指定并保留证据', async t => {
  const { page, calls } = await openDraft(t)
  const row = await openTasks(page)
  await row.getByRole('combobox', { name: '负责人', exact: true }).selectOption('22')
  await row.getByText('用户指定', { exact: true }).waitFor()
  const [task] = (await projectEdits(page, calls)).tasks
  assert.deepEqual([task.ownerId, task.ownerName, task.source, task.evidence], [22, '李然', '用户指定', evidence])
})

test('单行改期在预览请求中标为用户指定并保留证据', async t => {
  const { page, calls } = await openDraft(t)
  const row = await openTasks(page)
  await row.getByLabel('截止日期').fill('2026-12-19')
  await row.getByText('用户指定', { exact: true }).waitFor()
  const [task] = (await projectEdits(page, calls)).tasks
  assert.deepEqual([task.due, task.source, task.evidence], ['2026-12-19', '用户指定', evidence])
})

for (const correction of ['2026-02-28', '']) {
  test('无法解析的截止日期需显式处理：' + (correction || '不设日期'), async t => {
    const { page, calls } = await openDraft(t, [], '2026-02-30')
    const row = await openTasks(page)
    assert.match(await row.innerText(), /2026-02-30/)
    const field = row.getByLabel('截止日期', { exact: true })
    assert.equal(await field.getAttribute('aria-invalid'), 'true')
    if (correction) await field.fill(correction)
    else await row.getByRole('button', { name: '不设截止日期' }).click()
    await row.getByText('用户指定', { exact: true }).waitFor()
    const [task] = (await projectEdits(page, calls)).tasks
    assert.deepEqual([task.due, task.source, task.evidence], [correction, '用户指定', evidence])
  })
}

test('里程碑可直接采用区间末日且不改变迭代的开始日期', async t => {
  const { page, calls } = await openDraft(t, ['MILESTONE', 'CYCLE'].map((type, i) => ({
    id: 'p' + i, type, name: '验收', start: '2026-12-16', end: '2026-12-18', taskIds: [],
  })))
  await page.getByRole('tab', { name: '计划与关联' }).click()
  await page.getByRole('button', { name: '采用当前目标日期' }).click()
  const { plans } = await projectEdits(page, calls)
  assert.deepEqual(plans.map(p => [p.start, p.end]), [['', '2026-12-18'], ['2026-12-16', '2026-12-18']])
})

test('旧草案里程碑改期后保存干净的名称和新日期', async t => {
  const { page, calls } = await openDraft(t)
  await page.getByRole('tab', { name: '计划与关联' }).click()
  await page.getByLabel('目标日期').fill('2026-12-20')
  await page.getByRole('button', { name: '保存草稿' }).click()
  await page.getByText('已保存草稿和对应的提交预览。', { exact: true }).waitFor()
  assert.deepEqual(calls[0].data.plans.map(plan => [plan.name, plan.end]), [['首轮验收', '2026-12-20']])
  assert.equal(await page.getByLabel('名称', { exact: true }).inputValue(), '首轮验收')
})

test('旧草案里程碑改期会完整移除旧区间并保留标题中的其他日期', async t => {
  const cases = [
    ['首轮验收（2026-12-16 至 2026-12-18）', '首轮验收'],
    ['首轮验收(2026-12-16到2026-12-18)', '首轮验收'],
    ['首轮验收 2026-12-16-2026-12-18', '首轮验收'],
    ['首轮验收（另有复盘 2026-11-01）（2026-12-16～2026-12-18）', '首轮验收（另有复盘 2026-11-01）'],
    ['首轮验收（另一批次 2026-12-15 — 2026-12-18）', '首轮验收（另一批次 2026-12-15 — 2026-12-18）'],
  ]
  const start = '2026-12-16'
  const { page, calls } = await openDraft(t, cases.map(([name], index) => ({
    id: `p${index + 1}`, type: 'MILESTONE', name, start, end: '2026-12-18', taskIds: [],
  })))
  await page.getByRole('tab', { name: '计划与关联' }).click()
  const names = page.getByLabel('名称', { exact: true })
  const newDate = '2026-12-20'
  for (let index = 0; index < cases.length; index++) {
    await page.getByLabel('目标日期').nth(index).fill(newDate)
  }
  await page.getByRole('button', { name: '保存草稿' }).click()
  await page.getByText('已保存草稿和对应的提交预览。', { exact: true }).waitFor()
  assert.deepEqual(calls[0].data.plans.map(plan => [plan.name, plan.start, plan.end]),
    cases.map(([, name]) => [name, '', newDate]))
  assert.deepEqual(await names.evaluateAll(inputs => inputs.map(input => input.value)), cases.map(([, name]) => name))
})

test('移除已勾选的任务会更新批量分配计数及计划关联', async t => {
  const { page, calls } = await openDraft(t)
  const row = await openTasks(page)
  await row.getByRole('checkbox').check()
  await page.getByRole('checkbox', { name: '选择任务 核验报名' }).check()
  await page.getByRole('button', { name: '批量分配（2）' }).waitFor()
  page.once('dialog', dialog => dialog.accept())
  await row.getByRole('button', { name: '移除', exact: true }).click()
  await page.getByRole('button', { name: '批量分配（1）' }).waitFor()
  await page.getByRole('tab', { name: '任务草案 (1)' }).waitFor()
  const data = await projectEdits(page, calls)
  assert.deepEqual(data.tasks.map(task => task.id), ['t2'])
  assert.deepEqual(data.plans[0].taskIds, ['t2'])
  assert.deepEqual(data.removed, ['实现报名页面'])
})
