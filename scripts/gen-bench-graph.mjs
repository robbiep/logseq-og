#!/usr/bin/env node
/**
 * Deterministic synthetic & adversarial Logseq graph generator (BENCH-01).
 *
 * Generates Markdown vaults into a shared, machine-level cache
 * (~/.cache/logseq-og-bench/, override with LOGSEQ_BENCH_CACHE_DIR) so every
 * worktree reuses the same immutable fixture instead of regenerating it.
 *
 *   node scripts/gen-bench-graph.mjs --profile <1k|5k|10k|50k|100k|adversarial>
 *     [--out <dir>] [--seed <int>] [--blocks-per-page <int>] [--pages <int>]
 *     [--force] [--print-path]
 *
 * Zero npm dependencies. A cache hit only reads .bench-manifest.json and exits.
 */
import fs from 'node:fs'
import fsp from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import zlib from 'node:zlib'
import { fileURLToPath } from 'node:url'

export const GENERATOR_VERSION = 1
const MANIFEST = '.bench-manifest.json'
const PROFILES = { '1k': 1000, '5k': 5000, '10k': 10000, '50k': 50000, '100k': 100000, adversarial: 0 }
const HUB_COUNT = 10
const MAX_IN_FLIGHT = 64
// Logseq's legacy filename format maps "." to "/" and ignores "___", so the
// namespace encoding below requires the triple-lowbar format.
const CONFIG_EDN = '{:meta/version 1\n :preferred-format :markdown\n :file/name-format :triple-lowbar}\n'

function fail (msg) {
  process.stderr.write(`gen-bench-graph: ${msg}\n`)
  process.exit(2)
}

function parseIntArg (name, v, min) {
  if (!/^\d+$/.test(String(v))) fail(`${name} expects a non-negative integer, got ${v}`)
  const n = Number(v)
  if (n < min) fail(`${name} must be >= ${min}`)
  return n
}

function parseArgs (argv) {
  const opts = { seed: 42, blocksPerPage: 12, force: false, printPath: false }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    const next = () => (i + 1 < argv.length ? argv[++i] : fail(`${a} requires a value`))
    switch (a) {
      case '--profile': opts.profile = next(); break
      case '--out': opts.out = next(); break
      case '--seed': opts.seed = parseIntArg(a, next(), 0); break
      case '--blocks-per-page': opts.blocksPerPage = parseIntArg(a, next(), 1); break
      case '--pages': opts.pages = parseIntArg(a, next(), HUB_COUNT + 4); break
      case '--force': opts.force = true; break
      case '--print-path': opts.printPath = true; break
      case '-h': case '--help':
        process.stdout.write('Usage: gen-bench-graph.mjs --profile <1k|5k|10k|50k|100k|adversarial> [--out dir] [--seed n] [--blocks-per-page n] [--pages n] [--force] [--print-path]\n')
        process.exit(0)
      // eslint-disable-next-line no-fallthrough
      default: fail(`unknown argument ${a}`)
    }
  }
  if (!opts.profile) fail('--profile is required')
  if (!(opts.profile in PROFILES)) fail(`unknown profile ${opts.profile}`)
  if (opts.profile === 'adversarial') opts.pages = undefined
  return opts
}

