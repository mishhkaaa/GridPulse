// Real screenshots of the four GridPulse Grafana dashboards (headless Edge/Chrome via puppeteer-core), taken against the running stack.
//   GRAFANA_ADMIN_PASSWORD=... node e2e/grafana-shots.mjs        (user defaults to admin, URL to http://127.0.0.1:3000)
// The password comes from the environment only and is never written anywhere. Output: docs/progress/evidence/grafana/<uid>.png
import puppeteer from 'puppeteer-core'
import { existsSync, mkdirSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const out = join(here, '..', '..', 'docs', 'progress', 'evidence', 'grafana')
mkdirSync(out, { recursive: true })
const G = process.env.GRAFANA_URL ?? 'http://127.0.0.1:3000'
const user = process.env.GRAFANA_ADMIN_USER ?? 'admin'
const pass = process.env.GRAFANA_ADMIN_PASSWORD
if (!pass) { console.error('set GRAFANA_ADMIN_PASSWORD'); process.exit(2) }
const exe = process.env.BROWSER_PATH ?? ['C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe', 'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'].find(existsSync)
const DASH = ['gp-system-overview', 'gp-kafka-processing', 'gp-ev-grid', 'gp-resilience-recovery']
const browser = await puppeteer.launch({ executablePath: exe, headless: true, dumpio: !!process.env.DUMPIO, args: ['--no-sandbox', '--disable-gpu'] })
const page = await browser.newPage()
await page.setViewport({ width: 1600, height: 1200 })
const result = []
try {
  await page.goto(`${G}/login`, { waitUntil: 'networkidle2' })
  await page.type('input[name="user"]', user)
  await page.type('input[name="password"]', pass)
  await page.click('button[type="submit"]')
  await page.waitForNavigation({ waitUntil: 'networkidle2', timeout: 30000 }).catch(() => {})
  for (const uid of DASH) {
    await page.goto(`${G}/d/${uid}?orgId=1&from=now-30m&to=now&kiosk`, { waitUntil: 'networkidle2', timeout: 60000 })
    await new Promise((r) => setTimeout(r, 12000))   // let every panel finish querying
    const errors = await page.$$eval('[data-testid="data-testid Panel status error"], .panel-info-corner--error', (els) => els.length).catch(() => 0)
    await page.screenshot({ path: join(out, `${uid}.png`), fullPage: true })
    result.push({ dashboard: uid, screenshot: `${uid}.png`, panelErrors: errors })
    console.log(`  ${uid}: screenshot saved, panels with errors: ${errors}`)
  }
} finally {
  await browser.close()
}
writeFileSync(join(out, 'result.json'), JSON.stringify({ at: new Date().toISOString(), grafana: G, dashboards: result }, null, 2))
process.exit(result.length === DASH.length && result.every((r) => r.panelErrors === 0) ? 0 : 1)
