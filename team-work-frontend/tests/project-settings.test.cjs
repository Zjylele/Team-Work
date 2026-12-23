// Run against the v2 frontend backed by an isolated local test database.
// Install playwright-core, then run node --test tests/project-settings.test.cjs.
// Set TEAMWORK_TEST_USER and TEAMWORK_TEST_PASSWORD to an owner of the isolated test team. Each test creates a new project.
const { before, after, test } = require('node:test')
const assert = require('node:assert/strict')
const { randomUUID } = require('node:crypto')
const { chromium } = require('playwright-core')

const baseURL = process.env.TEAMWORK_TEST_URL || 'http://127.0.0.1:5187'
let browser

before(async () => {
  browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL || undefined })
})
after(async () => { await browser?.close() })

async function setupProject(t) {
  const context = await browser.newContext({ baseURL })
  t.after(() => context.close())
  const page = await context.newPage()
  page.setDefaultTimeout(8000)

  async function post(path, data) {
    const csrf = await context.request.get('/api/auth/csrf')
    assert.equal(csrf.status(), 200)
    const { token, headerName } = await csrf.json()
    const response = await context.request.post(path, { data, headers: { [headerName]: token } })
    assert.ok(response.ok(), path + ' returned ' + response.status())
    return response.json()
  }

  const username = process.env.TEAMWORK_TEST_USER
  const password = process.env.TEAMWORK_TEST_PASSWORD
  assert.ok(username && password, '请提供隔离验收团队创建者的登录信息')
  const account = await post('/api/auth/login', { username, password })
  const name = '设置测试项目' + randomUUID().slice(0, 8)
  const project = await post('/api/projects', { name })
  await page.goto('/projects/' + project.id)
  await page.getByRole('heading', { name, exact: true }).waitFor()
  return { page, project, account, post }
}

async function openSettings(page) {
  await page.getByRole('button', { name: /项目设置/ }).click()
  return page.getByRole('dialog', { name: '项目设置' })
}

test('adding a stage keeps the list view and its current filter', async t => {
  const { page } = await setupProject(t)
  const list = page.getByRole('button', { name: '列表', exact: true })
  await list.click()
  const search = page.getByRole('textbox', { name: '搜索任务' })
  await search.fill('保留筛选')
  const settings = await openSettings(page)
  await settings.getByRole('button', { name: '添加阶段' }).click()
  const add = page.getByRole('dialog', { name: '添加阶段' })
  await add.getByPlaceholder('阶段名称').fill('联调阶段')
  await add.getByRole('button', { name: '添加', exact: true }).click()
  await page.waitForFunction(() => Array.from(document.querySelectorAll('.stage-row input')).some(input => input.value === '联调阶段'))
  await page.keyboard.press('Escape')
  await settings.waitFor({ state: 'hidden' })
  assert.equal(await list.getAttribute('aria-pressed'), 'true')
  assert.equal(await search.inputValue(), '保留筛选')
})

test('single-select options can be entered, validated, saved, selected and restored', async t => {
  const { page, project, account, post } = await setupProject(t)
  const stage = await post('/api/projects/' + project.id + '/stages', { name: '联调' })
  const task = await post('/api/projects/' + project.id + '/tasks', {
    title: '字段回归', stageId: stage.id, assigneeId: account.id,
  })
  const settings = await openSettings(page)
  await settings.getByRole('tab', { name: '自定义字段' }).click()
  const panel = settings.getByRole('region', { name: '项目自定义字段' })
  await panel.locator('.el-select').click()
  await page.getByRole('option', { name: '单选', exact: true }).click()
  await panel.getByRole('button', { name: '添加字段' }).click()
  const dialog = page.getByRole('dialog', { name: '添加项目字段' })
  await dialog.getByRole('textbox', { name: '字段名称' }).fill('交付状态')
  const options = dialog.getByRole('textbox', { name: '选项' })
  const save = dialog.getByRole('button', { name: '保存', exact: true })
  await options.fill('研发中\n研发中')
  await save.click()
  await dialog.getByText('选项不可重复').waitFor()
  await options.fill('研发中\n  待验收  ')
  const fieldResponse = page.waitForResponse(r => r.url().endsWith('/fields') && r.request().method() === 'POST')
  await save.click()
  const response = await fieldResponse
  assert.equal(response.status(), 200)
  assert.deepEqual((await response.json()).options.map(o => o.label), ['研发中', '待验收'])

  await page.goto('/tasks/' + task.id)
  const formItem = page.locator('.el-form-item').filter({ hasText: '交付状态' })
  await formItem.locator('.el-select').click()
  await page.getByRole('option', { name: '待验收', exact: true }).click()
  const update = page.waitForResponse(r => r.url().endsWith('/fields') && r.request().method() === 'PUT')
  await page.getByRole('button', { name: '保存字段' }).click()
  assert.equal((await update).status(), 200)
  await page.reload()
  await formItem.getByText('待验收', { exact: true }).waitFor()
})

