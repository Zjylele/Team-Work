// Run against the frontend preview with playwright-core installed.
const assert = require('node:assert/strict')
const { before, after, test } = require('node:test')
const { chromium } = require('playwright-core')

const projectPath = '/projects/1'
const defaultKey = 'team-work:task-views:1:1:default'
const baseURL = process.env.TEAMWORK_TEST_URL || 'http://127.0.0.1:5187'
const account = { id: 1, username: 'tester', displayName: '测试成员' }
const task = {
  id: 1, projectId: 1, stageId: 1, title: '保留的任务', description: null,
  assigneeId: 1, assigneeName: account.displayName, status: 'TODO', priority: 'NONE',
  startDate: null, dueDate: null, createdAt: '2026-12-04T00:00:00',
}
let browser

before(async () => {
  browser = await chromium.launch({
    channel: process.env.PLAYWRIGHT_CHANNEL || undefined,
    executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined,
  })
})
after(async () => { await browser?.close() })

async function openWorkspace(t, path, config, { includeEmptyStage = false, fixtures = {} } = {}) {
  const context = await browser.newContext({ baseURL })
  t.after(() => context.close())
  const page = await context.newPage()
  page.setDefaultTimeout(3500)
  if (config) await page.addInitScript(key => {
    if (sessionStorage.getItem('default-initialized')) return
    localStorage.setItem(key, '7')
    sessionStorage.setItem('default-initialized', 'true')
  }, defaultKey)

  const views = config ? [{
    id: 7, name: '测试视图', scope: 'PERSONAL', ownerId: 1,
    configJson: JSON.stringify({ mode: 'list', ...config }),
  }] : []
  let stages = [{ id: 1, projectId: 1, name: '现有阶段', sortOrder: 0 }]
  if (includeEmptyStage) stages.push({ id: 13, projectId: 1, name: '空阶段', sortOrder: 1 })
  const planRequests = []
  const viewDeletions = []
  const writes = []
  await page.route('**/api/**', async route => {
    const request = route.request()
    const endpoint = new URL(request.url()).pathname
    if (request.method() !== 'GET') writes.push([request.method(), endpoint, request.postDataJSON()])
    const override = fixtures[request.method() + ' ' + endpoint]
    if (override) return route.fulfill(typeof override === 'function' ? override(request) : override)
    if (request.method() === 'POST' && endpoint === '/api/projects/1/planning') {
      const body = request.postDataJSON()
      planRequests.push(body)
      if (body.kind === 'CYCLE' && (!body.startDate || !body.endDate)) {
        return route.fulfill({ status: 400, json: { message: '迭代需要开始和结束日期' } })
      }
      return route.fulfill({ json: { plan: { id: 1, ...body }, taskIds: [] } })
    }
    if (request.method() === 'DELETE' && endpoint === '/api/stages/13') {
      stages = stages.filter(stage => stage.id !== 13)
      return route.fulfill({ json: { message: '已删除' } })
    }
    if (endpoint === '/api/projects/1/stages' && includeEmptyStage && stages.length === 1) {
      return route.fulfill({ status: 500, json: { message: '刷新阶段失败' } })
    }
    if (request.method() === 'DELETE' && endpoint === '/api/projects/1/views/7') {
      viewDeletions.push(7)
      return route.fulfill({ status: 204 })
    }
    const responses = {
      '/api/auth/me': account,
      '/api/auth/csrf': { token: 'test-token', headerName: 'X-CSRF-TOKEN' },
      '/api/team': { id: 1, name: '测试团队', role: 'CREATOR', inviteCode: null },
      '/api/team/members': [{ ...account, role: 'CREATOR' }],
      '/api/projects': [{ id: 1, name: '测试项目', visibility: 'SHARED', role: 'OWNER' }],
      '/api/projects/1/stages': stages,
      '/api/projects/1/views': views,
      '/api/projects/1/workflow': { approverId: null },
      '/api/projects/1/tasks': [task, { ...task, id: 2, title: '其它任务', status: 'DONE' }],
    }
    return route.fulfill({ json: responses[endpoint] ?? [] })
  })
  await page.goto(path)
  return { page, planRequests, viewDeletions, writes }
}

