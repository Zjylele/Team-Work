// Run against Vite dev or preview. All API requests are intercepted.
const assert = require('node:assert/strict')
const { before, after, test } = require('node:test')
const { chromium } = require('playwright-core')

const baseURL = process.env.TEAMWORK_TEST_URL || 'http://localhost:5173'
const endpoint = '/api/agent/settings'
let browser
before(async () => {
  browser = await chromium.launch({
    channel: process.env.PLAYWRIGHT_CHANNEL || undefined,
    executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined,
  })
})
after(async () => { await browser?.close() })

async function openSettings(t, width, admin = true) {
  const context = await browser.newContext({ baseURL, serviceWorkers: 'block', viewport: { width, height: 800 } })
  t.after(() => context.close())
  const writes = []
  const account = { id: 1, username: 'tester', displayName: '李然' }
  const model = 'example-' + 'model'.repeat(20)
  const settings = {
    admin, enabled: true, available: true, encryptionReady: true, draftApproved: true, draftExternal: false,
    bindings: admin ? { DEFAULT: { providerId: 7, model } } : {},
    providers: admin ? [{ id: 7, protocol: 'OPENAI', name: '测试供应商', model, enabled: true,
      timeoutSeconds: 20, hasKey: true, baseUrl: 'https://example.invalid/v1' }] : [],
    calls: Array.from({ length: 16 }, (_, i) => ({
      scene: 'COMMAND', model, createdAt: '2026-12-10T08:00:00Z', latencyMs: 1000, success: !!i,
    })),
  }
  const responses = {
    '/api/auth/me': account,
    '/api/auth/csrf': { token: 'mock-token', headerName: 'X-CSRF-TOKEN' },
    '/api/team': { id: 1, name: '协作团队', role: admin ? 'CREATOR' : 'MEMBER' },
    '/api/agent/drafts/policy': { draftDays: 7, receiptDays: 90 },
    [endpoint]: settings,
  }
  await context.route('**/*', route => {
    const request = route.request()
    const { origin, pathname } = new URL(request.url())
    if (origin !== new URL(baseURL).origin) return route.abort()
    if (!pathname.startsWith('/api/')) return route.continue()
    if (request.method() === 'GET') return route.fulfill({ json: responses[pathname] ?? [] })
    writes.push({ path: pathname, method: request.method(), body: request.postDataJSON() })
    if (pathname === endpoint && request.method() === 'PUT') Object.assign(settings, writes.at(-1).body)
    return route.fulfill({ status: 204 })
  })
  const page = await context.newPage()
  page.setDefaultTimeout(5000)
  await page.goto('/settings/agent')
  await page.getByRole('table', { name: '模型调用记录' }).waitFor()
  return { page, writes }
}

for (const width of [390, 1131, 1440]) {
  test('模型设置可见、无横向溢出，保存仍校验场景绑定 · ' + width, async t => {
    const { page, writes } = await openSettings(t, width)
    const save = page.getByRole('button', { name: '保存团队设置' })
    assert.equal(await save.count(), 1)
    const provider = await page.getByRole('heading', { name: '模型供应商' }).boundingBox()
    const privacy = await page.getByRole('heading', { name: '数据外发' }).boundingBox()
    const button = await save.boundingBox()
    assert.equal(privacy.x > provider.x + 200, width > 390)
    assert.equal(button.y > privacy.y, width === 390)
    assert.equal(await page.getByRole('columnheader').count(), 5)
    assert.equal(await page.getByRole('row').count(), 17)
    const colors = await page.getByRole('table').locator('tbody .badge').evaluateAll(tags =>
      tags.map(tag => getComputedStyle(tag).color))
    assert.notEqual(colors[0], colors[1], '成功和失败应显示不同的状态颜色')
    assert.ok(await page.getByRole('region', { name: '模型调用记录' }).evaluate(el =>
      el.scrollHeight > el.clientHeight && el.scrollWidth <= el.clientWidth))
    assert.ok(await page.locator('.settings-page').evaluate(el => el.scrollWidth <= el.clientWidth))
    if (width === 390) {
      assert.ok(await page.locator('.settings-page').evaluate(el => el.clientWidth >= 280), '窄屏应为内容保留足够宽度，而不是仅隐藏溢出')
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), '窄屏页面不应横向滚动')
    }
    const input = page.getByRole('textbox', { name: '默认模型 ID' })
    await input.fill('')
    await save.click()
    assert.ok(await input.evaluate(el => el.validity.valueMissing))
    await input.fill('edited-model')
    await page.getByRole('button', { name: '编辑', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: '编辑供应商' })
    await dialog.waitFor()
    assert.equal(await dialog.getByLabel('API 密钥').inputValue(), '')
    assert.ok(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth))
    await dialog.getByRole('button', { name: '取消' }).click()
    await dialog.waitFor({ state: 'hidden' })
    assert.deepEqual(writes, [])
    await save.click()
    await page.getByText('已保存团队设置。').filter({ visible: true }).waitFor()
    assert.deepEqual(writes, [{ path: endpoint, method: 'PUT', body: {
      enabled: true, draftApproved: true, draftExternal: false,
      bindings: { DEFAULT: { providerId: 7, model: 'edited-model' } },
    } }])
  })
}

test('供应商弹窗只保存供应商，保留尚未提交的场景修改', async t => {
  const { page, writes } = await openSettings(t, 1131)
  const input = page.getByRole('textbox', { name: '默认模型 ID' })
  await input.fill('unsaved-team-model')
  await page.getByRole('button', { name: '编辑', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '编辑供应商' })
  await dialog.getByLabel('默认模型', { exact: true }).fill('provider-model')
  await dialog.getByRole('button', { name: '保存供应商' }).click()
  await dialog.waitFor({ state: 'hidden' })
  await page.getByText('已保存供应商。').filter({ visible: true }).waitFor()
  assert.equal(writes.length, 1)
  assert.equal(writes[0].path, endpoint + '/providers')
  assert.equal(writes[0].method, 'POST')
  assert.equal(writes[0].body.model, 'provider-model')
  assert.equal(await input.inputValue(), 'unsaved-team-model')
})

test('普通成员只看个人记录，无团队设置操作', async t => {
  const { page, writes } = await openSettings(t, 390, false)
  await page.getByRole('heading', { name: /我的模型调用记录/ }).waitFor()
  assert.equal(await page.getByRole('button', { name: /保存团队设置|添加供应商/ }).count(), 0)
  assert.equal(await page.getByRole('switch', { name: '启用团队智能体' }).count(), 0)
  assert.ok(await page.getByRole('region', { name: '模型调用记录' }).evaluate(el => el.scrollWidth <= el.clientWidth))
  assert.ok(await page.locator('.settings-page').evaluate(el => el.clientWidth >= 280))
  assert.deepEqual(writes, [])
})
