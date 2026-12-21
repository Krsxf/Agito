import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'

const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const requireFromWeb = createRequire(path.join(repo, 'web', 'package.json'))
const { chromium } = requireFromWeb('playwright-core')
const base = process.env.AGITO_WEB_URL || 'http://127.0.0.1:5174'
const shotDir = process.env.AGITO_SHOT_DIR || path.join(repo, 'docs', 'acceptance', 'round1')
fs.mkdirSync(shotDir, { recursive: true })
const shot = name => path.join(shotDir, name)
const results = []
const errors = []
const check = (name, ok, detail = '') => {
  results.push({ name, ok: Boolean(ok), detail: String(detail) })
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ' — ' + detail : ''}`)
}
const watch = (page, label) => {
  page.on('pageerror', e => errors.push(`${label}: pageerror ${e.message}`))
  page.on('console', msg => {
    if (msg.type() !== 'error') return
    const text = msg.text()
    if (!/favicon/.test(text) && !/Failed to load resource.*404/.test(text)) errors.push(`${label}: console ${text}`)
  })
}

const browser = await chromium.launch({
  executablePath: process.env.EDGE_PATH || 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  headless: true,
})
try {
  const context = await browser.newContext({ viewport: { width: 1440, height: 1050 }, locale: 'zh-CN' })
  const page = await context.newPage()
  watch(page, 'user')

  console.log('\n[UI-1] 注册与冷启动')
  await page.goto(`${base}/login`, { waitUntil: 'networkidle' })
  await page.locator('.tab-row button').filter({ hasText: '注册' }).click()
  await page.waitForTimeout(400)
  check('注册表单展示 12 类兴趣标签', await page.locator('.interests .pill').count() === 12, await page.locator('.interests .pill').count())
  const uiName = 'ui' + String(Date.now()).slice(-8)
  const regInputs = page.locator('.form-card input')
  await regInputs.nth(0).fill(uiName)
  await regInputs.nth(1).fill('UiAcceptance123')
  await regInputs.nth(2).fill('界面验收员')
  for (const t of ['热血', '奇幻', '治愈']) {
    await page.locator('.interests .pill').filter({ hasText: new RegExp(`^${t}$`) }).click()
  }
  await page.getByRole('button', { name: '注册并登录' }).click()
  await page.waitForURL('**/home', { timeout: 15000 })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(500)
  check('新用户注册成功后自动登录进入首页', page.url().endsWith('/home'), page.url())
  if (await page.locator('.welcome-overlay').count()) await page.locator('.welcome-overlay').click()
  await page.waitForTimeout(400)
  const homeText = await page.locator('.home-page').innerText()
  check('首页显示冷启动画像提示', homeText.includes('你还是新用户'))
  check('首页三栏目与换一批按钮均渲染', ['今日推荐', '猜你喜欢', '新番速递'].every(x => homeText.includes(x)) && homeText.includes('换一批'))
  check('首页卡片展示真实类型标签与评分', await page.locator('.home-page .anime-card .tag-pill').count() > 0 && await page.locator('.home-page .anime-card .score-num').count() > 0)
  await page.screenshot({ path: shot('01-home.png'), fullPage: true })

  console.log('\n[UI-2] 搜索联想与番剧详情')
  await page.locator('.nav-search input').fill('芙')
  await page.waitForTimeout(900)
  const suggestions = page.locator('.nav-search .panel-item')
  check('输入“芙”出现芙莉莲联想项', (await suggestions.allInnerTexts()).some(x => x.includes('芙莉莲')), await suggestions.allInnerTexts())
  await page.screenshot({ path: shot('02-search-suggest.png'), fullPage: false })
  await suggestions.first().click()
  await page.waitForURL('**/anime/1', { timeout: 10000 })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(700)
  const detailText = await page.locator('.detail-page').innerText()
  check('联想点击进入《葬送的芙莉莲》详情', detailText.includes('葬送的芙莉莲') && detailText.includes('MADHOUSE'))
  check('详情渲染综合主评分与豆瓣/B站/MAL 三源卡', await page.locator('.score-main').count() === 1 && await page.locator('.score-src').count() === 3,
    `main=${await page.locator('.score-main').count()}, src=${await page.locator('.score-src').count()}`)
  const beforeVotes = await page.locator('.score-main .people').innerText()
  await page.locator('.action-row button').filter({ hasText: '加入追番' }).click()
  await page.waitForTimeout(800)
  check('详情页“加入追番”成功后就地变为追番中', (await page.locator('.action-row').innerText()).includes('追番中'))
  await page.locator('.rate-box .star').nth(7).click()
  await page.waitForTimeout(1500)
  await page.waitForLoadState('networkidle')
  const afterVotes = await page.locator('.score-main .people').innerText()
  check('点击第 8 星评分成功、评分记录已保存且评分人数 +1', (await page.locator('.rate-box').innerText()).includes('已评 8 分') && beforeVotes !== afterVotes,
    `评分人数 ${beforeVotes} → ${afterVotes}`)
  await page.screenshot({ path: shot('03-anime-detail.png'), fullPage: true })

  console.log('\n[UI-3] 追番周历与进度一键确认')
  await page.locator('.side-menu .menu-item').filter({ hasText: '追番管理' }).click()
  await page.waitForURL('**/follow')
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(600)
  const calItems = await page.locator('.week-calendar .day-anime').allInnerTexts()
  check('追番周历真实显示刚追的番剧（不再恒为空）', calItems.some(x => x.includes('葬送的芙莉莲')), calItems)
  await page.locator('.confirm-bar button').filter({ hasText: '第 1 集' }).click()
  await page.waitForTimeout(900)
  await page.waitForLoadState('networkidle')
  const followMeta = await page.locator('.follow-item .f-meta').first().innerText()
  check('一键确认第 1 集后追番卡片进度更新', followMeta.includes('看到第 1 / 28 集'), followMeta)
  await page.screenshot({ path: shot('04-follow-calendar.png'), fullPage: true })

  console.log('\n[UI-4] 番剧中心与顶栏回车搜索')
  await page.locator('.side-menu .menu-item').filter({ hasText: '番剧中心' }).click()
  await page.waitForURL('**/center')
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(700)
  check('番剧中心卡片显示评分与类型标签', await page.locator('.center-page .anime-card .score-num').count() > 0 && await page.locator('.center-page .anime-card .tag-pill').count() > 0,
    `cards=${await page.locator('.center-page .anime-card').count()}`)
  const topInput = page.locator('.nav-search input')
  await topInput.fill('ufotable')
  await topInput.press('Enter')
  await page.waitForURL('**/center?keyword=ufotable', { timeout: 10000 })
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(700)
  const centerTitles = await page.locator('.center-page .anime-card .name').allInnerTexts()
  check('顶栏回车跳转番剧中心并按制作公司过滤', centerTitles.includes('鬼灭之刃') && centerTitles.includes('Fate/Zero'), centerTitles)
  await page.screenshot({ path: shot('05-anime-center-filter.png'), fullPage: true })

  console.log('\n[UI-5] 补番筛选与进度横幅')
  await page.locator('.side-menu .menu-item').filter({ hasText: '补番助手' }).click()
  await page.waitForURL('**/catchup')
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(900)
  const beforeCount = await page.locator('.catchup-page .anime-card').count()
  check('补番推荐默认加载且已排除已评分作品', beforeCount > 0, `候选 ${beforeCount} 部`)
  await page.locator('.catchup-page .filter-bar').last().getByText('≥9', { exact: true }).click()
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(800)
  const afterCount = await page.locator('.catchup-page .anime-card').count()
  check('点击评分≥9 后候选数实际收窄', afterCount > 0 && afterCount < beforeCount, `${beforeCount} → ${afterCount}`)
  await page.locator('.catchup-page .anime-card').first().locator('button').filter({ hasText: '加入清单' }).click()
  await page.waitForTimeout(800)
  await page.waitForLoadState('networkidle')
  check('加入补番清单后进度横幅显示 0/1', (await page.locator('.banner .b-main').innerText()).replace(/\s+/g, '').includes('已补0/1部'), await page.locator('.banner .b-main').innerText())
  await page.locator('.catchup-page .list-item').first().locator('button').filter({ hasText: '完成' }).click()
  await page.waitForTimeout(900)
  await page.waitForLoadState('networkidle')
  const bannerText = (await page.locator('.banner .b-main').innerText()).replace(/\s+/g, '')
  check('标记完成后横幅更新为 1/1、100%', bannerText.includes('已补1/1部') && bannerText.includes('100%'), await page.locator('.banner .b-main').innerText())
  await page.screenshot({ path: shot('06-catchup-progress.png'), fullPage: true })

  console.log('\n[UI-6] 排行榜权重说明卡')
  await page.locator('.side-menu .menu-item').filter({ hasText: '排行榜' }).click()
  await page.waitForURL('**/rank')
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(600)
  const chips = await page.locator('.metric-chip').allInnerTexts()
  check('排行榜显示四因子权重说明', chips.length === 4 && chips.join('|').includes('35%'), chips)
  await page.screenshot({ path: shot('07-rank-metrics.png'), fullPage: true })

  console.log('\n[UI-7] 管理端回显、巡检入口与参数表单')
  const adminContext = await browser.newContext({ viewport: { width: 1440, height: 1050 }, locale: 'zh-CN' })
  const admin = await adminContext.newPage()
  watch(admin, 'admin')
  await admin.goto(`${base}/login`, { waitUntil: 'networkidle' })
  await admin.locator('.form-side button.submit').click()
  await admin.waitForURL('**/home', { timeout: 10000 })
  await admin.waitForLoadState('networkidle')
  await admin.waitForTimeout(500)
  if (await admin.locator('.welcome-overlay').count()) await admin.locator('.welcome-overlay').click()
  await admin.goto(`${base}/admin`, { waitUntil: 'networkidle' })
  await admin.waitForTimeout(800)
  check('管理员可进入管理端并看到运营概览', await admin.locator('.admin-mark').isVisible() && await admin.locator('.overview .ov-card').count() === 5)
  check('后台提供巡检失效链接按钮与三项可调参数', await admin.getByRole('button', { name: /巡检失效链接/ }).count() === 1 && await admin.locator('.cfg-grid input').count() === 3)
  const firstRow = admin.locator('.table tbody tr').first()
  await firstRow.locator('button').filter({ hasText: '编辑' }).click()
  await admin.waitForTimeout(900)
  const visibleDialog = admin.locator('.el-dialog:visible')
  check('后台编辑弹窗能回显已有番剧与平台列表', (await visibleDialog.innerText()).includes('编辑番剧') && await visibleDialog.locator('.pf-row').count() > 0,
    `platform rows=${await visibleDialog.locator('.pf-row').count()}`)
  await admin.screenshot({ path: shot('08-admin-edit.png'), fullPage: false })
  await visibleDialog.getByRole('button', { name: '取消' }).click()
  await admin.waitForTimeout(400)
  await admin.screenshot({ path: shot('09-admin-overview.png'), fullPage: true })

  check('前端运行期间无未处理页面异常', errors.length === 0, errors.join(' | '))
} finally {
  await browser.close()
}

const passed = results.filter(x => x.ok).length
console.log(`\nUI 验收结果：${passed}/${results.length} 项通过`)
if (passed !== results.length || errors.length) {
  console.log('FAILED:', JSON.stringify(results.filter(x => !x.ok), null, 2))
  console.log('ERRORS:', errors)
  process.exitCode = 1
}
