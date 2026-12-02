/**
 * BENCH-04: real Electron 43 performance suite (runner: "electron").
 *
 *   BENCH_PROFILE=1k BENCH_OUT_JSON=tmp/e2e-1k.json yarn bench:e2e
 *
 * Env vars:
 *   BENCH_PROFILE         1k|5k|10k|50k|100k|adversarial — resolved (and generated
 *                         on first use) via scripts/gen-bench-graph.mjs into the
 *                         shared ~/.cache/logseq-og-bench/ (or LOGSEQ_BENCH_CACHE_DIR).
 *   BENCH_GRAPH_DIR       explicit graph directory (overrides BENCH_PROFILE lookup).
 *   BENCH_OUT_JSON        output path (default tmp/bench-e2e-<profile>.json).
 *   BENCH_APP_DIR         directory holding the built electron.js (default ./static).
 *   BENCH_TARGET_PAGE     page for open-page/keystroke (default first hub page,
 *                         or large-5k-blocks for the adversarial profile).
 *   BENCH_HUB_ITERATIONS  measured opens of the target page (default 5).
 *   BENCH_EXPECT_REFS=1   also wait for linked refs on a custom BENCH_TARGET_PAGE.
 *   BENCH_UNLINKED_ITERATIONS  measured Unlinked References expansions (default 5).
 *   BENCH_TIMEOUT_MS      per-test timeout (default 5 min; raise for 50k/100k).
 *   BENCH_KEEP_TMP=1      keep the temp working copy / HOME / userData dirs.
 *
 * The shared fixture is never opened directly: it is cloned (APFS `cp -c` /
 * reflink where available) into a temp dir, and its fingerprint is verified to
 * be unchanged after the run. Each run gets its own Electron `home` (graph
 * .transit cache lives in ~/.logseq-og) and `userData` dir so runs never
 * contaminate each other.
 */
import crypto from 'crypto'
import fs from 'fs'
import os from 'os'
import path from 'path'
import { execFileSync, spawnSync } from 'child_process'
import { test, expect } from '@playwright/test'
import { ElectronApplication, Page, CDPSession, _electron as electron } from 'playwright'

const repoRoot = path.resolve(__dirname, '../..')
const profile = process.env.BENCH_PROFILE || (process.env.BENCH_GRAPH_DIR ? 'custom' : '1k')
const outJson = path.resolve(process.env.BENCH_OUT_JSON || `tmp/bench-e2e-${profile}.json`)
const appDir = path.resolve(process.env.BENCH_APP_DIR || path.join(repoRoot, 'static'))
const hubIterations = Number(process.env.BENCH_HUB_ITERATIONS) || 5
const unlinkedIterations = Number(process.env.BENCH_UNLINKED_ITERATIONS) || 5
const KEYSTROKES = 'the quick brown fox jumps over'.slice(0, 30)
const MEMORY_SAMPLES = 5
const MB = 1024 * 1024

type Metric = Record<string, number | string | boolean | null>
const metrics: Record<string, Metric> = {}

let fixtureDir: string
let fixtureFingerprint: string
let manifest: any = {}
let runRoot: string
let graphDir: string
let homeDir: string
let userDataDir: string
let targetPage: string
let electronVersion: string | undefined
let appVersion: string | undefined

let app: ElectronApplication | undefined
let page: Page
let cdp: CDPSession
let crashed: Error | undefined
let rejectOnCrash: (e: Error) => void = () => {}
let crashPromise: Promise<never>

// ---------- helpers ----------

function resolveFixture (): string {
  if (process.env.BENCH_GRAPH_DIR) return path.resolve(process.env.BENCH_GRAPH_DIR)
  return execFileSync(process.execPath,
    [path.join(repoRoot, 'scripts/gen-bench-graph.mjs'), '--profile', profile, '--print-path'],
    { encoding: 'utf8', stdio: ['ignore', 'pipe', 'inherit'] }).trim()
}

/** Hash of every file's relative path, size and mtime: detects any mutation. */
function fingerprint (root: string): string {
  const entries: string[] = []
  const walk = (dir: string) => {
    for (const d of fs.readdirSync(dir, { withFileTypes: true })) {
      const p = path.join(dir, d.name)
      if (d.isDirectory()) { entries.push(`${path.relative(root, p)}/`); walk(p) } else {
        const st = fs.statSync(p)
        entries.push(`${path.relative(root, p)}\0${st.size}\0${st.mtimeMs}`)
      }
    }
  }
  walk(root)
  return crypto.createHash('sha1').update(entries.sort().join('\n')).digest('hex')
}

