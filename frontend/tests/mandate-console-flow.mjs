import assert from 'node:assert/strict'
import http from 'node:http'
import { readFile, mkdir, writeFile } from 'node:fs/promises'
import { extname, join, resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const pwSpec = process.env.PLAYWRIGHT_MODULE || 'playwright'
const pwImport = pwSpec.includes('\\') || pwSpec.includes('/') ? pathToFileURL(resolve(pwSpec)).href : pwSpec
const { chromium } = await import(pwImport)

const distDir = resolve(process.env.LIFE_DIST || 'dist')
const outputDir = resolve(process.env.LIFE_EVIDENCE || 'test-output/mandate-console')
await mkdir(outputDir, { recursive: true })

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.json': 'application/json; charset=utf-8',
}

// Stateful local contract server matching TradeMandateApi / TradeMandates wire format exactly:
// - GET /v2/account/purchase-mandates returns JSON ARRAY (List<MandateView>)
// - GET /v2/account/purchase-mandates/{id} returns MandateView or 404 MANDATE_NOT_FOUND
// - POST /v2/account/purchase-mandates/{id}/confirm returns MandateView (ACTIVE / EXPIRED / REVOKED / ...)
// - POST /v2/account/purchase-mandates/{id}/revoke returns MandateView (REVOKED / EXECUTING+cancelRequested / CONSUMED / ...)
function createHarness() {
  const state = {
    localLife: false,
    malformedList: false,
    listMode: 'normal', // 'normal' | 'empty'
    delays: new Map(), // "METHOD /path" -> ms
    postLog: [],
    mandates: new Map(),
    user: { id: '1001', username: 'alice_m2', displayName: 'Alice' },
    csrfToken: 'csrf-token-m2-test',
  }

  function seedMandate(m) {
    state.mandates.set(m.id, { ...m })
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1')
    const pathname = url.pathname

    const sendJson = (status, body) => {
      res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' })
      res.end(JSON.stringify(body))
    }

    if (pathname.startsWith('/v2/')) {
      const apiPath = pathname.slice(3)
      const delayKey = `${req.method} ${apiPath}`
      const delayMs = state.delays.get(delayKey) || 0
      if (delayMs > 0) {
        await new Promise(r => setTimeout(r, delayMs))
      }

      if (req.method === 'GET' && apiPath === '/capabilities') {
        return sendJson(200, { localLife: state.localLife })
      }
      if (req.method === 'GET' && apiPath === '/auth/me') {
        return sendJson(200, { user: state.user, csrfToken: state.csrfToken })
      }
      if (req.method === 'GET' && apiPath === '/account/profile') {
        return sendJson(200, { displayName: state.user.displayName })
      }
      if (req.method === 'GET' && apiPath === '/account/favorites') {
        return sendJson(200, { items: [] })
      }
      if (req.method === 'GET' && apiPath.startsWith('/catalog/shops')) {
        return sendJson(200, { items: [], total: 0, categories: [], areas: [] })
      }
      if (req.method === 'GET' && apiPath.startsWith('/local/')) {
        return sendJson(200, { items: [], total: 0, categories: [], areas: [], tags: [], feed: [], posts: [] })
      }

      // GET /v2/account/purchase-mandates -> JSON ARRAY (exact TradeMandates.list contract)
      if (req.method === 'GET' && apiPath === '/account/purchase-mandates') {
        if (state.malformedList) {
          return sendJson(200, { unexpected: 'not-an-array' })
        }
        if (state.listMode === 'empty') {
          return sendJson(200, [])
        }
        return sendJson(200, Array.from(state.mandates.values()))
      }

      // GET /v2/account/purchase-mandates/{id}
      const getMatch = apiPath.match(/^\/account\/purchase-mandates\/([^/]+)$/)
      if (req.method === 'GET' && getMatch) {
        const m = state.mandates.get(getMatch[1])
        if (!m) return sendJson(404, { error: 'MANDATE_NOT_FOUND' })
        return sendJson(200, m)
      }

      // POST /v2/account/purchase-mandates/{id}/confirm|revoke
      const actionMatch = apiPath.match(/^\/account\/purchase-mandates\/([^/]+)\/(confirm|revoke)$/)
      if (req.method === 'POST' && actionMatch) {
        const [, id, action] = actionMatch
        assert.equal(req.headers['x-csrf-token'], state.csrfToken, 'CSRF token must be sent')
        state.postLog.push({ id, action, at: Date.now() })
        const m = state.mandates.get(id)
        if (!m) return sendJson(404, { error: 'MANDATE_NOT_FOUND' })

        if (action === 'confirm') {
          if (m._expireOnConfirm) {
            m.state = 'EXPIRED'
            m.waitlistState = null
            m.version += 1
          } else if (m.state === 'PENDING_CONFIRM') {
            m.state = 'ACTIVE'
            m.waitlistState = 'WAITING'
            m.version += 1
          }
          return sendJson(200, m)
        }
        if (action === 'revoke') {
          if (m.state === 'PENDING_CONFIRM' || m.state === 'ACTIVE') {
            m.state = 'REVOKED'
            m.waitlistState = m.waitlistState ? 'CANCELLED' : null
            m.version += 1
          } else if (m.state === 'EXECUTING') {
            m.cancelRequested = true
            m.version += 1
          }
          return sendJson(200, m)
        }
      }

      return sendJson(404, { error: 'NOT_FOUND' })
    }

    // Serve built frontend/dist static assets (SPA fallback to index.html)
    const rel = pathname === '/' ? '/index.html' : pathname
    const filePath = join(distDir, rel)
    try {
      const buf = await readFile(filePath)
      res.writeHead(200, { 'Content-Type': MIME[extname(filePath)] || 'application/octet-stream' })
      res.end(buf)
    } catch {
      const html = await readFile(join(distDir, 'index.html'))
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
      res.end(html)
    }
  })

  return { server, state, seedMandate }
}