// Mulberry32: tiny, fast, deterministic 32-bit PRNG.
function mulberry32 (seed) {
  let a = seed >>> 0
  return () => {
    a = (a + 0x6D2B79F5) >>> 0
    let t = a
    t = Math.imul(t ^ (t >>> 15), t | 1)
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61)
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

const pad = (n, w) => String(n).padStart(w, '0')
const WORDS = ('alpha beta gamma delta epsilon zeta theta lambda sigma omega graph block page query index cache ' +
  'render outline journal note idea draft review meeting project research reference summary latency memory ' +
  'parser vault linked backlink property namespace schedule priority task archive').split(' ')

function makeWriter () {
  const inFlight = new Set()
  let firstError = null
  return {
    async write (file, content) {
      if (firstError) throw firstError
      const p = fsp.writeFile(file, content).catch(e => { firstError ??= e }).finally(() => inFlight.delete(p))
      inFlight.add(p)
      if (inFlight.size >= MAX_IN_FLIGHT) await Promise.race(inFlight)
    },
    async drain () {
      await Promise.all(inFlight)
      if (firstError) throw firstError
    }
  }
}

function journalDate (i) {
  // Walk backward one day at a time from 2026-12-01 (UTC, so no DST drift).
  const d = new Date(Date.UTC(2026, 11, 1) - i * 86400000)
  return { y: d.getUTCFullYear(), m: d.getUTCMonth() + 1, d: d.getUTCDate() }
}
const isoDate = ({ y, m, d }) => `${y}-${pad(m, 2)}-${pad(d, 2)}`
const DOW = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat']

async function generateStandard (out, opts, totalPages) {
  const rng = mulberry32(opts.seed)
  const pick = arr => arr[Math.floor(rng() * arr.length)]
  const journals = Math.round(totalPages * 0.25)
  const namespaces = Math.round(totalPages * 0.15)
  const plain = totalPages - journals - namespaces - HUB_COUNT
  if (plain < 0) fail(`--pages ${totalPages} too small`)

  const hubNames = Array.from({ length: HUB_COUNT }, (_, i) => `hub-${i}`)
  const nsNames = Array.from({ length: namespaces }, (_, i) =>
    `ns-${pad((i % 20) + 1, 2)}/sub-${pad((Math.floor(i / 20) % 10) + 1, 2)}/leaf-${pad(i + 1, 5)}`)
  const plainNames = Array.from({ length: plain }, (_, i) => `page-${pad(i + 1, 6)}`)
  const linkTargets = [...plainNames, ...nsNames]
  const journalDays = Array.from({ length: journals }, (_, i) => journalDate(i))

  // Long-tail links skew toward low indices (power-law-ish) without O(N) sampling.
  const randomLink = () => linkTargets[Math.floor(Math.pow(rng(), 2.5) * linkTargets.length)]
  const counts = { blocks: 0, tasks: 0, priorities: 0, scheduled: 0, blockProperties: 0, tags: 0, pageProperties: 0 }
  const hubRefPages = new Array(HUB_COUNT).fill(0)

  function blockText (hubRefs) {
    let text = Array.from({ length: 4 + Math.floor(rng() * 8) }, () => pick(WORDS)).join(' ')
    if (rng() < 0.05) { text = `${pick(['TODO', 'DOING', 'DONE', 'LATER', 'NOW'])} ${text}`; counts.tasks++ }
    if (rng() < 0.02) {
      const prio = `[#${pick(['A', 'B', 'C'])}]`
      text = /^(TODO|DOING|DONE|LATER|NOW) /.test(text) ? text.replace(' ', ` ${prio} `) : `${prio} ${text}`
      counts.priorities++
    }
    if (rng() < 0.3) text += ` [[${randomLink()}]]`
    if (hubRefs.length) text += ' ' + hubRefs.map(h => `[[${h}]]`).join(' ')
    if (rng() < 0.05) { text += ` #tag-${Math.floor(rng() * 50)}`; counts.tags++ }
    return text
  }

  function pageBody (isPageWithProps, name) {
    const lines = []
    if (isPageWithProps) {
      lines.push(`tags:: tag-${Math.floor(rng() * 50)}`, `alias:: ${name.replace(/\//g, '-')}-alias`, '')
      counts.pageProperties++
    }
    // Zipf: hub-k is referenced by ~10%/(k+1) of pages.
    const hubRefs = hubNames.filter((_, k) => rng() < 0.10 / (k + 1))
    hubRefs.forEach(h => hubRefPages[Number(h.slice(4))]++)
    const hubBlock = Math.floor(rng() * opts.blocksPerPage)
    let depth = 0
    for (let b = 0; b < opts.blocksPerPage; b++) {
      depth = b === 0 ? 0 : Math.min(2, Math.floor(rng() * (depth + 2)))
      const indent = '\t'.repeat(depth)
      lines.push(`${indent}- ${blockText(b === hubBlock ? hubRefs : [])}`)
      const cont = `${indent}  `
      if (rng() < 0.02) {
        const d = journalDate(Math.floor(rng() * 365))
        lines.push(`${cont}${rng() < 0.5 ? 'SCHEDULED' : 'DEADLINE'}: <${isoDate(d)} ${DOW[new Date(Date.UTC(d.y, d.m - 1, d.d)).getUTCDay()]}>`)
        counts.scheduled++
      }
      if (rng() < 0.10) {
        lines.push(`${cont}status:: ${pick(['active', 'paused', 'done'])}`, `${cont}rating:: ${1 + Math.floor(rng() * 5)}`)
        counts.blockProperties++
      }
      counts.blocks++
    }
    return lines.join('\n') + '\n'
  }

  await fsp.mkdir(path.join(out, 'logseq'), { recursive: true })
  await fsp.mkdir(path.join(out, 'journals'), { recursive: true })
  await fsp.mkdir(path.join(out, 'pages'), { recursive: true })
  await fsp.writeFile(path.join(out, 'logseq', 'config.edn'), CONFIG_EDN)

  const w = makeWriter()
  for (const name of hubNames) {
    await w.write(path.join(out, 'pages', `${name}.md`), pageBody(false, name))
  }
  for (const name of [...plainNames, ...nsNames]) {
    await w.write(path.join(out, 'pages', `${name.replace(/\//g, '___')}.md`), pageBody(rng() < 0.05, name))
  }
  for (const d of journalDays) {
    await w.write(path.join(out, 'journals', `${d.y}_${pad(d.m, 2)}_${pad(d.d, 2)}.md`), pageBody(false, isoDate(d)))
  }
  await w.drain()

  return {
    pages: totalPages,
    regularPages: totalPages - journals,
    journals,
    namespacePages: namespaces,
    blocks: counts.blocks,
    hubPageNames: hubNames,
    hubRefPages,
    namespaceSample: nsNames.slice(0, 10),
    journalRange: journals ? { newest: isoDate(journalDays[0]), oldest: isoDate(journalDays[journals - 1]) } : null,
    facets: counts
  }
}

function crc32 (buf) {
  let c = ~0
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i]
    for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (0xEDB88320 & -(c & 1))
  }
  return ~c >>> 0
}