async function openFilters(page) {
  await page.getByRole('button', { name: /^更多筛选/ }).click()
}

async function selectSavedView(page, name) {
  await page.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '保存的视图' }) }).click()
  await page.getByRole('option', { name, exact: true }).click()
}

test('#34 prompts for each missing cycle date before sending a request', async t => {
  const { page, planRequests } = await openWorkspace(t, projectPath + '/planning')
  await page.getByRole('button', { name: '新建迭代', exact: true }).first().click()
  const dialog = page.getByRole('dialog', { name: '新建迭代' })
  await dialog.getByRole('textbox', { name: '名称' }).fill('首轮迭代')
  const save = dialog.getByRole('button', { name: '保存', exact: true })
  await save.click()
  await dialog.getByText('请选择开始日期', { exact: true }).waitFor()
  await dialog.getByText('请选择结束日期', { exact: true }).waitFor()
  assert.equal(planRequests.length, 0)

  const start = dialog.getByRole('combobox', { name: '开始日期' })
  await start.fill('2026-12-04')
  await start.press('Enter')
  await dialog.getByText('请选择开始日期', { exact: true }).waitFor({ state: 'hidden' })
  await save.click()
  await dialog.getByText('请选择结束日期', { exact: true }).waitFor()
  assert.equal(planRequests.length, 0)

  const end = dialog.getByRole('combobox', { name: '结束日期' })
  await end.fill('2026-12-05')
  await end.press('Enter')
  await save.click()
  await dialog.waitFor({ state: 'hidden' })
  assert.deepEqual(planRequests.map(({ startDate, endDate }) => [startDate, endDate]), [['2026-12-04', '2026-12-05']])

  await page.goto(projectPath + '/planning?kind=MODULE')
  await page.getByRole('button', { name: '新建模块', exact: true }).first().click()
  const moduleDialog = page.getByRole('dialog', { name: '新建模块' })
  await moduleDialog.getByRole('textbox', { name: '名称' }).fill('无日期模块')
  await moduleDialog.getByRole('button', { name: '保存', exact: true }).click()
  await moduleDialog.waitFor({ state: 'hidden' })
  assert.equal(planRequests.length, 2)
  assert.equal(planRequests[1].kind, 'MODULE')
  assert.equal(planRequests[1].startDate, null)
  assert.equal(planRequests[1].endDate, null)
})

test('#33 clears the default from All Tasks and keeps the saved view', async t => {
  const { page, viewDeletions } = await openWorkspace(t, projectPath, { search: '保留' })
  const search = page.getByRole('textbox', { name: '搜索任务' })
  await page.waitForFunction(() => document.querySelector('[aria-label="搜索任务"]')?.value === '保留')
  await openFilters(page)
  await selectSavedView(page, '全部任务')
  await page.getByRole('button', { name: '取消默认', exact: true }).click()
  await page.reload()
  assert.equal(await search.inputValue(), '')
  assert.equal(await page.evaluate(key => localStorage.getItem(key), defaultKey), null)
  await openFilters(page)
  await selectSavedView(page, '测试视图 · 个人')
  assert.equal(await search.inputValue(), '保留')
  assert.deepEqual(viewDeletions, [])
})

test('#32 restores a default view with only its invalid stage filter removed', async t => {
  const { page } = await openWorkspace(t, projectPath, { stageId: 13, status: 'TODO' })
  await page.getByText('已忽略保存视图中已删除的阶段筛选', { exact: true }).waitFor()
  await page.getByText('保留的任务', { exact: true }).waitFor()
  assert.equal(await page.getByText('其它任务', { exact: true }).count(), 0)
  await openFilters(page)
  await page.getByText('所有阶段', { exact: true }).waitFor()
  await page.locator('#project-task-filters').getByText('测试视图 · 个人', { exact: true }).waitFor()
  assert.equal(await page.evaluate(key => localStorage.getItem(key), defaultKey), '7')

  await selectSavedView(page, '全部任务')
  await page.getByText('其它任务', { exact: true }).waitFor()
  await selectSavedView(page, '测试视图 · 个人')
  await page.getByText('保留的任务', { exact: true }).waitFor()
  assert.equal(await page.getByText('其它任务', { exact: true }).count(), 0)
})

