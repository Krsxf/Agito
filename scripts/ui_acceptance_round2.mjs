import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'

/**
 * 第二轮页面验收：冷启动口径 → 评 5 部高分番 → 行为达标且有正相似邻居 → HYBRID 四因子面板。
 * 运行前请先跑 scripts/recommendation_acceptance.py（提供协同邻居种子用户）。
 * 依赖：playwright-core + Microsoft Edge；同 ui_acceptance.mjs。
 */
const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const requireFromWeb = createRequire(path.join(repo, 'web', 'package.json'))
const { chromium } = requireFromWeb('playwright-core')
const base = process.env.AGITO_WEB_URL || 'http://127.0.0.1:5174'
const apiBase = process.env.AGITO_API_BASE || 'http://127.0.0.1:8080/api'
const shotDir = process.env.AGITO_R2_SHOT_DIR || path.join(repo, 'docs', 'acceptance', 'round2')
fs.mkdirSync(shotDir, { recursive: true })
const shot = name => path.join(shotDir, name)
const results = []
const errors = []
const check = (name, ok, detail = '') => {
  results.push({ name, ok: Boolean(ok), detail: String(detail) })
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`)
}

const DEFAULT_CFG = {
  wProfile: 0.4, wCf: 0.3, wHot: 0.2, wRandom: 0.1,
  homeSize: 10, cacheMinutes: 30, coldThreshold: 20
}
const DEMO_CFG = { ...DEFAULT_CFG, coldThreshold: 5 }
async function apiRequest(pathName, { method = 'GET', data, token } = {}) {
  const headers = { 'Content-Type': 'application/json' }
  if (token) headers.Authorization = token
  const res = await fetch(apiBase + pathName, {
    method, headers, body: data == null ? undefined : JSON.stringify(data)
  })
  const body = await res.json()
  if (body.code !== 0) throw new Error(`${pathName} -> ${body.code} ${body.message}`)
  return body.data
}

let adminToken = null
try {
  adminToken = (await apiRequest('/auth/login', { method: 'POST', data: { username: 'boss', password: 'admin123' } })).token
  await apiRequest('/admin/rec-config', { method: 'POST', token: adminToken, data: DEMO_CFG })
  await apiRequest('/admin/rec-config/recalc', { method: 'POST', token: adminToken })

  const browser = await chromium.launch({
    executablePath: process.env.EDGE_PATH || 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
    headless: true,
  })
  try {
    const context = await browser.newContext({ viewport: { width: 1440, height: 1050 }, locale: 'zh-CN' })
    const page = await context.newPage()
    page.on('pageerror', e => errors.push(`pageerror ${e.message}`))
    page.on('console', msg => {
      if (msg.type() !== 'error') return
      const text = msg.text()
      if (!/favicon/.test(text) && !/Failed to load resource.*404/.test(text)) errors.push(`console ${text}`)
    })

    console.log('\n[R2-UI-1] 新用户冷启动推荐口径')
    await page.goto(`${base}/login`, { waitUntil: 'networkidle' })
    await page.locator('.tab-row button').filter({ hasText: '注册' }).click()
    await page.waitForTimeout(350)
    const uiName = 'r2ui' + String(Date.now()).slice(-8)
    const inputs = page.locator('.form-card input')
    await inputs.nth(0).fill(uiName)
    await inputs.nth(1).fill('Acceptance123')
    await inputs.nth(2).fill('二轮推荐验收员')
    for (const t of ['热血', '奇幻', '治愈']) {
      await page.locator('.interests .pill').filter({ hasText: new RegExp(`^${t}$`) }).click()
    }
    await page.getByRole('button', { name: '注册并登录' }).click()
    await page.waitForURL('**/home', { timeout: 15000 })
    await page.waitForLoadState('networkidle')
    await page.waitForTimeout(700)
    if (await page.locator('.welcome-overlay').count()) await page.locator('.welcome-overlay').click()
    await page.waitForTimeout(350)
    const explain = page.locator('.rec-explain')
    const coldText = await explain.innerText()
    check('新用户首页显示推荐口径面板：冷启动模式', coldText.includes('冷启动') && await explain.locator('.mode-cold_start').count() === 1, coldText.replace(/\n/g, ' | ').slice(0, 220))
    const coldChips = await explain.locator('.weight-chip').allInnerTexts()
    check('冷启动权重不含协同且归一化展示为画像57%/热门29%/探索14%',
      coldChips.length === 3 && !coldChips.join('|').includes('协同过滤') && coldChips.join('|').includes('57%') && coldChips.join('|').includes('29%') && coldChips.join('|').includes('14%'),
      coldChips.join(' / '))
    check('冷启动卡片展示推荐分与三因子依据（无协同）', await page.locator('.home-page .rec-score').count() > 0 && !(await page.locator('.home-page .rec-reason').first().innerText()).includes('协同'),
      await page.locator('.home-page .rec-line').first().innerText())
    await page.screenshot({ path: shot('01-home-cold-start.png'), fullPage: true })

    console.log('\n[R2-UI-2] 通过真实页面评分 5 部高分番，升级为 HYBRID 四因子')
    const ratings = [[1, 9], [4, 9], [7, 9], [9, 10], [10, 9]]
    for (const [animeId, score] of ratings) {
      await page.goto(`${base}/anime/${animeId}`, { waitUntil: 'networkidle' })
      await page.waitForTimeout(500)
      // 必须等评分 POST 真正返回并完成详情回填，否则立即导航会中断尚未落库的请求。
      const rateResponse = page.waitForResponse(resp =>
        resp.url().includes(`/api/action/rate/${animeId}`) && resp.request().method() === 'POST')
      await page.locator('.rate-box .star').nth(score - 1).click()
      await rateResponse
      await page.locator('.rate-box .picked').filter({ hasText: `已评 ${score} 分` }).waitFor({ timeout: 10000 })
      await page.waitForTimeout(450)
    }
    const browserToken = await page.evaluate(() => localStorage.getItem('token'))
    const warmMe = await apiRequest('/auth/me', { token: browserToken })
    check('真实页面评分 5 次后 behaviorCount=5', warmMe.behaviorCount === 5, `behaviorCount=${warmMe.behaviorCount}`)
    await page.goto(`${base}/home`, { waitUntil: 'networkidle' })
    await page.waitForTimeout(1200)
    const hotText = await page.locator('.rec-explain').innerText()
    check('5 条高分评分后行为达阈值且存在正相似邻居 → 融合推荐', hotText.includes('融合推荐') && await page.locator('.rec-explain .mode-hybrid').count() === 1, hotText.replace(/\n/g, ' | ').slice(0, 240))
    const chips = await page.locator('.rec-explain .weight-chip').allInnerTexts()
    check('HYBRID 展示四因子有效权重：画像40%/协同30%/热门20%/探索10%',
      chips.length === 4 && ['画像匹配 40%', '协同过滤 30%', '热门补偿 20%', '随机探索 10%'].every(x => chips.join('|').includes(x)),
      chips.join(' / '))
    const reasons = await page.locator('.home-page .rec-reason').allInnerTexts()
    check('卡片推荐依据包含画像/协同/热门/探索且推荐分存在', reasons.length >= 10 && reasons.every(r => ['画像', '协同', '热门', '探索'].every(k => r.includes(k))) && await page.locator('.home-page .rec-score').count() === reasons.length,
      reasons[0] || '')
    check('HYBRID 面板说明本轮权重与阈值', hotText.includes('四因子加权排序') && hotText.includes('阈值 5'), hotText.replace(/\n/g, ' | ').slice(-170))
    check('新用户已评分作品不再出现在推荐流', (await page.locator('.home-page .anime-card .name').allInnerTexts()).every(t => !['葬送的芙莉莲', '进击的巨人', '紫罗兰永恒花园', '命运石之门', '钢之炼金术师 FULLMETAL ALCHEMIST'].includes(t)))
    await page.screenshot({ path: shot('02-home-hybrid-four-factors.png'), fullPage: true })
    console.log(`  新建 UI warm 验收用户：${uiName}（behaviorCount=5）`)
    check('第二轮页面运行期间无未处理页面异常', errors.length === 0, errors.join(' | '))
  } finally {
    await browser.close()
  }
} finally {
  if (adminToken) {
    try {
      await apiRequest('/admin/rec-config', { method: 'POST', token: adminToken, data: DEFAULT_CFG })
      await apiRequest('/admin/rec-config/recalc', { method: 'POST', token: adminToken })
      console.log('已恢复默认推荐配置：.40/.30/.20/.10，homeSize=10，threshold=20')
    } catch (e) {
      console.log('恢复默认推荐配置失败：', e.message)
      process.exitCode = 1
    }
  }
}

const passed = results.filter(x => x.ok).length
console.log(`\n第二轮 UI 验收结果：${passed}/${results.length} 项通过`)
if (passed !== results.length || errors.length) {
  console.log('FAILED:', JSON.stringify(results.filter(x => !x.ok), null, 2))
  console.log('ERRORS:', errors)
  process.exitCode = 1
}