function pngChunk (type, data) {
  const len = Buffer.alloc(4); len.writeUInt32BE(data.length)
  const td = Buffer.concat([Buffer.from(type, 'ascii'), data])
  const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(td))
  return Buffer.concat([len, td, crc])
}

// A valid, incompressible (seeded noise) RGB PNG of roughly `targetBytes`.
function noisePng (rng, targetBytes) {
  const width = 256
  const height = Math.ceil(targetBytes / (width * 3 + 1))
  const raw = Buffer.alloc(height * (width * 3 + 1))
  for (let i = 0; i < raw.length; i++) raw[i] = (i % (width * 3 + 1)) === 0 ? 0 : Math.floor(rng() * 256)
  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(width, 0); ihdr.writeUInt32BE(height, 4)
  ihdr[8] = 8; ihdr[9] = 2 // 8-bit RGB
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', zlib.deflateSync(raw, { level: 0 })),
    pngChunk('IEND', Buffer.alloc(0))
  ])
}

async function generateAdversarial (out, opts) {
  const rng = mulberry32(opts.seed)
  const words = n => Array.from({ length: n }, () => WORDS[Math.floor(rng() * WORDS.length)]).join(' ')
  await fsp.mkdir(path.join(out, 'logseq'), { recursive: true })
  await fsp.mkdir(path.join(out, 'journals'), { recursive: true })
  await fsp.mkdir(path.join(out, 'pages'), { recursive: true })
  await fsp.writeFile(path.join(out, 'logseq', 'config.edn'), CONFIG_EDN)

  const files = {}
  const put = async (name, content) => {
    await fsp.writeFile(path.join(out, 'pages', name), content)
    files[`pages/${name}`] = { bytes: Buffer.byteLength(content), blocks: (content.match(/^\t*- /gm) || []).length }
  }

  // 5,000 nested blocks in one page (depth cycles 0..4).
  const large = []
  for (let i = 0; i < 5000; i++) large.push(`${'\t'.repeat(i % 5)}- block ${i} ${words(6)}`)
  await put('large-5k-blocks.md', large.join('\n') + '\n')

  // ~5 MiB single document.
  const huge = []
  let size = 0
  for (let i = 0; size < 5 * 1024 * 1024; i++) {
    const line = `- paragraph ${i} ${words(40)}`
    huge.push(line)
    size += Buffer.byteLength(line) + 1
  }
  await put('huge-5mb.md', huge.join('\n') + '\n')

  // mldoc heading/quote backtracking regression (logseq/logseq#10556).
  await put('mldoc-backtrack.md', Array(150).fill('****** > backtrack test').join('\n') + '\n')

  // ~200 KB inline base64 image regression (logseq/logseq#9936).
  const b64 = noisePng(rng, 150 * 1024).toString('base64')
  await put('base64-image.md', `- ![noise](data:image/png;base64,${b64})\n`)

  return {
    pages: Object.keys(files).length,
    regularPages: Object.keys(files).length,
    journals: 0,
    namespacePages: 0,
    blocks: Object.values(files).reduce((s, f) => s + f.blocks, 0),
    hubPageNames: [],
    adversarialFiles: files
  }
}