test('#32 clears the deleted stage filter even when refreshing the stage list fails', async t => {
  const { page } = await openWorkspace(t, projectPath, { stageId: 13, status: 'TODO' }, { includeEmptyStage: true })
  await openFilters(page)
  const filters = page.locator('#project-task-filters')
  await filters.getByText('空阶段', { exact: true }).waitFor()
  assert.equal(await page.getByText('保留的任务', { exact: true }).count(), 0)

  await page.getByRole('button', { name: /项目设置/ }).click()
  const settings = page.getByRole('dialog', { name: '项目设置' })
  const stageName = settings.getByRole('textbox', { name: '阶段 2 名称' })
  assert.equal(await stageName.inputValue(), '空阶段')
  const emptyStage = settings.locator('.stage-row').filter({
    has: page.getByRole('textbox', { name: '阶段 2 名称' }),
  })
  await emptyStage.getByRole('button', { name: '删除空阶段' }).click()
  await page.getByText('已忽略保存视图中已删除的阶段筛选', { exact: true }).waitFor()
  await page.getByText('刷新阶段失败', { exact: true }).waitFor()
  await page.keyboard.press('Escape')
  await settings.waitFor({ state: 'hidden' })

  await filters.getByText('所有阶段', { exact: true }).waitFor()
  await filters.getByText('测试视图 · 个人', { exact: true }).waitFor()
  await page.getByText('保留的任务', { exact: true }).waitFor()
  assert.equal(await page.getByText('其它任务', { exact: true }).count(), 0)
})

test('#41 checks the 64-character portfolio limit before both create and edit', async t => {
  const current = { id: 2, name: '原项目集', projectIds: [] }
  const { page, writes } = await openWorkspace(t, '/portfolios', null, { fixtures: {
    'GET /api/portfolios': { json: [current] },
    'GET /api/portfolios/2/summary': { json: { total: 0, memberLoads: [] } },
    'POST /api/portfolios': { json: current },
    'PUT /api/portfolios/2': { json: current },
  } })
  for (const name of ['新建项目集', '编辑项目集']) {
    await page.getByRole('button', { name }).click()
    const dialog = page.getByRole('dialog', { name })
    const field = dialog.getByRole('textbox')
    const save = dialog.getByRole('button', { name: '保存', exact: true })
    const before = writes.length
    await field.fill('研'.repeat(65))
    await dialog.getByText(/名称不能超过 64 个字符/).waitFor()
    assert.equal(await save.isDisabled(), true)
    await field.press('Enter')
    assert.equal(writes.length, before)
    await field.fill('研'.repeat(64))
    await save.click()
    await dialog.waitFor({ state: 'hidden' })
    assert.equal(writes.length, before + 1)
    assert.equal(writes.at(-1)[2].name, '研'.repeat(64))
  }
  assert.deepEqual(writes.map(([verb, path]) => [verb, path]), [['POST', '/api/portfolios'], ['PUT', '/api/portfolios/2']])
})

test('#46 explains a departed assignee and clears only that filter and the browser default', async t => {
  const { page, writes } = await openWorkspace(t, projectPath, { assigneeId: 8, status: 'TODO' })
  await page.getByText(/负责人已退队/).waitFor()
  await page.getByText('没有匹配的任务', { exact: true }).waitFor()
  await openFilters(page)
  await page.locator('#project-task-filters').getByText('已退队成员', { exact: true }).waitFor()
  await page.getByRole('button', { name: '清除负责人筛选并取消默认' }).click()
  await page.getByText('保留的任务', { exact: true }).waitFor()
  assert.equal(await page.getByText('其它任务', { exact: true }).count(), 0)
  assert.equal(await page.evaluate(key => localStorage.getItem(key), defaultKey), null)
  await page.reload()
  await page.getByRole('button', { name: '列表', exact: true }).click()
  await page.getByText('其它任务', { exact: true }).waitFor()
  await openFilters(page)
  await selectSavedView(page, '测试视图 · 个人')
  await page.getByRole('button', { name: '清除负责人筛选', exact: true }).click()
  await page.getByText('保留的任务', { exact: true }).waitFor()
  assert.deepEqual(writes, [])
})

