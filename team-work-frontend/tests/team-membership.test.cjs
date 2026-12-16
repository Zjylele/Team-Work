// Run against both Vite modes, e.g. TEAMWORK_TEST_URL=http://127.0.0.1:5173 node --test tests/team-membership.test.cjs
// Requires playwright-core. All requests to /api are synthetic; no real credentials are used.
const assert = require('node:assert/strict')
const { before, after, test } = require('node:test')
const { chromium } = require('playwright-core')

const baseURL = process.env.TEAMWORK_TEST_URL || 'http://127.0.0.1:5173'
let browser
before(async () => {
  browser = await chromium.launch({
    channel: process.env.PLAYWRIGHT_CHANNEL || undefined,
    executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined,
  })
})
after(async () => { await browser?.close() })

async function open(t, role, { solo = false, width = 1160 } = {}) {
  const context = await browser.newContext({ baseURL, serviceWorkers: 'block', viewport: { width, height: 840 } })
  t.after(() => context.close())
  const me = { id: 5, displayName: '林夏', username: 'linxia' }
  let signedIn = role !== 'NEW'
  let team = signedIn ? { id: 12, name: '海风小组', role, inviteCode: role === 'CREATOR' ? 'AA234' : null } : null
  const writes = []
  const errors = []
  const state = {
    blockLeave: false, blockTransfer: false, solo,
    promote() { team = { ...team, role: 'CREATOR', inviteCode: 'AC246' } },
    switchTeam() { team = { id: 30, name: '晴川小组', role: 'MEMBER', inviteCode: null } },
  }
  await context.route('**/*', async route => {
    const req = route.request()
    const { origin, pathname: path } = new URL(req.url())
    if (origin !== new URL(baseURL).origin) return route.abort()
    if (!path.startsWith('/api/')) return route.continue()
    const failure = (status, message) => route.fulfill({ status, json: { message } })
    if (req.method() === 'POST') {
      if (req.headers()['x-csrf-token'] !== 'mock-csrf') return failure(403, '缺少 CSRF')
      if (['/api/team/invite', '/api/team/leave', '/api/team/transfer'].includes(path)
          && req.headers()['x-team-id'] !== String(team?.id)) return failure(409, '当前团队已变化，请刷新后重试')
      const body = req.postDataJSON()
      writes.push([path, body])
      if (path === '/api/auth/register') { signedIn = true; return route.fulfill({ json: me }) }
      if (path === '/api/team') team = { id: 16, name: body.name, role: 'CREATOR', inviteCode: 'XY345' }
      if (path === '/api/team/join') state.switchTeam()
      if (path === '/api/team/invite') team = { ...team, inviteCode: 'AC124' }
      if (path === '/api/team/transfer') {
        if (state.blockTransfer) return failure(409, '请先将接任者加入私有项目')
        team = { ...team, role: 'MEMBER', inviteCode: null }
      }
      if (path === '/api/team/leave') {
        if (state.blockLeave) return failure(409, '请先交接未完成的任务')
        team = null
        return route.fulfill({ status: 204 })
      }
      return route.fulfill({ json: team })
    }
    if (path === '/api/auth/me' && !signedIn) return failure(401, '尚未登录')
    if (path === '/api/team' && !team) return failure(404, '尚未加入团队')
    const responses = {
      '/api/auth/csrf': { token: 'mock-csrf', headerName: 'X-CSRF-TOKEN' },
      '/api/auth/me': me,
      '/api/team': team,
      '/api/team/members': [
        { ...me, role: team?.role },
        ...state.solo ? [] : [{ id: 7, displayName: team?.id === 30 ? '新同事' : '陈星', role: team?.role === 'CREATOR' ? 'MEMBER' : 'CREATOR' }],
      ],
      '/api/workbench': { openTasks: [], inProgressProjectCount: 0, recentNotifications: [] },
    }
    return route.fulfill({ json: responses[path] ?? [] })
  })
  const page = await context.newPage()
  page.on('pageerror', error => errors.push(error.message))
  t.after(() => assert.deepEqual(errors, []))
  page.setDefaultTimeout(6000)
  await page.goto(signedIn ? '/settings' : '/register')
  return { context, page, state, writes }
}

const button = (where, name) => where.getByRole('button', { name, exact: true })
const panel = page => page.getByRole('region', { name: '团队与成员身份' })
const confirmation = page => page.getByRole('dialog')

test('新账号先选择团队，不能提交空白名称或无效邀请码', async t => {
  const { page, writes } = await open(t, 'NEW', { width: 390 })
  await page.locator('#register-username').fill('linxia')
  await page.locator('#register-display-name').fill('林夏')
  await page.locator('#register-password').fill('synthetic-123')
  await button(page, '注册并登录').click()
  await page.waitForURL('**/join')
  await page.getByText(/同时只能加入一个团队/).waitFor()
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  const name = page.getByRole('textbox', { name: '团队名称' })
  await name.fill('   ')
  await button(page, '创建团队').click()
  await page.getByText('请填写团队名称').waitFor()
  await page.getByRole('textbox', { name: '邀请码' }).fill('?!')
  await button(page, '加入团队').click()
  await page.getByText('请输入 5 位字母或数字邀请码').waitFor()
  assert.equal(writes.length, 1)
  await name.fill('  新团队  ')
  await button(page, '创建团队').click()
  await page.waitForURL(baseURL + '/')
  assert.deepEqual(writes.at(-1), ['/api/team', { name: '新团队' }])
  await page.goto('/join')
  await page.waitForURL(baseURL + '/')
})