const { server, state, seedMandate } = createHarness()
await new Promise(r => server.listen(0, '127.0.0.1', r))
const { port } = server.address()
const origin = `http://127.0.0.1:${port}`

const idA = '11111111-1111-4111-8111-111111111111'
const idB = '22222222-2222-4222-8222-222222222222'
const idExpired = '33333333-3333-4333-8333-333333333333'
const idConsumed = '44444444-4444-4444-8444-444444444444'
const idExecuting = '55555555-5555-4555-8555-555555555555'
const idForeign = '99999999-9999-4999-8999-999999999999'

const baseExpiry = '2026-12-30T12:00:00Z'

function resetMandates() {
  state.mandates.clear()
  state.delays.clear()
  state.postLog.length = 0
  state.malformedList = false
  state.listMode = 'normal'
  seedMandate({
    id: idA, activityId: 5001, activityTitle: '上海音乐节 · 普通票',
    quantity: 1, currency: 'CNY', maxAmountCents: 50000, currentPriceCents: 39900,
    expiresAt: baseExpiry, state: 'PENDING_CONFIRM', version: 0,
    cancelRequested: false, waitlistState: null, orderState: null, paymentState: null, refundState: null, notice: null,
  })
  seedMandate({
    id: idB, activityId: 5002, activityTitle: '校园交响音乐会 · 早鸟票',
    quantity: 1, currency: 'CNY', maxAmountCents: 30000, currentPriceCents: 29900,
    expiresAt: baseExpiry, state: 'PENDING_CONFIRM', version: 0,
    cancelRequested: false, waitlistState: null, orderState: null, paymentState: null, refundState: null, notice: null,
  })
}

const browser = await chromium.launch({ headless: true, channel: process.env.LIFE_BROWSER_CHANNEL || 'chrome' })
const checks = []
const pageErrors = []

