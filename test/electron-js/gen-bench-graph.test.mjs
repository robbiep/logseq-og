/**
 * Unit suite for scripts/gen-bench-graph.mjs (BENCH-01).
 *
 * Runs the generator as a CLI (like agents and BENCH-02/04 will) into
 * throwaway temp directories -- never the shared ~/.cache fixture.
 */
import { describe, test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const SCRIPT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../scripts/gen-bench-graph.mjs')

let tmp
before(() => { tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'gen-bench-graph-')) })
after(() => { fs.rmSync(tmp, { recursive: true, force: true }) })

function gen (...args) {
  const r = spawnSync(process.execPath, [SCRIPT, ...args], {
    encoding: 'utf8',
    env: { ...process.env, LOGSEQ_BENCH_CACHE_DIR: path.join(tmp, 'cache') }
  })
  return r
}

function listFiles (dir) {
  const out = []
  const walk = d => {
    for (const e of fs.readdirSync(d, { withFileTypes: true })) {
      const p = path.join(d, e.name)
      e.isDirectory() ? walk(p) : out.push(path.relative(dir, p))
    }
  }
  walk(dir)
  return out.sort()
}

const readManifest = dir => JSON.parse(fs.readFileSync(path.join(dir, '.bench-manifest.json'), 'utf8'))

describe('standard profile', () => {
  test('same seed produces byte-identical vaults', () => {
    const a = path.join(tmp, 'a')
    const b = path.join(tmp, 'b')
    assert.equal(gen('--profile', '1k', '--pages', '50', '--seed', '42', '--out', a).status, 0)
    assert.equal(gen('--profile', '1k', '--pages', '50', '--seed', '42', '--out', b).status, 0)
    const files = listFiles(a)
    assert.deepEqual(files, listFiles(b))
    for (const f of files) {
      assert.ok(fs.readFileSync(path.join(a, f)).equals(fs.readFileSync(path.join(b, f))), `${f} differs`)
    }
  })

  test('different seed produces different content', () => {
    const a = path.join(tmp, 'a')
    const c = path.join(tmp, 'c')
    assert.equal(gen('--profile', '1k', '--pages', '50', '--seed', '7', '--out', c).status, 0)
    assert.notEqual(fs.readFileSync(path.join(a, 'pages', 'hub-0.md'), 'utf8'),
      fs.readFileSync(path.join(c, 'pages', 'hub-0.md'), 'utf8'))
  })

  test('manifest matches the files on disk', () => {
    const a = path.join(tmp, 'a')
    const m = readManifest(a)
    assert.equal(m.generatorVersion, 1)
    assert.equal(m.profile, '1k')
    assert.equal(m.seed, 42)
    assert.equal(m.blocksPerPage, 12)
    assert.equal(m.pages, 50)
    assert.deepEqual(m.hubPageNames, Array.from({ length: 10 }, (_, i) => `hub-${i}`))

    const journals = fs.readdirSync(path.join(a, 'journals'))
    const pages = fs.readdirSync(path.join(a, 'pages'))
    assert.equal(journals.length, m.journals)
    assert.equal(pages.length, m.regularPages)
    assert.equal(journals.length + pages.length, m.pages)
    assert.ok(journals.every(f => /^\d{4}_\d{2}_\d{2}\.md$/.test(f)))
    assert.ok(journals.includes('2026_12_01.md'))
    for (const h of m.hubPageNames) assert.ok(pages.includes(`${h}.md`))
    for (const ns of m.namespaceSample) assert.ok(pages.includes(`${ns.replace(/\//g, '___')}.md`), ns)
    assert.equal(pages.filter(f => f.includes('___')).length, m.namespacePages)

    let blocks = 0
    for (const f of [...journals.map(j => `journals/${j}`), ...pages.map(p => `pages/${p}`)]) {
      blocks += (fs.readFileSync(path.join(a, f), 'utf8').match(/^\t*- /gm) || []).length
    }
    assert.equal(blocks, m.blocks)
    assert.match(fs.readFileSync(path.join(a, 'logseq', 'config.edn'), 'utf8'), /:file\/name-format :triple-lowbar/)
  })

  test('second run is a cache hit and does not rewrite files', () => {
    const r1 = gen('--profile', '1k', '--pages', '50', '--print-path')
    assert.equal(r1.status, 0, r1.stderr)
    const dir = r1.stdout.trim()
    assert.equal(dir, path.join(tmp, 'cache', '1k-p50-v1-seed42'))
    const marker = path.join(dir, 'pages', 'hub-0.md')
    const old = new Date(2000, 0, 1)
    fs.utimesSync(marker, old, old)

    const r2 = gen('--profile', '1k', '--pages', '50', '--print-path')
    assert.equal(r2.status, 0)
    assert.equal(r2.stdout.trim(), dir)
    assert.equal(fs.statSync(marker).mtime.getTime(), old.getTime())

    assert.equal(gen('--profile', '1k', '--pages', '50', '--force').status, 0)
    assert.notEqual(fs.statSync(marker).mtime.getTime(), old.getTime())
  })

  test('refuses a non-empty directory it did not generate', () => {
    const d = path.join(tmp, 'foreign')
    fs.mkdirSync(d)
    fs.writeFileSync(path.join(d, 'keep.txt'), 'x')
    assert.equal(gen('--profile', '1k', '--pages', '50', '--out', d).status, 2)
    assert.ok(fs.existsSync(path.join(d, 'keep.txt')))
  })

  test('rejects bad arguments', () => {
    assert.equal(gen().status, 2)
    assert.equal(gen('--profile', '7k').status, 2)
    assert.equal(gen('--profile', '1k', '--seed', 'abc').status, 2)
  })
})

describe('adversarial profile', () => {
  test('writes all four regression fixtures', () => {
    const d = path.join(tmp, 'adv')
    const r = gen('--profile', 'adversarial', '--out', d)
    assert.equal(r.status, 0, r.stderr)
    const p = f => path.join(d, 'pages', f)

    const large = fs.readFileSync(p('large-5k-blocks.md'), 'utf8')
    assert.equal(large.match(/^\t*- /gm).length, 5000)
    assert.ok(large.includes('\n\t\t- '))

    assert.ok(fs.statSync(p('huge-5mb.md')).size >= 5 * 1024 * 1024)

    const lines = fs.readFileSync(p('mldoc-backtrack.md'), 'utf8').trimEnd().split('\n')
    assert.equal(lines.length, 150)
    assert.ok(lines.every(l => l === '****** > backtrack test'))

    const img = fs.readFileSync(p('base64-image.md'), 'utf8')
    const m = img.match(/data:image\/png;base64,([A-Za-z0-9+/=]+)\)/)
    assert.ok(m)
    assert.ok(m[1].length > 190 * 1024 && m[1].length < 260 * 1024, `base64 length ${m[1].length}`)
    assert.ok(Buffer.from(m[1], 'base64').subarray(1, 4).equals(Buffer.from('PNG')))

    const manifest = readManifest(d)
    assert.equal(manifest.profile, 'adversarial')
    assert.deepEqual(Object.keys(manifest.adversarialFiles).sort(),
      ['pages/base64-image.md', 'pages/huge-5mb.md', 'pages/large-5k-blocks.md', 'pages/mldoc-backtrack.md'])
  })
})
