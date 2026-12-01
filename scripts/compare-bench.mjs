#!/usr/bin/env node
/**
 * BENCH-03: compare two benchmark JSON files (shared schemaVersion 1) and
 * print a GitHub-Flavored Markdown table of deltas.
 *
 * Usage:
 *   node scripts/compare-bench.mjs <base.json> <head.json> \
 *     [--fail-on-regression <pct>] [--markdown]
 *
 * Exit codes: 0 ok, 1 regression over threshold, 2 usage / input error.
 * Zero external dependencies.
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

export const NOISE_FLOOR_MS = 0.5
const MS_FIELDS = ['p50', 'p95', 'heapUsedMb']
const GATED_FIELDS = new Set(['p50', 'heapUsedMb'])

export function parseArgs (argv) {
  const opts = { files: [], failOnRegression: null, markdown: false }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--markdown') opts.markdown = true
    else if (a === '--fail-on-regression') {
      const v = Number(argv[++i])
      if (!Number.isFinite(v) || v < 0) throw new Error('--fail-on-regression expects a non-negative number')
      opts.failOnRegression = v
    } else if (a.startsWith('--')) throw new Error(`Unknown flag: ${a}`)
    else opts.files.push(a)
  }
  if (opts.files.length !== 2) throw new Error('Expected exactly two files: <base.json> <head.json>')
  return opts
}

/** Returns { errors, warnings } for header compatibility. */
export function validatePair (base, head) {
  const errors = []
  const warnings = []
  for (const [name, r] of [['base', base], ['head', head]]) {
    if (!r || typeof r !== 'object' || typeof r.metrics !== 'object' || r.metrics === null) {
      errors.push(`${name}: missing "metrics" object`)
    }
  }
  if (base?.schemaVersion !== head?.schemaVersion) {
    errors.push(`schemaVersion mismatch: base=${base?.schemaVersion} head=${head?.schemaVersion}`)
  }
  for (const k of ['runner', 'profile']) {
    if (base?.[k] !== head?.[k]) warnings.push(`${k} differs: base=${base?.[k]} head=${head?.[k]} — results are NOT comparable`)
  }
  return { errors, warnings }
}

function fieldsFor (m) {
  return m.unit === 'count' ? ['value'] : MS_FIELDS
}

/**
 * Compare two reports. Each row: { metric, field, unit, base, head, deltaPct,
 * absDelta, speedup, regression (boolean, gated fields beyond threshold) }.
 */
export function compareReports (base, head, { failOnRegression = null } = {}) {
  const rows = []
  const baseM = base.metrics || {}
  const headM = head.metrics || {}
  const removed = Object.keys(baseM).filter(k => !(k in headM)).sort()
  const added = Object.keys(headM).filter(k => !(k in baseM)).sort()
  for (const metric of Object.keys(baseM).filter(k => k in headM)) {
    const b = baseM[metric]
    const h = headM[metric]
    for (const field of fieldsFor(b)) {
      const bv = b[field]
      const hv = h[field]
      if (typeof bv !== 'number' || typeof hv !== 'number') continue
      const absDelta = hv - bv
      const deltaPct = bv === 0 ? (hv === 0 ? 0 : Infinity) : (absDelta / bv) * 100
      const speedup = bv > 0 && hv > 0 ? bv / hv : null
      // Noise floor only applies to time fields (ms); heap/count deltas are real.
      const isNoise = b.unit === 'ms' && field !== 'heapUsedMb' && Math.abs(absDelta) < NOISE_FLOOR_MS
      const regression = failOnRegression != null && GATED_FIELDS.has(field) &&
        !isNoise && deltaPct > failOnRegression
      rows.push({ metric, field, unit: field === 'heapUsedMb' ? 'MB' : b.unit, base: bv, head: hv, deltaPct, absDelta, speedup, isNoise, regression })
    }
  }
  // Largest magnitude change first (improvements and regressions alike).
  rows.sort((x, y) => Math.abs(y.deltaPct) - Math.abs(x.deltaPct) || x.metric.localeCompare(y.metric))
  return { rows, added, removed, regressions: rows.filter(r => r.regression) }
}