function findRepoRoot (start) {
  for (let dir = path.resolve(start); ; dir = path.dirname(dir)) {
    if (fs.existsSync(path.join(dir, '.git'))) return dir
    if (path.dirname(dir) === dir) return null
  }
}

function isInside (child, parent) {
  const rel = path.relative(parent, child)
  return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel))
}

export async function main (argv = process.argv.slice(2)) {
  const opts = parseArgs(argv)
  const pagesOverride = opts.pages
  const dirName = `${opts.profile}${pagesOverride ? `-p${pagesOverride}` : ''}-v${GENERATOR_VERSION}-seed${opts.seed}`
  const cacheRoot = process.env.LOGSEQ_BENCH_CACHE_DIR || path.join(os.homedir(), '.cache', 'logseq-og-bench')
  const out = path.resolve(opts.out || path.join(cacheRoot, dirName))
  const say = msg => (opts.printPath ? process.stderr : process.stdout).write(msg + '\n')
  const key = {
    generatorVersion: GENERATOR_VERSION,
    profile: opts.profile,
    seed: opts.seed,
    blocksPerPage: opts.blocksPerPage,
    pagesOverride: pagesOverride ?? null
  }

  const manifestPath = path.join(out, MANIFEST)
  let existing = null
  try { existing = JSON.parse(fs.readFileSync(manifestPath, 'utf8')) } catch {}
  if (existing && !opts.force && Object.keys(key).every(k => existing[k] === key[k])) {
    if (opts.printPath) process.stdout.write(out + '\n')
    else say(`cached: ${out}`)
    return out
  }

  const repoRoot = findRepoRoot(process.cwd())
  if (repoRoot && isInside(out, repoRoot)) fail(`refusing to write a generated graph inside the git checkout ${repoRoot}`)

  if (existing) {
    // Our own stale/forced fixture: clear generated subtrees before regenerating.
    await fsp.rm(manifestPath, { force: true })
    for (const sub of ['logseq', 'journals', 'pages']) await fsp.rm(path.join(out, sub), { recursive: true, force: true })
  } else if (fs.existsSync(out) && fs.readdirSync(out).length > 0 && !opts.force) {
    fail(`${out} is non-empty and has no ${MANIFEST}; pass --force to write into it anyway`)
  }

  const started = Date.now()
  const totalPages = pagesOverride ?? PROFILES[opts.profile]
  const stats = opts.profile === 'adversarial'
    ? await generateAdversarial(out, opts)
    : await generateStandard(out, opts, totalPages)

  // Written last, so an interrupted run is never mistaken for a cache hit.
  // No timestamps: the manifest is byte-identical for identical inputs.
  await fsp.writeFile(manifestPath, JSON.stringify({ ...key, ...stats }, null, 2) + '\n')
  say(`generated ${opts.profile} (${stats.pages} pages, ${stats.blocks} blocks) in ${Date.now() - started} ms: ${out}`)
  if (opts.printPath) process.stdout.write(out + '\n')
  return out
}

const invokedDirectly = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)
if (invokedDirectly) {
  main().catch(e => {
    process.stderr.write(`gen-bench-graph: ${e.stack || e}\n`)
    process.exit(1)
  })
}