/** Copy-on-write clone where the filesystem supports it, plain copy otherwise. */
function cloneDir (src: string, dst: string) {
  const args = process.platform === 'darwin' ? ['-cR', src, dst]
    : process.platform === 'linux' ? ['-R', '--reflink=auto', src, dst] : null
  if (args && spawnSync('cp', args, { stdio: 'ignore' }).status === 0) return
  fs.rmSync(dst, { recursive: true, force: true })
  fs.cpSync(src, dst, { recursive: true })
}

function stats (samples: number[]) {
  const s = [...samples].sort((a, b) => a - b)
  const q = (p: number) => s[Math.min(s.length - 1, Math.ceil(p * s.length) - 1)]
  const r = (n: number) => Math.round(n * 100) / 100
  return { iterations: s.length, p50: r(q(0.5)), p95: r(q(0.95)), max: r(s[s.length - 1]) }
}

const round = (n: number) => Math.round(n * 10) / 10

/** Fails immediately if the renderer crashes instead of waiting for a timeout. */
function guard<T> (p: Promise<T>): Promise<T> {
  p.catch(() => {})
  return Promise.race([p, crashPromise])
}

/**
 * Electron on macOS ignores $HOME, and Logseq reads `home` (graph .transit cache
 * in ~/.logseq-og) and `userData` at module load. A tiny bootstrap app redirects
 * both with app.setPath() before requiring the real electron.js.
 */
function writeBootstrap (dir: string) {
  const pkg = JSON.parse(fs.readFileSync(path.join(appDir, 'package.json'), 'utf8'))
  fs.mkdirSync(dir, { recursive: true })
  fs.writeFileSync(path.join(dir, 'package.json'), JSON.stringify({
    name: pkg.name, productName: pkg.productName, version: pkg.version, main: 'bootstrap.js',
  }))
  fs.writeFileSync(path.join(dir, 'bootstrap.js'), `const { app } = require('electron')
const env = process.env
app.setPath('home', env.BENCH_ELECTRON_HOME)
app.setPath('userData', env.BENCH_ELECTRON_USER_DATA)
if (typeof app.setAppPath === 'function') app.setAppPath(env.BENCH_ELECTRON_APP_DIR)
require(require('path').join(env.BENCH_ELECTRON_APP_DIR, 'electron.js'))
`)
}

async function launch () {
  const env: Record<string, string> = {
    ...process.env as Record<string, string>,
    BENCH_ELECTRON_HOME: homeDir,
    BENCH_ELECTRON_USER_DATA: userDataDir,
    BENCH_ELECTRON_APP_DIR: appDir,
  }
  delete env.CI // CI=true redirects the graph cache into the checkout (electron.utils/ci?)
  crashed = undefined
  crashPromise = new Promise<never>((_, reject) => { rejectOnCrash = reject })
  crashPromise.catch(() => {})
  app = await electron.launch({
    cwd: appDir,
    args: [path.join(runRoot, 'bootstrap')],
    env,
    locale: 'en',
    timeout: 60_000,
  })
  const paths = await app.evaluate(({ app }) => ({
    home: app.getPath('home'),
    userData: app.getPath('userData'),
    appVersion: app.getVersion(),
    electron: process.versions.electron,
  }))
  electronVersion = paths.electron
  appVersion = paths.appVersion
  // Isolation is what makes cold start cold: refuse to measure without it.
  expect(fs.realpathSync(paths.home), 'Electron HOME must be the isolated temp dir').toBe(fs.realpathSync(homeDir))
  expect(fs.realpathSync(paths.userData), 'Electron userData must be the isolated temp dir').toBe(fs.realpathSync(userDataDir))

  page = await app.firstWindow()
  page.on('crash', () => {
    crashed = new Error('Renderer crashed during benchmark')
    rejectOnCrash(crashed)
  })
  page.on('pageerror', err => console.log('[pageerror]', err.message))
  cdp = await page.context().newCDPSession(page)
  await cdp.send('Performance.enable')
  await page.waitForLoadState('domcontentloaded')
}