test('#51 status-board task creation remains atomic if approval turns on before the write', async t => {
  const { page, project, account, post } = await setupProject(t)
  const path = '/api/projects/' + project.id
  const tasksPath = path + '/tasks'
  const stage = await post(path + '/stages', { name: '状态回归阶段' })
  const context = page.context()
  const requests = []
  page.on('request', request => {
    const url = new URL(request.url()).pathname
    if (request.method() !== 'GET' && (url === tasksPath || url.endsWith('/status'))) {
      requests.push([request.method(), url, request.postDataJSON()])
    }
  })
  const tasks = async () => {
    const response = await context.request.get(tasksPath)
    assert.equal(response.status(), 200)
    return response.json()
  }
  const openDialog = async (label, title) => {
    await page.goto('/projects/' + project.id)
    await page.getByRole('button', { name: '状态看板', exact: true }).click()
    await page.getByRole('button', { name: '在' + label + '新建任务' }).click()
    const dialog = page.getByRole('dialog', { name: '新建任务' })
    await dialog.getByRole('textbox', { name: '标题' }).fill(title)
    return dialog
  }
  for (const [label, status] of [['进行中', 'DOING'], ['已完成', 'DONE']]) {
    const dialog = await openDialog(label, '真实创建' + status)
    const result = page.waitForResponse(r => new URL(r.url()).pathname === tasksPath && r.request().method() === 'POST')
    await dialog.getByRole('button', { name: '创建任务' }).click()
    const response = await result
    assert.equal(response.status(), 200)
    const created = await response.json()
    assert.equal(created.status, status)
    assert.equal(created.stageId, stage.id)
    await page.waitForURL('**/tasks/' + created.id)
    assert.equal((await tasks()).find(task => task.id === created.id).status, status)
  }
  const before = await tasks()
  const dialog = await openDialog('已完成', '拒绝时不应遗留任务')
  // Send a REAL workflow update just before forwarding the REAL POST. No mocked responses.
  let changed = false
  await page.route('**' + tasksPath, async route => {
    if (route.request().method() !== 'POST') return route.continue()
    const csrf = await context.request.get('/api/auth/csrf')
    const { token, headerName } = await csrf.json()
    const updated = await context.request.put(path + '/workflow', {
      headers: { [headerName]: token },
      data: { approverId: account.id, assignmentReminder: true, statusReminder: true, dueReminder: false },
    })
    changed = updated.ok()
    await route.continue()
  })
  const rejected = page.waitForResponse(r => new URL(r.url()).pathname === tasksPath && r.request().method() === 'POST')
  await dialog.getByRole('button', { name: '创建任务' }).click()
  assert.equal((await rejected).status(), 409)
  assert.equal(changed, true)
  await page.getByText('请通过审批完成或退回任务', { exact: true }).waitFor()
  assert.equal(await dialog.getByRole('textbox', { name: '标题' }).inputValue(), '拒绝时不应遗留任务')
  assert.equal(new URL(page.url()).pathname, '/projects/' + project.id)
  assert.deepEqual((await tasks()).map(task => [task.id, task.status]), before.map(task => [task.id, task.status]))
  assert.deepEqual(requests.map(([method, url, body]) => [method, url, body.initialStatus]), [
    ['POST', tasksPath, 'DOING'], ['POST', tasksPath, 'DONE'], ['POST', tasksPath, 'DONE'],
  ])
})
