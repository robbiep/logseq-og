/**
 * Unit suite for scripts/compare-bench.mjs (BENCH-03). Pure `node --test`.
 */
import { describe, test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

import { compareReports, validatePair, renderMarkdown, parseArgs } from '../../scripts/compare-bench.mjs'

const SCRIPT = fileURLToPath(new URL('../../scripts/compare-bench.mjs', import.meta.url))

const report = (metrics, extra = {}) => ({
  schemaVersion: 1,
  commit: 'abc1234',
  branch: 'logseq-og-fast',
  runner: 'node',
  profile: '5k',
  metrics,
  ...extra
})
const ms = (p50, p95 = p50, heapUsedMb = 100) => ({ unit: 'ms', iterations: 20, p50, p95, max: p95, heapUsedMb, rssMb: 200 })
const row = (res, metric, field) => res.rows.find(r => r.metric === metric && r.field === field)

describe('compareReports', () => {
  test('improvement: negative delta and speedup factor', () => {
    const res = compareReports(report({ q: ms(124, 130) }), report({ q: ms(10, 13) }), { failOnRegression: 15 })
    const r = row(res, 'q', 'p50')
    assert.ok(r.deltaPct < 0)
    assert.equal(r.speedup.toFixed(1), '12.4')
    assert.equal(res.regressions.length, 0)
  })

  test('regression beyond threshold on p50 is flagged', () => {
    const res = compareReports(report({ q: ms(40) }), report({ q: ms(50) }), { failOnRegression: 15 })
    assert.equal(row(res, 'q', 'p50').deltaPct, 25)
    assert.ok(res.regressions.some(r => r.field === 'p50'))
  })

  test('regression within threshold is not flagged', () => {
    const res = compareReports(report({ q: ms(40) }), report({ q: ms(44) }), { failOnRegression: 15 })
    assert.equal(res.regressions.length, 0)
  })

  test('p95 regression alone does not gate', () => {
    const res = compareReports(report({ q: ms(40, 40) }), report({ q: ms(40, 80) }), { failOnRegression: 15 })
    assert.equal(res.regressions.length, 0)
  })

  test('heapUsedMb regression gates', () => {
    const res = compareReports(report({ q: ms(40, 40, 100) }), report({ q: ms(40, 40, 200) }), { failOnRegression: 15 })
    assert.deepEqual(res.regressions.map(r => r.field), ['heapUsedMb'])
  })

  test('sub-0.5ms absolute delta is noise even if % is large', () => {
    const res = compareReports(report({ q: ms(0.2) }), report({ q: ms(0.6) }), { failOnRegression: 15 })
    const r = row(res, 'q', 'p50')
    assert.equal(r.isNoise, true)
    assert.equal(res.regressions.length, 0)
  })

  test('count metrics compare value', () => {
    const res = compareReports(
      report({ c: { unit: 'count', value: 10 } }),
      report({ c: { unit: 'count', value: 0 } }))
    assert.equal(row(res, 'c', 'value').deltaPct, -100)
  })

  test('missing and added metrics are reported, not compared', () => {
    const res = compareReports(report({ a: ms(1), gone: ms(5) }), report({ a: ms(1), fresh: ms(5) }))
    assert.deepEqual(res.removed, ['gone'])
    assert.deepEqual(res.added, ['fresh'])
    assert.ok(res.rows.every(r => r.metric === 'a'))
  })

  test('rows sorted by largest absolute % change', () => {
    const res = compareReports(report({ small: ms(100), big: ms(100) }), report({ small: ms(105), big: ms(10) }))
    assert.equal(res.rows[0].metric, 'big')
  })
})

describe('validatePair / parseArgs / render', () => {
  test('schemaVersion mismatch is an error; profile/runner mismatch warns', () => {
    const v = validatePair(report({}), report({}, { schemaVersion: 2, profile: '10k', runner: 'electron' }))
    assert.equal(v.errors.length, 1)
    assert.equal(v.warnings.length, 2)
  })

  test('parseArgs rejects bad input', () => {
    assert.throws(() => parseArgs(['a.json']))
    assert.throws(() => parseArgs(['a', 'b', '--fail-on-regression', 'x']))
    assert.deepEqual(parseArgs(['a', 'b', '--fail-on-regression', '15', '--markdown']),
      { files: ['a', 'b'], failOnRegression: 15, markdown: true })
  })

  test('markdown has header with SHAs and table', () => {
    const base = report({ q: ms(124) })
    const head = report({ q: ms(10) }, { commit: 'def5678', branch: 'perf/x' })
    const md = renderMarkdown(base, head, compareReports(base, head))
    assert.match(md, /`logseq-og-fast` @ `abc1234`/)
    assert.match(md, /`perf\/x` @ `def5678`/)
    assert.match(md, /\| Metric \| Field \|/)
    assert.match(md, /12\.40x faster/)
    assert.match(md, /-91\.9%/)
  })
})

describe('CLI exit codes', () => {
  let dir
  const write = (name, obj) => { const p = path.join(dir, name); fs.writeFileSync(p, JSON.stringify(obj)); return p }
  const run = (...args) => spawnSync(process.execPath, [SCRIPT, ...args], { encoding: 'utf8' })
  before(() => { dir = fs.mkdtempSync(path.join(os.tmpdir(), 'compare-bench-')) })
  after(() => fs.rmSync(dir, { recursive: true, force: true }))

  test('exit 0 on improvement and noise', () => {
    const b = write('b.json', report({ q: ms(100), n: ms(0.1) }))
    const h = write('h.json', report({ q: ms(50), n: ms(0.4) }))
    const r = run(b, h, '--fail-on-regression', '15')
    assert.equal(r.status, 0, r.stderr)
    assert.match(r.stdout, /\| `q` \| p50 \|/)
  })

  test('exit 1 on >15% regression', () => {
    const b = write('b.json', report({ q: ms(100) }))
    const h = write('h.json', report({ q: ms(120) }))
    assert.equal(run(b, h, '--fail-on-regression', '15').status, 1)
    assert.equal(run(b, h).status, 0)
  })

  test('exit 2 on bad usage or schema mismatch', () => {
    const b = write('b.json', report({}))
    const h = write('h.json', report({}, { schemaVersion: 2 }))
    assert.equal(run(b).status, 2)
    assert.equal(run(b, h).status, 2)
  })
})