async function closeApp () {
  if (!app) return
  // Graceful quit: Logseq persists the graph .transit cache on window close.
  await app.close()
  app = undefined
}

/** Wait until the graph is current, parsing is done and a journal block is painted. */
async function waitInteractive (timeout: number) {
  await guard(page.waitForFunction(([dir, pageName]) => {
    const blocks = document.querySelectorAll('#journals .ls-block')
    if (blocks.length < 1) return false
    // @ts-ignore
    const api = window.logseq?.api
    if (!api) return false
    const repo: string = api.get_state_from_store('git/current-repo') || ''
    if (!repo.endsWith(dir as string)) return false
    if (api.get_state_from_store('db/restoring?')) return false
    const loadingMap = api.get_state_from_store('repo/loading-files?')
    if (loadingMap && loadingMap[repo]) return false
    if (pageName && typeof api.get_page === 'function' && !api.get_page(pageName)) return false
    return blocks[0].getBoundingClientRect().height > 0
  }, [graphDir, targetPage], { polling: 'raf', timeout }))
}

async function memorySnapshot () {
  const { metrics: m } = await cdp.send('Performance.getMetrics')
  const get = (n: string) => m.find(x => x.name === n)?.value ?? 0
  const proc = await app!.evaluate(({ app, BrowserWindow }) => {
    const pid = BrowserWindow.getAllWindows()[0]?.webContents.getOSProcessId()
    const all = app.getAppMetrics()
    return {
      rendererKb: all.find(p => p.pid === pid)?.memory.workingSetSize ?? 0,
      totalKb: all.reduce((s, p) => s + p.memory.workingSetSize, 0),
    }
  })
  return {
    heapUsedMb: round(get('JSHeapUsedSize') / MB),
    jsHeapTotalMb: round(get('JSHeapTotalSize') / MB),
    domNodes: get('Nodes'),
    rssMb: round(proc.rendererKb / 1024),
    appRssMb: round(proc.totalKb / 1024),
  }
}

async function recordMs (name: string, samples: number[], extra: Metric = {}) {
  const { heapUsedMb, rssMb } = await memorySnapshot()
  metrics[name] = { unit: 'ms', ...stats(samples), heapUsedMb, rssMb, ...extra }
  console.log(`${name}: p50=${metrics[name].p50}ms p95=${metrics[name].p95}ms max=${metrics[name].max}ms`)
}

/** Whether the target page is known (from the manifest) to have linked references. */
function targetHasRefs (): boolean {
  const i = manifest.hubPageNames?.indexOf(targetPage) ?? -1
  return i >= 0 ? (manifest.hubRefPages?.[i] ?? 1) > 0 : !!process.env.BENCH_EXPECT_REFS
}

async function openTargetPage (timeout: number) {
  await page.evaluate(name => { window.location.hash = `#/page/${encodeURIComponent(name)}` }, targetPage)
  // Linked references are lazy-visible: keep scrolling down until they mount.
  await guard(page.waitForFunction(expectRefs => {
    const first = document.querySelector('.page-blocks-inner .ls-block')
    if (!first || first.getBoundingClientRect().height === 0) return false
    if (!expectRefs || document.querySelector('.references.page-linked')) return true
    const sc = document.querySelector('#main-content-container')
    if (sc) sc.scrollTop = sc.scrollHeight
    return false
  }, targetHasRefs(), { polling: 'raf', timeout }))
}

function git (...args: string[]) {
  try { return execFileSync('git', args, { cwd: repoRoot, encoding: 'utf8' }).trim() } catch { return null }
}

// ---------- suite ----------