test('#46 refreshes a departed assignee on in-app return without reloading', async t => {
  let memberLeft = false
  const { page } = await openWorkspace(t, projectPath, { assigneeId: 8, status: 'TODO' }, { fixtures: {
    'GET /api/team/members': () => ({
      json: memberLeft ? [account] : [account, { id: 8, displayName: '苏青', role: 'MEMBER' }],
    }),
  } })
  await page.getByText('没有匹配的任务', { exact: true }).waitFor()
  await openFilters(page)
  await page.locator('#project-task-filters').getByText('苏青', { exact: true }).waitFor()
  await page.locator('.project-header a[href="/projects"]').click()
  await page.waitForURL('**/projects')
  memberLeft = true
  await page.goBack()
  await page.getByText(/负责人已退队/).waitFor()
  await page.getByRole('button', { name: '清除负责人筛选并取消默认' }).click()
  await page.getByText('保留的任务', { exact: true }).waitFor()
  assert.equal(await page.getByText('其它任务', { exact: true }).count(), 0)
  assert.equal(await page.evaluate(key => localStorage.getItem(key), defaultKey), null)
})

test('#46 preserves historical task matches for departed members', async t => {
  const past = { ...task, id: 9, assigneeId: 8, assigneeName: '苏青', title: '已交付文档', status: 'DONE' }
  const { page } = await openWorkspace(t, projectPath, { assigneeId: 8 }, { fixtures: {
    'GET /api/projects/1/tasks': { json: [task, past] },
  } })
  await page.getByText('已交付文档', { exact: true }).waitFor()
  assert.equal(await page.getByText('保留的任务', { exact: true }).count(), 0)
  await openFilters(page)
  await page.locator('#project-task-filters').getByText('苏青（已退队）', { exact: true }).waitFor()
  assert.equal(await page.evaluate(key => localStorage.getItem(key), defaultKey), '7')
})

test('#46 an active member without tasks is not marked as departed', async t => {
  const { page } = await openWorkspace(t, projectPath, { assigneeId: 8 }, { fixtures: {
    'GET /api/team/members': { json: [account, { id: 8, displayName: '苏青' }] },
  } })
  await page.getByText('没有匹配的任务', { exact: true }).waitFor()
  await openFilters(page)
  await page.locator('#project-task-filters').getByText('苏青', { exact: true }).waitFor()
  assert.equal(await page.getByText(/负责人已退队/).count(), 0)
})

test('#48 compares the union of saved and current tasks, but not if the baseline failed', async t => {
  const fixtures = {
    'GET /api/projects/1/baselines': { json: [{ id: 3, name: '发布排期' }, { id: 4, name: '旧排期' }] },
    'GET /api/projects/1/baselines/3': { json: [
      { taskId: 1, title: task.title, startDate: null, dueDate: '2026-12-12' },
      { taskId: 2, title: '已移除任务', startDate: null, dueDate: null },
    ] },
    'GET /api/projects/1/baselines/4': { status: 500, json: { message: '读取失败' } },
    'GET /api/projects/1/tasks': { json: [
      { ...task, dueDate: '2026-12-14' },
      { ...task, id: 3, title: '新增任务', startDate: '2026-12-15', dueDate: '2026-12-16' },
    ] },
  }
  const { page } = await openWorkspace(t, projectPath + '/operations', null, { fixtures })
  const panel = page.locator('.baseline-panel')
  async function choose(name) {
    await panel.locator('.el-select').click()
    await page.getByRole('option', { name }).click()
  }
  await choose('发布排期')
  await panel.getByText('延后 2 天').waitFor()
  await panel.getByText('当前任务已不存在').waitFor()
  const added = panel.getByRole('row', { name: /新增任务/ })
  await added.getByText('基线后新增').waitFor()
  await added.getByText('2026-12-15 至 2026-12-16').waitFor()
  assert.equal(await panel.locator('tbody tr').count(), 3)
  await choose('旧排期')
  await panel.getByText('基线读取失败').waitFor()
  assert.equal(await panel.getByText('基线后新增').count(), 0)
})