try {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 1000 } })
  const page = await ctx.newPage()
  page.on('pageerror', e => pageErrors.push(e.message))

  // =========================================================================
  // R1: List renders JSON array, auto-selects first, switch, refresh, empty, malformed error
  // =========================================================================
  resetMandates()
  await page.goto(`${origin}/#/mandates`)
  await page.locator('[data-testid="mandate-list"] [data-mandate-row]').first().waitFor()
  assert.equal(await page.locator('[data-testid="mandate-list"] [data-mandate-row]').count(), 2, 'R1: must render 2 mandate rows from JSON array')
  await page.locator(`[data-mandate-id="${idA}"]`).waitFor()
  checks.push('R1.1: no-ID /#/mandates renders 2 items and auto-selects first')

  // Switch to B
  await page.locator(`[data-mandate-row="${idB}"]`).click()
  await page.locator(`[data-mandate-id="${idB}"]`).waitFor()
  assert(page.url().includes(`#/mandates/${idB}`), 'R1: URL hash updated to selected B')
  checks.push('R1.2: switching to second mandate updates detail and hash')

  // Refresh button keeps B loaded
  await page.getByRole('button', { name: '刷新状态' }).click()
  await page.locator(`[data-mandate-id="${idB}"]`).waitFor()
  checks.push('R1.3: refresh preserves selected mandate')

  // Empty list
  state.listMode = 'empty'
  await page.goto(`${origin}/#/mandates`)
  await page.reload()
  await page.getByText('暂无委托候补记录').waitFor()
  checks.push('R1.4: empty array renders empty state')

  // Malformed response (non-array) must show explicit error, not silent empty state
  state.listMode = 'normal'
  state.malformedList = true
  await page.reload()
  await page.getByText('委托列表返回格式异常').waitFor()
  assert.equal(await page.getByText('暂无委托候补记录').count(), 0, 'R1: malformed list must not render silent empty state')
  checks.push('R1.5: malformed non-array list shows explicit error')

  // =========================================================================
  // R2: Action feedback must strictly match backend returned state
  // =========================================================================
  resetMandates()

  // R2.1 Normal confirm -> ACTIVE + WAITING -> enrolled message
  await page.goto(`${origin}/#/mandates/${idA}`)
  await page.locator(`[data-mandate-id="${idA}"]`).waitFor()
  await page.getByRole('button', { name: '本人确认并加入候补' }).click()
  await page.getByText('已由本人确认并加入候补队列').waitFor()
  assert.equal(state.mandates.get(idA).state, 'ACTIVE')
  checks.push('R2.1: normal confirm shows enrolled feedback matching ACTIVE+WAITING')

  // R2.2 Expired before confirm -> server returns EXPIRED -> must NOT say enrolled!
  seedMandate({
    id: idExpired, activityId: 5003, activityTitle: '临期演出',
    quantity: 1, currency: 'CNY', maxAmountCents: 40000, currentPriceCents: 39900,
    expiresAt: baseExpiry, state: 'PENDING_CONFIRM', version: 0, _expireOnConfirm: true,
    cancelRequested: false, waitlistState: null, orderState: null, paymentState: null, refundState: null, notice: null,
  })
  await page.goto(`${origin}/#/mandates/${idExpired}`)
  await page.locator(`[data-mandate-id="${idExpired}"]`).waitFor()
  await page.getByRole('button', { name: '本人确认并加入候补' }).click()
  await page.getByText('该委托已过期，未加入候补队列').waitFor()
  assert.equal(await page.getByText('已由本人确认并加入候补队列').count(), 0, 'R2.2: must not falsely claim enrolled when EXPIRED')
  assert.equal(state.mandates.get(idExpired).state, 'EXPIRED')
  checks.push('R2.2: expired confirm shows EXPIRED message, never false-enrolled')

  // R2.3 Cross-tab revoke then confirm -> Tab 2 revokes B, Tab 1 clicks confirm on stale B -> returns REVOKED
  const page2 = await ctx.newPage()
  await page.goto(`${origin}/#/mandates/${idB}`)
  await page.locator(`[data-mandate-id="${idB}"]`).waitFor()
  await page2.goto(`${origin}/#/mandates/${idB}?action=revoke`)
  await page2.locator(`[data-mandate-id="${idB}"]`).waitFor()
  await page2.getByRole('button', { name: '本人确认撤销' }).click()
  await page2.getByText('授权已由本人撤销').waitFor()
  assert.equal(state.mandates.get(idB).state, 'REVOKED')

  // Now Tab 1 (which still had confirm button visible) clicks confirm -> server returns REVOKED
  await page.getByRole('button', { name: '本人确认并加入候补' }).click()
  await page.getByText('该委托已撤销，未加入候补队列').waitFor()
  assert.equal(await page.getByText('已由本人确认并加入候补队列').count(), 0, 'R2.3: must not claim enrolled when REVOKED')
  await page2.close()
  checks.push('R2.3: cross-tab revoke then confirm shows REVOKED message matching backend')

  // R2.4 Consumed mandate cannot be falsely described as revoke-registered
  seedMandate({
    id: idConsumed, activityId: 5004, activityTitle: '已成交演出',
    quantity: 1, currency: 'CNY', maxAmountCents: 40000, currentPriceCents: 39900,
    expiresAt: baseExpiry, state: 'ACTIVE', version: 1,
    cancelRequested: false, waitlistState: 'WAITING', orderState: null, paymentState: null, refundState: null, notice: null,
  })
  await page.goto(`${origin}/#/mandates/${idConsumed}`)
  await page.locator(`[data-mandate-id="${idConsumed}"]`).waitFor()
  // Simulate backend transitioning to CONSUMED before user clicks revoke
  state.mandates.get(idConsumed).state = 'CONSUMED'
  state.mandates.get(idConsumed).orderState = 'CONFIRMED'
  state.mandates.get(idConsumed).paymentState = 'CONFIRMED'
  await page.getByRole('button', { name: '本人确认撤销' }).click()
  await page.getByText('该委托已完成模拟支付并出票，无法撤销').waitFor()
  assert.equal(await page.getByText('已登记撤销请求').count(), 0, 'R2.4: must not say revoke registered when CONSUMED')
  checks.push('R2.4: revoke on CONSUMED shows cannot-revoke message matching backend')

  // R2.5 Executing mandate revoke -> cancelRequested=true -> shows verifying message
  seedMandate({
    id: idExecuting, activityId: 5005, activityTitle: '核实中演出',
    quantity: 1, currency: 'CNY', maxAmountCents: 40000, currentPriceCents: 39900,
    expiresAt: baseExpiry, state: 'EXECUTING', version: 2,
    cancelRequested: false, waitlistState: 'PROMOTING', orderState: 'PENDING_CONFIRM', paymentState: 'VERIFYING', refundState: null, notice: null,
  })
  await page.goto(`${origin}/#/mandates/${idExecuting}`)
  await page.locator(`[data-mandate-id="${idExecuting}"]`).waitFor()
  await page.getByText('支付结果核实中').waitFor()
  await page.getByRole('button', { name: '本人确认撤销' }).click()
  await page.getByText('已登记撤销请求，当前补位/扣款正在核实收敛').waitFor()
  assert.equal(state.mandates.get(idExecuting).cancelRequested, true)
  checks.push('R2.5: revoke on EXECUTING shows cancel-requested verifying message')

  // =========================================================================
  // R3: Slow GET switch hides old detail immediately; slow POST A never overwrites B
  // =========================================================================
  resetMandates()
  await page.goto(`${origin}/#/mandates/${idA}`)
  await page.reload()
  await page.locator(`[data-mandate-id="${idA}"]`).waitFor()
  await page.locator(`[data-mandate-row="${idB}"]`).waitFor()

  // Delay GET B by 700ms; clicking B must immediately remove A's detail & action buttons
  state.delays.set(`GET /account/purchase-mandates/${idB}`, 700)
  await page.locator(`[data-mandate-row="${idB}"]`).click()
  await page.getByText('正在加载委托详情').waitFor()
  assert.equal(await page.locator(`[data-mandate-id="${idA}"]`).count(), 0, 'R3.1: old detail A must disappear immediately on switch')
  assert.equal(await page.getByRole('button', { name: '本人确认并加入候补' }).count(), 0, 'R3.1: no action button while loading B')
  await page.locator(`[data-mandate-id="${idB}"]`).waitFor({ timeout: 5000 })
  checks.push('R3.1: slow GET B hides old detail A and blocks stale actions')

  // Delay POST A confirm by 700ms; click confirm on A, immediately switch to B -> B must NOT be overwritten by A's response
  state.delays.clear()
  await page.locator(`[data-mandate-row="${idA}"]`).click()
  await page.locator(`[data-mandate-id="${idA}"]`).waitFor()
  state.delays.set(`POST /account/purchase-mandates/${idA}/confirm`, 700)
  await page.getByRole('button', { name: '本人确认并加入候补' }).click()
  await page.locator(`[data-mandate-row="${idB}"]`).click()
  await page.locator(`[data-mandate-id="${idB}"]`).waitFor()
  // Wait for delayed POST A to finish
  await page.waitForTimeout(900)
  assert.equal(await page.locator(`[data-mandate-id="${idB}"]`).count(), 1, 'R3.2: B detail must remain displayed after slow POST A resolves')
  assert.equal(await page.locator(`[data-mandate-id="${idA}"]`).count(), 0, 'R3.2: stale POST A must never overwrite B')
  assert.equal(await page.getByText('已由本人确认并加入候补队列').count(), 0, 'R3.2: stale POST A feedback must be discarded on B')
  checks.push('R3.2: slow POST A discarded after switching to B; B detail and feedback intact')

  // =========================================================================
  // R4: External links work in BOTH localLife=false AND localLife=true, read-only (0 POSTs)
  // =========================================================================
  for (const mode of [false, true]) {
    resetMandates()
    state.localLife = mode
    const label = mode ? 'localLife=true' : 'localLife=false'

    // 1) Confirm link /#/mandates/{idA}
    const tabConfirm = await ctx.newPage()
    tabConfirm.on('pageerror', e => pageErrors.push(e.message))
    await tabConfirm.goto(`${origin}/#/mandates/${idA}`)
    await tabConfirm.locator(`[data-mandate-id="${idA}"]`).waitFor({ timeout: 5000 })
    assert.equal(state.postLog.length, 0, `R4 (${label}): opening confirm link must send 0 POSTs`)
    await tabConfirm.close()

    // 2) Revoke link /#/mandates/{idA}?action=revoke
    const tabRevoke = await ctx.newPage()
    tabRevoke.on('pageerror', e => pageErrors.push(e.message))
    await tabRevoke.goto(`${origin}/#/mandates/${idA}?action=revoke`)
    await tabRevoke.locator(`[data-mandate-id="${idA}"]`).waitFor({ timeout: 5000 })
    await tabRevoke.getByText('页面不会自动撤销').waitFor()
    assert.equal(state.postLog.length, 0, `R4 (${label}): opening revoke link must send 0 POSTs`)
    await tabRevoke.close()

    // 3) Foreign / non-existent ID link /#/mandates/{idForeign} -> error, 0 POSTs
    const tabForeign = await ctx.newPage()
    tabForeign.on('pageerror', e => pageErrors.push(e.message))
    await tabForeign.goto(`${origin}/#/mandates/${idForeign}`)
    await tabForeign.getByText('未找到这条委托记录或无权访问').waitFor({ timeout: 5000 })
    assert.equal(state.postLog.length, 0, `R4 (${label}): foreign link must send 0 POSTs`)
    await tabForeign.close()

    checks.push(`R4 (${label}): confirm, revoke, and foreign external links work read-only with 0 POSTs`)
  }

  // =========================================================================
  // R5: localLife=true navigation out of mandate confirm/revoke links + back/forward
  // =========================================================================
  resetMandates()
  state.localLife = true

  // R5.1 Confirm link -> click .ll-brand (Home) -> click 发现 (/discover) -> Back -> Back -> Forward
  const tabNavConfirm = await ctx.newPage()
  tabNavConfirm.on('pageerror', e => pageErrors.push(e.message))
  await tabNavConfirm.goto(`${origin}/#/mandates/${idA}`)
  await tabNavConfirm.locator(`[data-mandate-id="${idA}"]`).waitFor({ timeout: 5000 })
  await tabNavConfirm.locator('.ll-brand').click()
  await tabNavConfirm.locator('.mandate-console').waitFor({ state: 'detached', timeout: 5000 })
  assert.equal(new URL(tabNavConfirm.url()).pathname, '/', 'R5.1: clicking .ll-brand must navigate to /')
  assert.equal(new URL(tabNavConfirm.url()).hash, '', 'R5.1: hash must be cleared on Home navigation')

  await tabNavConfirm.locator('.ll-desktop-nav a[href="/discover"]').click()
  await tabNavConfirm.waitForFunction(() => location.pathname === '/discover' && location.hash === '')
  assert.equal(await tabNavConfirm.locator('.mandate-console').count(), 0, 'R5.1: /discover must not render mandate console')

  await tabNavConfirm.goBack()
  await tabNavConfirm.waitForFunction(() => location.pathname === '/' && location.hash === '')
  assert.equal(await tabNavConfirm.locator('.mandate-console').count(), 0, 'R5.1: back to / keeps Home rendered')

  await tabNavConfirm.goBack()
  await tabNavConfirm.locator(`[data-mandate-id="${idA}"]`).waitFor({ timeout: 5000 })
  assert.equal(new URL(tabNavConfirm.url()).hash, `#/mandates/${idA}`, 'R5.1: second back returns to confirm hash')

  await tabNavConfirm.goForward()
  await tabNavConfirm.locator('.mandate-console').waitFor({ state: 'detached', timeout: 5000 })
  assert.equal(new URL(tabNavConfirm.url()).pathname, '/', 'R5.1: forward returns to Home')
  assert.equal(state.postLog.length, 0, 'R5.1: navigation + back/forward must produce 0 write POSTs')
  await tabNavConfirm.close()
  checks.push('R5.1 (localLife=true): confirm link -> Home -> Discover -> Back/Forward keeps URL & view synced with 0 POSTs')

  // R5.2 Revoke link -> click .ll-brand (Home) -> Back returns to revoke entry (still read-only)
  const tabNavRevoke = await ctx.newPage()
  tabNavRevoke.on('pageerror', e => pageErrors.push(e.message))
  await tabNavRevoke.goto(`${origin}/#/mandates/${idA}?action=revoke`)
  await tabNavRevoke.locator(`[data-mandate-id="${idA}"]`).waitFor({ timeout: 5000 })
  await tabNavRevoke.getByText('页面不会自动撤销').waitFor()
  await tabNavRevoke.locator('.ll-brand').click()
  await tabNavRevoke.locator('.mandate-console').waitFor({ state: 'detached', timeout: 5000 })
  assert.equal(new URL(tabNavRevoke.url()).pathname, '/', 'R5.2: clicking .ll-brand from revoke entry navigates to /')
  await tabNavRevoke.goBack()
  await tabNavRevoke.locator(`[data-mandate-id="${idA}"]`).waitFor({ timeout: 5000 })
  await tabNavRevoke.getByText('页面不会自动撤销').waitFor()
  assert.equal(state.postLog.length, 0, 'R5.2: revoke entry navigation + back must produce 0 write POSTs')
  await tabNavRevoke.close()
  checks.push('R5.2 (localLife=true): revoke link -> Home -> Back restores read-only revoke entry with 0 POSTs')

  assert.equal(pageErrors.length, 0, `Unexpected browser pageerrors: ${pageErrors.join('; ')}`)
  await writeFile(join(outputDir, 'summary.json'), JSON.stringify({ passed: true, checks, pageErrors }, null, 2))
  console.log(`MANDATE_PLAYWRIGHT_PASSED (${checks.length} checks, 0 pageErrors)`)
  for (const c of checks) console.log(`  PASS: ${c}`)
} finally {
  await browser.close()
  server.close()
}