const fmtNum = n => (Number.isInteger(n) ? String(n) : n.toFixed(2))
function fmtPct (p) {
  if (!Number.isFinite(p)) return p > 0 ? '+∞%' : '-∞%'
  return `${p > 0 ? '+' : ''}${p.toFixed(1)}%`
}
function fmtSpeedup (s) {
  if (s == null) return '—'
  if (Math.abs(s - 1) < 0.005) return '1.00x (same)'
  return s > 1 ? `${s.toFixed(2)}x faster` : `${(1 / s).toFixed(2)}x slower`
}

export function renderMarkdown (base, head, result, warnings = []) {
  const id = r => `\`${r.branch ?? '?'}\` @ \`${r.commit ?? '?'}\``
  const out = []
  out.push('## Benchmark comparison', '')
  out.push(`- **Base:** ${id(base)}`)
  out.push(`- **Head:** ${id(head)}`)
  out.push(`- **Runner / profile:** ${head.runner ?? '?'} / ${head.profile ?? '?'}`)
  for (const w of warnings) out.push(`- ⚠️ **WARNING:** ${w}`)
  out.push('')
  out.push('| Metric | Field | Base | Head | Δ % | Speedup | Status |')
  out.push('|---|---|---:|---:|---:|---:|---|')
  for (const r of result.rows) {
    let status = '➖ unchanged'
    if (r.regression) status = '❌ regression'
    else if (r.isNoise) status = '➖ noise'
    else if (r.deltaPct < 0) status = '✅ improved'
    else if (r.deltaPct > 0) status = '⚠️ worse'
    const label = r.unit === 'count' ? '—' : fmtSpeedup(r.speedup)
    out.push(`| \`${r.metric}\` | ${r.field} | ${fmtNum(r.base)} ${r.unit} | ${fmtNum(r.head)} ${r.unit} | ${fmtPct(r.deltaPct)} | ${label} | ${status} |`)
  }
  if (result.added.length) out.push('', `**Added metrics (head only):** ${result.added.map(m => `\`${m}\``).join(', ')}`)
  if (result.removed.length) out.push('', `**Removed metrics (base only):** ${result.removed.map(m => `\`${m}\``).join(', ')}`)
  return out.join('\n') + '\n'
}

export function main (argv, { stdout = process.stdout, stderr = process.stderr } = {}) {
  let opts, base, head
  try {
    opts = parseArgs(argv)
    ;[base, head] = opts.files.map(f => JSON.parse(fs.readFileSync(path.resolve(f), 'utf8')))
  } catch (e) {
    stderr.write(`compare-bench: ${e.message}\nUsage: node scripts/compare-bench.mjs <base.json> <head.json> [--fail-on-regression <pct>] [--markdown]\n`)
    return 2
  }
  const { errors, warnings } = validatePair(base, head)
  if (errors.length) {
    stderr.write(errors.map(e => `compare-bench: ERROR: ${e}\n`).join(''))
    return 2
  }
  for (const w of warnings) stderr.write(`compare-bench: WARNING: ${w}\n`)
  const result = compareReports(base, head, { failOnRegression: opts.failOnRegression })
  // Markdown is the only output format; --markdown is accepted for explicitness.
  stdout.write(renderMarkdown(base, head, result, warnings))
  if (result.regressions.length) {
    stderr.write(`compare-bench: ${result.regressions.length} regression(s) exceed ${opts.failOnRegression}%:\n` +
      result.regressions.map(r => `  ${r.metric} ${r.field}: ${fmtPct(r.deltaPct)}\n`).join(''))
    return 1
  }
  return 0
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  process.exitCode = main(process.argv.slice(2))
}