test('#51 only approval-free boards offer direct creation in Done', async t => {
  const fixtures = { 'GET /api/projects/1/workflow': { json: { approverId: 1 } } }
  const { page, writes } = await openWorkspace(t, projectPath, { mode: 'board' }, { fixtures })
  const create = status => page.getByRole('button', { name: '在' + status + '新建任务' })
  await create('进行中').waitFor()
  assert.equal(await create('已完成').count(), 0)
  assert.equal(await create('待验收').count(), 0)
  await page.locator('[data-status=DONE]').getByText(/审批通过后/).waitFor()
  fixtures['GET /api/projects/1/workflow'] = { status: 503, json: { message: '暂不可用' } }
  await page.reload()
  await create('待开始').waitFor()
  assert.equal(await create('已完成').count(), 0)
  fixtures['GET /api/projects/1/workflow'] = { json: { approverId: null } }
  await page.reload()
  await create('已完成').click()
  const dialog = page.getByRole('dialog', { name: '新建任务' })
  await dialog.getByRole('textbox', { name: '标题' }).fill('待审批')
  // Another administrator just enabled approval while this dialog was open.
  fixtures['GET /api/projects/1/workflow'] = { json: { approverId: 1 } }
  await dialog.getByRole('button', { name: '创建任务' }).click()
  await dialog.getByText(/审批通过后/).waitFor()
  assert.deepEqual(writes, [])
})


test('#51 creates tasks in the intended column with a single atomic request', async t => {
  const fixtures = {
    'POST /api/projects/1/tasks': request => {
      const body = request.postDataJSON()
      return { json: { ...task, id: 3, title: body.title, status: body.initialStatus ?? 'TODO' } }
    },
    'GET /api/tasks/3': { json: { ...task, id: 3, title: '原子创建' } },
  }
  const { page, writes } = await openWorkspace(t, projectPath, { mode: 'board' }, { fixtures })
  for (const [label, status] of [['进行中', 'DOING'], ['已完成', 'DONE']]) {
    await page.getByRole('button', { name: '在' + label + '新建任务' }).click()
    const dialog = page.getByRole('dialog', { name: '新建任务' })
    await dialog.getByRole('textbox', { name: '标题' }).fill('原子创建')
    await dialog.getByRole('button', { name: '创建任务' }).click()
    await page.waitForURL('**/tasks/3')
    assert.deepEqual(writes.map(([method, url]) => [method, url]), [['POST', '/api/projects/1/tasks']])
    assert.equal(writes[0][2].initialStatus, status)
    writes.length = 0
    await page.goto(projectPath)
  }
})

test('#51 rejected atomic creation leaves the dialog and does not navigate or correct status', async t => {
  const fixtures = {
    'POST /api/projects/1/tasks': request => request.postDataJSON().initialStatus === 'DONE'
      ? { status: 409, json: { message: '请通过审批完成或退回任务' } }
      : { json: { ...task, id: 3, title: '并发开启审批', status: 'TODO' } },
    'PUT /api/tasks/3/status': { status: 409, json: { message: '请通过审批完成或退回任务' } },
  }
  const { page, writes } = await openWorkspace(t, projectPath, { mode: 'board' }, { fixtures })
  await page.getByRole('button', { name: '在已完成新建任务' }).click()
  const dialog = page.getByRole('dialog', { name: '新建任务' })
  const title = dialog.getByRole('textbox', { name: '标题' })
  await title.fill('并发开启审批')
  // The approval-free recheck passed, but the backend must reject the raced write.
  await dialog.getByRole('button', { name: '创建任务' }).click()
  await page.getByText('请通过审批完成或退回任务', { exact: true }).waitFor()
  assert.equal(await title.inputValue(), '并发开启审批')
  assert.equal(new URL(page.url()).pathname, projectPath)
  assert.deepEqual(writes.map(([method, url]) => [method, url]), [['POST', '/api/projects/1/tasks']])
  assert.equal(writes[0][2].initialStatus, 'DONE')
})