test('唯一队长不能直接退队，可以在邀请新成员后刷新候选人', async t => {
  const { page, state, writes } = await open(t, 'CREATOR', { solo: true })
  await panel(page).getByText(/请先邀请/).waitFor()
  assert.equal(await button(panel(page), '退出团队').count(), 0)
  assert.equal(await button(panel(page), '转让队长').count(), 0)
  await button(panel(page), '重新生成').click()
  await panel(page).getByText('AC124').waitFor()
  state.solo = false
  await button(panel(page), '刷新团队信息').click()
  await panel(page).getByRole('combobox', { name: '新队长' }).waitFor()
  assert.equal(await button(panel(page), '转让队长').isDisabled(), true)
  assert.deepEqual(writes, [['/api/team/invite', null]])
})

test('接任的成员可以刷新身份，看到新邀请码和转让管理权的入口', async t => {
  const { page, state, writes } = await open(t, 'MEMBER')
  const scope = panel(page)
  await button(scope, '退出团队').waitFor()
  state.promote()
  await button(scope, '刷新团队信息').click()
  await scope.getByText('AC246').waitFor()
  await button(scope, '转让队长').waitFor()
  assert.equal(await button(scope, '退出团队').count(), 0)
  assert.deepEqual(writes, [])
})

test('另一设备换队时，旧页面的退队确认不会让账号退出新团队', async t => {
  const { page, state, writes } = await open(t, 'MEMBER')
  const scope = panel(page)
  await button(scope, '退出团队').click()
  await confirmation(page).getByText(/海风小组/).waitFor()
  state.switchTeam()
  await button(confirmation(page), '确认退出').click()
  await scope.getByRole('alert').filter({ hasText: '当前团队已变化，请刷新后重试' }).waitFor()
  await button(scope, '刷新团队信息').click()
  await scope.getByText('晴川小组').waitFor()
  assert.deepEqual(writes, [])
})

test('队长明确确认转让，交接受阻时保留管理权，成功后仍是成员', async t => {
  const { page, state, writes } = await open(t, 'CREATOR')
  const scope = panel(page)
  await scope.getByRole('combobox', { name: '新队长' }).selectOption('7')
  await button(scope, '转让队长').click()
  await confirmation(page).getByText(/陈星.*项目/).waitFor()
  await button(confirmation(page), '取消').click()
  assert.deepEqual(writes, [])
  state.blockTransfer = true
  await button(scope, '转让队长').click()
  await button(confirmation(page), '确认转让').click()
  await scope.getByRole('alert').filter({ hasText: '请先将接任者加入私有项目' }).waitFor()
  await scope.getByText('AA234').waitFor()
  state.blockTransfer = false
  await button(scope, '转让队长').click()
  await button(confirmation(page), '确认转让').click()
  await button(scope, '退出团队').waitFor()
  assert.equal(await scope.getByText('AA234').count(), 0)
  assert.deepEqual(writes, Array(2).fill(['/api/team/transfer', { accountId: 7 }]))
  assert.equal(new URL(page.url()).pathname, '/settings')
})

test('普通成员取消或交接受阻不退出；成功后所有标签页切换，换队时不带入旧成员、草案或聊天', async t => {
  const { page, state, writes, context } = await open(t, 'MEMBER')
  const scope = panel(page)
  await scope.waitFor()
  const sibling = await context.newPage()
  sibling.setDefaultTimeout(6000)
  await sibling.goto('/directory')
  await sibling.getByText('陈星', { exact: true }).first().waitFor()
  await page.evaluate(() => {
    localStorage.setItem('team-work:layout', 'topnav')
    sessionStorage.setItem('team-work:agent:5:12:projects', 'old')
    sessionStorage.setItem('team-work:agent-draft-preview:5:12', 'draft')
    sessionStorage.setItem('team-work:agent:5:123:projects', 'unrelated')
  })
  await button(scope, '退出团队').click()
  await button(confirmation(page), '取消').click()
  assert.deepEqual(writes, [])
  state.blockLeave = true
  await button(scope, '退出团队').click()
  await button(confirmation(page), '确认退出').click()
  await scope.getByRole('alert').filter({ hasText: '请先交接未完成的任务' }).waitFor()
  state.blockLeave = false
  await button(scope, '退出团队').click()
  await button(confirmation(page), '确认退出').click()
  await page.waitForURL('**/join')
  await sibling.waitForURL('**/join')
  await sibling.getByRole('textbox', { name: '邀请码' }).waitFor()
  assert.deepEqual(await page.evaluate(() => [
    localStorage.getItem('team-work:layout'),
    sessionStorage.getItem('team-work:agent:5:12:projects'),
    sessionStorage.getItem('team-work:agent-draft-preview:5:12'),
    sessionStorage.getItem('team-work:agent:5:123:projects'),
  ]), ['topnav', null, null, 'unrelated'])
  await page.getByRole('textbox', { name: '邀请码' }).fill('bb345')
  await button(page, '加入团队').click()
  await page.waitForURL(baseURL + '/')
  assert.deepEqual(writes, [
    ['/api/team/leave', null], ['/api/team/leave', null], ['/api/team/join', { code: 'BB345' }],
  ])
  await sibling.waitForURL(baseURL + '/')
  await button(page, '通讯录').click()
  await page.getByText('新同事', { exact: true }).first().waitFor()
  assert.equal(await page.getByText('陈星', { exact: true }).count(), 0)
})
