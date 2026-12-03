// Browser-level end-to-end test against the REAL stack (headless Edge/Chrome driven with puppeteer-core; no browser download needed).
//
//   bash scripts/stack-up.sh --fast --gateway      # real services behind the gateway
//   npm run dev                                    # or: npm run build && npm run preview  (the UI on :5173 proxies /api to the gateway)
//   npm run e2e
//
// It (1) loads the Overview and checks that the numbers on screen equal what the gateway API returns, (2) registers a vehicle THROUGH THE UI and
// proves it exists in the real Vehicle service, (3) shows that a rejected duplicate is an error and not a success. Screenshots go to
// docs/progress/evidence/ui/. Exit code 0 only if every check passes.
import puppeteer from 'puppeteer-core'
import { existsSync, mkdirSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const outDir = join(here, '..', '..', 'docs', 'progress', 'evidence', 'ui')
mkdirSync(outDir, { recursive: true })
const UI = process.env.UI_URL ?? 'http://localhost:5173'
const GW = process.env.GATEWAY_URL ?? 'http://localhost:8080'
const browserPath = process.env.BROWSER_PATH ?? [
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe', 'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe', '/usr/bin/google-chrome', '/usr/bin/chromium',
].find(existsSync)
if (!browserPath) { console.error('no Edge/Chrome found (set BROWSER_PATH)'); process.exit(2) }

const checks = []
const check = (name, ok, detail = '') => { checks.push({ check: name, status: ok ? 'PASS' : 'FAIL', detail }); console.log(`  [${ok ? 'PASS' : 'FAIL'}] ${name}${detail ? ' - ' + detail : ''}`) }
const api = async (path) => (await fetch(GW + path)).json()

const browser = await puppeteer.launch({ executablePath: browserPath, headless: true, args: ['--no-sandbox', '--window-size=1400,1000'] })
const page = await browser.newPage()
await page.setViewport({ width: 1400, height: 1000 })
const pageErrors = []
page.on('pageerror', (e) => pageErrors.push(String(e)))
const tileValue = (label) => page.evaluate((l) => [...document.querySelectorAll('.tile')].find((t) => t.querySelector('.tile-label')?.textContent === l)?.querySelector('.tile-value')?.textContent, label)
const shot = (name) => page.screenshot({ path: join(outDir, `${name}.png`), fullPage: true })

try {
  // 1. Overview shows real numbers
  await page.goto(UI, { waitUntil: 'networkidle2' })
  await page.waitForFunction(() => [...document.querySelectorAll('.tile-label')].some((e) => e.textContent === 'Registered vehicles'), { timeout: 30000 })
  const vehicles = (await api('/api/v1/vehicles?size=1')).totalItems
  const feeders = (await api('/api/v1/feeders?size=200')).items
  const capacity = feeders.reduce((a, f) => a + f.capacityKw, 0)
  check('Overview: registered vehicles equals the gateway API total', Number(await tileValue('Registered vehicles')) === vehicles, `ui=${await tileValue('Registered vehicles')} api=${vehicles}`)
  check('Overview: total grid capacity equals the sum of the feeders', (await tileValue('Total grid capacity')) === `${capacity.toFixed(0)} kW`, `ui=${await tileValue('Total grid capacity')} api=${capacity} kW`)
  await shot('01-overview')

  // 2. Register a vehicle through the UI; it must exist in the real Vehicle service afterwards
  await page.click('a[href="/vehicles"]')
  await page.waitForSelector('input[placeholder="e.g. AB-123-CD"]')
  const reg = `E2E-${Date.now().toString(36).toUpperCase()}`
  await page.type('input[placeholder="e.g. AB-123-CD"]', reg)
  await page.click('button[type="submit"]')
  await page.waitForSelector('.banner-ok', { timeout: 20000 })
  const okText = await page.$eval('.banner-ok', (e) => e.textContent)
  const found = (await api('/api/v1/vehicles?size=200')).items.find((v) => v.registrationNumber === reg)
  check('Vehicles: the success banner appears only after the server answered, and names the real vehicle id', !!found && okText.includes(found.vehicleId), okText)
  check('Vehicles: the vehicle exists in the real Vehicle service', !!found, found ? found.vehicleId : 'not found')
  await shot('02-vehicle-registered')

  // 3. Registering the same registration number again must be an ERROR, not a success
  await page.type('input[placeholder="e.g. AB-123-CD"]', reg)
  await page.click('button[type="submit"]')
  await page.waitForSelector('.banner-bad', { timeout: 20000 })
  check('Vehicles: a duplicate registration is shown as an error (no fake success)', (await page.$('.banner-ok')) === null, await page.$eval('.banner-bad', (e) => e.textContent))
  await shot('03-duplicate-rejected')

  // 4. Other screens render with real data and without runtime errors
  for (const [href, heading, file] of [['/stations', 'Charging stations', '04-stations'], ['/grid', 'Grid management', '05-grid'], ['/sessions', 'Charging sessions', '06-sessions'], ['/incidents', 'Incidents', '07-incidents'], ['/health', 'System health', '08-health']]) {
    await page.click(`a[href="${href}"]`)
    await page.waitForFunction((h) => document.querySelector('h1')?.textContent === h, { timeout: 15000 }, heading)
    await new Promise((r) => setTimeout(r, 2500))
    await shot(file)
    check(`${heading}: renders`, true)
  }
  check('no uncaught runtime errors in the browser', pageErrors.length === 0, pageErrors.join(' | '))
} catch (e) {
  check('e2e run completed', false, String(e))
} finally {
  await browser.close()
}
const ok = checks.every((c) => c.status === 'PASS')
writeFileSync(join(outDir, 'e2e-result.json'), JSON.stringify({ passed: ok, at: new Date().toISOString(), ui: UI, gateway: GW, browser: browserPath, checks }, null, 2))
console.log(ok ? '\nE2E PASSED' : '\nE2E FAILED')
process.exit(ok ? 0 : 1)
