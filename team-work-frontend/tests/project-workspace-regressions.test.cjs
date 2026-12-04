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

async function openWorkspace(t, path, config, { includeEmptyStage = false } = {}) {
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
  await page.route('**/api/**', async route => {
    const request = route.request()
    const endpoint = new URL(request.url()).pathname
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
      '/api/projects/1/tasks': [task, { ...task, id: 2, title: '其它任务', status: 'DONE' }],
    }
    return route.fulfill({ json: responses[endpoint] ?? [] })
  })
  await page.goto(path)
  return { page, planRequests, viewDeletions }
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