test.describe.serial('electron perf', () => {
  test.beforeAll(async () => {
    expect(fs.existsSync(path.join(appDir, 'electron.js')),
      `${appDir}/electron.js not found: build the app first (e.g. \`yarn release-electron\` / \`yarn dev-electron-app\`) or set BENCH_APP_DIR`).toBe(true)
    fixtureDir = resolveFixture()
    try { manifest = JSON.parse(fs.readFileSync(path.join(fixtureDir, '.bench-manifest.json'), 'utf8')) } catch {}
    targetPage = process.env.BENCH_TARGET_PAGE || manifest.hubPageNames?.[0] || 'large-5k-blocks'
    fixtureFingerprint = fingerprint(fixtureDir)

    runRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'logseq-og-bench-e2e-')))
    graphDir = path.join(runRoot, `bench-${profile}`)
    homeDir = path.join(runRoot, 'home')
    userDataDir = path.join(runRoot, 'user-data')
    fs.mkdirSync(homeDir)
    fs.mkdirSync(userDataDir)
    writeBootstrap(path.join(runRoot, 'bootstrap'))
    cloneDir(fixtureDir, graphDir)
    console.log(`fixture ${fixtureDir} -> working copy ${graphDir}`)
  })

  test.afterAll(async () => {
    try { await closeApp() } catch (e) { console.log('close failed:', e) }
    const expected = ['cold-index-to-interactive', 'warm-start-to-interactive', 'open-hub-page',
      'keystroke-to-paint', 'renderer-memory'].map(n => `electron/${n}`)
    if (expected.every(n => n in metrics)) {
      const report = {
        schemaVersion: 1,
        timestamp: new Date().toISOString(),
        commit: git('rev-parse', '--short', 'HEAD'),
        branch: git('rev-parse', '--abbrev-ref', 'HEAD'),
        runner: 'electron',
        profile,
        nodeVersion: process.version,
        electronVersion,
        appVersion,
        platform: `${process.platform}-${process.arch}`,
        graph: fixtureDir,
        metrics,
      }
      fs.mkdirSync(path.dirname(outJson), { recursive: true })
      fs.writeFileSync(outJson, JSON.stringify(report, null, 2) + '\n')
      console.log(`wrote ${outJson}`)
    } else {
      console.log(`not writing ${outJson}: missing metrics ${expected.filter(n => !(n in metrics)).join(', ')}`)
    }
    if (runRoot && !process.env.BENCH_KEEP_TMP) fs.rmSync(runRoot, { recursive: true, force: true })
    if (fixtureDir) {
      expect(fingerprint(fixtureDir), `shared fixture ${fixtureDir} was mutated`).toBe(fixtureFingerprint)
    }
  })

  test.afterEach(() => {
    if (crashed) throw crashed
  })

  test('cold-index-to-interactive', async () => {
    await launch()
    await page.waitForSelector(':has-text("Loading")', { state: 'hidden', timeout: 60_000 })
    const onboarding = page.locator('strong:has-text("Choose a folder")')
    await onboarding.waitFor({ state: 'visible', timeout: 30_000 })
    await page.evaluate(dir => Object.assign(window, { __MOCKED_OPEN_DIR_PATH__: dir }), graphDir)

    const t0 = performance.now()
    await onboarding.click()
    await waitInteractive(test.info().timeout)
    const elapsed = performance.now() - t0

    await page.evaluate(() => Object.assign(window, { __MOCKED_OPEN_DIR_PATH__: '' }))
    await recordMs('electron/cold-index-to-interactive', [elapsed])
  })

  test('warm-start-to-interactive', async () => {
    await closeApp()
    const graphsDir = path.join(homeDir, '.logseq-og', 'graphs')
    const cacheFiles = fs.existsSync(graphsDir) ? fs.readdirSync(graphsDir).filter(f => f.endsWith('.transit')) : []
    if (!cacheFiles.length) console.warn(`WARN: no .transit cache in ${graphsDir}; warm start will re-index`)

    const t0 = performance.now()
    await launch()
    await waitInteractive(test.info().timeout)
    const elapsed = performance.now() - t0
    await recordMs('electron/warm-start-to-interactive', [elapsed], { transitCached: cacheFiles.length > 0 })
  })

  test('open-hub-page', async () => {
    const samples: number[] = []
    for (let i = 0; i < hubIterations; i++) {
      // Start each iteration from the journals home so the page fully remounts.
      await page.evaluate(() => { window.location.hash = '#/' })
      await guard(page.waitForSelector('#journals .ls-block', { timeout: 60_000 }))
      const t0 = performance.now()
      await openTargetPage(test.info().timeout)
      samples.push(performance.now() - t0)
    }
    await recordMs('electron/open-hub-page', samples, { page: targetPage, firstMs: round(samples[0]) })
  })

  test('keystroke-to-paint', async () => {
    await openTargetPage(60_000)
    const uuid = await page.locator('.page-blocks-inner .ls-block[blockid]').first().getAttribute('blockid')
    expect(uuid, `no block found on ${targetPage}`).toBeTruthy()
    await page.evaluate(id => { (window as any).logseq.api.edit_block(id) }, uuid)
    const editor = page.locator('.page-blocks-inner textarea').first()
    await guard(editor.waitFor({ state: 'visible', timeout: 10_000 }))
    await editor.press('End')

    // keydown (event timestamp, includes input queueing) -> next rAF -> task after
    // that frame, i.e. after the frame that paints the keystroke has been produced.
    await page.evaluate(() => {
      const lat: number[] = []
      Object.assign(window, { __benchKeyLatencies: lat })
      window.addEventListener('keydown', (e) => {
        const t0 = e.timeStamp
        requestAnimationFrame(() => {
          const ch = new MessageChannel()
          ch.port1.onmessage = () => lat.push(performance.now() - t0)
          ch.port2.postMessage(null)
        })
      }, { capture: true })
    })
    for (let i = 0; i < KEYSTROKES.length; i++) {
      await page.keyboard.type(KEYSTROKES[i])
      await guard(page.waitForFunction(n => (window as any).__benchKeyLatencies.length >= n, i + 1, { polling: 'raf' }))
    }
    const samples: number[] = await page.evaluate(() => (window as any).__benchKeyLatencies)
    await page.keyboard.press('Escape')
    await recordMs('electron/keystroke-to-paint', samples, { page: targetPage })
  })

  test('renderer-memory', async () => {
    await cdp.send('HeapProfiler.collectGarbage')
    const snaps = []
    for (let i = 0; i < MEMORY_SAMPLES; i++) {
      snaps.push(await memorySnapshot())
      await page.waitForTimeout(250)
    }
    const heapLimitMb = await page.evaluate(() => (performance as any).memory?.jsHeapSizeLimit / (1024 * 1024))
    const last = snaps[snaps.length - 1]
    const heap = stats(snaps.map(s => s.heapUsedMb))
    metrics['electron/renderer-memory'] = {
      unit: 'MB',
      ...heap,
      heapUsedMb: heap.p50,
      rssMb: last.rssMb,
      jsHeapTotalMb: last.jsHeapTotalMb,
      domNodes: last.domNodes,
      appRssMb: last.appRssMb,
      heapLimitMb: round(heapLimitMb),
      heapHeadroomMb: round(heapLimitMb - heap.max),
    }
    console.log('electron/renderer-memory:', metrics['electron/renderer-memory'])
  })

  // T2-07 impact metric: click the collapsed "Unlinked References" header on the
  // target page and time until its count is rendered. The count only appears
  // once the result is computed (it reads " Unlinked References" before), so this
  // covers the full DataScript scan on the baseline and the async FTS5 lookup +
  // candidate verification after T2-07. Each iteration remounts the page from
  // the journals home, which drops the cached query, so every sample is cold.
  // Optional: not part of the required metric set in afterAll.
  test('expand-unlinked-references', async () => {
    const samples: number[] = []
    let count: number | null = null
    for (let i = 0; i < unlinkedIterations; i++) {
      await page.evaluate(() => { window.location.hash = '#/' })
      await guard(page.waitForSelector('#journals .ls-block', { timeout: 60_000 }))
      await openTargetPage(test.info().timeout)
      // Unlinked references render after the (lazy) linked references.
      await guard(page.waitForFunction(() => {
        if (document.querySelector('.references.page-unlinked .foldable-title')) return true
        const sc = document.querySelector('#main-content-container')
        if (sc) sc.scrollTop = sc.scrollHeight
        return false
      }, undefined, { polling: 'raf', timeout: 60_000 }))
      const header = page.locator('.references.page-unlinked h2').first()
      expect(await header.textContent(), 'unlinked references should start collapsed').not.toMatch(/^\s*\d/)

      const t0 = performance.now()
      await header.dispatchEvent('mousedown')
      await guard(page.waitForFunction(() => {
        const h = document.querySelector('.references.page-unlinked h2')
        return !!h && /^\s*\d+/.test(h.textContent || '')
      }, undefined, { polling: 'raf', timeout: test.info().timeout }))
      samples.push(performance.now() - t0)
      count = Number(((await header.textContent()) || '').trim().match(/^\d+/)?.[0] ?? NaN)
    }
    await recordMs('electron/expand-unlinked-references', samples,
      { page: targetPage, firstMs: round(samples[0]), resultCount: count })
  })
})
