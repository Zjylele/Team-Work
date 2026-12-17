// Start Vite, make playwright-core available, then run node --test tests/calendar-directory.test.cjs.
// TEAMWORK_TEST_URL selects the dev server; BROWSER_CHANNEL selects an installed Chromium browser.
const assert = require('node:assert/strict')
const { before, after, test } = require('node:test')
const { chromium } = require('playwright-core')

const baseURL = process.env.TEAMWORK_TEST_URL || 'http://127.0.0.1:5173'
let browser

before(async () => {
  browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge' })
})
after(async () => { await browser?.close() })

async function teamPage(t, api) {
  const context = await browser.newContext({ baseURL, timezoneId: 'America/Los_Angeles' })
  t.after(() => context.close())
  const page = await context.newPage()
  const self = { id: 1, displayName: '改名前', role: 'MEMBER' }
  const responses = {
    '/api/auth/csrf': { token: 'test-csrf', headerName: 'X-XSRF-TOKEN' },
    '/api/auth/me': self,
    '/api/team': { id: 1, name: '测试团队', role: 'MEMBER' },
    '/api/team/members': [self, { id: 2, displayName: '同事', role: 'CREATOR' }],
    ...api,
  }
  page.setDefaultTimeout(8000)
  await page.route(new URL('/api/**', baseURL).href, route => {
    const path = new URL(route.request().url()).pathname
    if (!Object.hasOwn(responses, path)) return route.fulfill({ status: 404 })
    const value = responses[path]
    return route.fulfill({ json: typeof value === 'function' ? value(route.request()) : value })
  })
  return page
}

test('项目文档按上海团队日期统计，仅计截止日早于今天的未完成任务', async t => {
  const page = await teamPage(t, {
    '/api/projects/7/pages': [],
    '/api/projects/7/tasks': [
      { status: 'TODO', dueDate: '2026-11-30' },
      { status: 'TODO', dueDate: '2026-12-01' },
      { status: 'DONE', dueDate: '2026-11-29' },
      { status: 'DOING', dueDate: null },
    ],
    '/api/team/calendar-context': {
      today: '2026-12-01', weekStart: '2026-11-30', weekEnd: '2026-12-07', zoneId: 'Asia/Shanghai',
    },
  })
  await page.clock.setFixedTime(new Date('2026-12-01T02:00:00Z'))
  await page.goto('/projects/7/pages')
  const metric = page.locator('.pw-stat').filter({ hasText: '逾期未完成' })
  await metric.getByText('1', { exact: true }).waitFor()
  assert.equal(await metric.locator('strong').innerText(), '1')
})

test('保存个人显示名后立即返回通讯录，资料和成员列表都使用服务端显示名', async t => {
  const page = await teamPage(t, {
    '/api/me': request => ({ displayName: request.postDataJSON().displayName.trim() }),
  })
  await page.goto('/directory')
  await page.getByRole('link', { name: '编辑个人资料' }).click()
  await page.locator('.el-card').filter({ has: page.getByRole('heading', { name: '显示名' }) })
    .getByRole('textbox').fill(' 改名后 ')
  await page.getByRole('button', { name: '保存', exact: true }).click()
  await page.getByText('显示名已更新', { exact: true }).waitFor()
  await page.goBack()
  assert.equal(await page.locator('.profile h2').innerText(), '改名后')
  assert.equal(await page.locator('.member[aria-pressed=true] span:last-child').innerText(), '改名后')
  assert.equal(await page.locator('.profile-details dd').last().innerText(), '成员')
  assert.equal(await page.locator('.member').count(), 2)
})

test('#47 离队成员的登记计入实际工时，不计入当前团队饱和度', async t => {
  const page = await teamPage(t, {
    '/api/projects': [{ id: 7, name: '工时验证', role: 'MEMBER', visibility: 'SHARED' }],
    '/api/projects/7/workflow': { approverId: null, assignmentReminder: true, statusReminder: true, dueReminder: false },
    '/api/projects/7/members': [{ accountId: 2, displayName: '同事', role: 'OWNER' }],
    '/api/projects/7/baselines': [],
    '/api/projects/7/capacity': [
      { accountId: 1, activeContributor: true, taskCount: 0, plannedMinutes: 0, loggedMinutes: 45, capacityMinutes: 960 },
      { accountId: 2, activeContributor: true, taskCount: 0, plannedMinutes: 0, loggedMinutes: 0, capacityMinutes: 960 },
      { accountId: 3, activeContributor: false, taskCount: 0, plannedMinutes: 0, loggedMinutes: 75, capacityMinutes: 0 },
    ],
  })
  await page.goto('/projects/7/operations')
  await page.getByPlaceholder('开始日期').fill('2025-01-06')
  const end = page.getByPlaceholder('结束日期')
  await end.fill('2025-01-07')
  await end.press('Enter')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  const stats = page.locator('.capacity-stats .pw-stat')
  assert.equal(await stats.filter({ hasText: '实际工时' }).locator('strong').innerText(), '2 h')
  assert.equal(await stats.filter({ hasText: '团队饱和度' }).locator('strong').innerText(), '2%')
  const history = page.locator('.capacity-panel tr').filter({ hasText: '仅计历史工时' })
  await history.getByText('1.25 h / 0 h', { exact: true }).waitFor()
})
