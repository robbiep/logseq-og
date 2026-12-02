/**
 * T2-07: FTS5 candidate lookup for "Unlinked References"
 * (src/electron/electron/search_unlinked.js).
 *
 * Runs under bare `node --test` against a real FTS5 table created with
 * `node:sqlite` using the same `blocks` / `blocks_fts` schema and triggers as
 * src/electron/electron/search.cljs. The renderer verifies candidates with the
 * regex below (a copy of `frontend.db.model/pattern`), so the property checked
 * here is: FTS5 candidates are a superset of the regex matches, and the
 * escaping never produces an FTS5 syntax error.
 */
import { describe, test, before } from 'node:test'
import assert from 'node:assert/strict'
import { DatabaseSync } from 'node:sqlite'

import {
  UNLINKED_CANDIDATE_LIMIT,
  ftsPhrase,
  unsupportedTermReason,
  buildUnlinkedMatchQuery,
  searchUnlinkedCandidates,
} from '../../src/electron/electron/search_unlinked.js'

// frontend.util/search-normalize without accent removal
const normalize = (s) => s.toLowerCase().normalize('NFKC')

// frontend.db.model/pattern + util/regex-escape
const regexEscape = (s) => s.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&')
const pattern = (name) =>
  new RegExp('(^|[^\\[#0-9a-zA-Z]|((^|[^\\[])\\[))' + regexEscape(name) + '($|[^0-9a-zA-Z])', 'i')

function createSearchDb () {
  const db = new DatabaseSync(':memory:')
  db.exec(`CREATE TABLE IF NOT EXISTS blocks (
             id INTEGER PRIMARY KEY,
             uuid TEXT NOT NULL,
             content TEXT NOT NULL,
             page INTEGER);
           CREATE VIRTUAL TABLE IF NOT EXISTS blocks_fts USING fts5(uuid, content, page);
           CREATE TRIGGER IF NOT EXISTS blocks_ai AFTER INSERT ON blocks
           BEGIN
             INSERT INTO blocks_fts (rowid, uuid, content, page)
             VALUES (new.id, new.uuid, new.content, new.page);
           END;`)
  return db
}

function insertBlocks (db, blocks) {
  const insert = db.prepare('INSERT INTO blocks (id, uuid, content, page) VALUES (?, ?, ?, ?)')
  for (const { id, content, page } of blocks) {
    insert.run(id, `uuid-${id}`, normalize(content), page)
  }
}

const OTHER_PAGE = 1
const SELF_PAGE = 2

const CORPUS = [
  'plain foo mention',
  'linked [[foo]] only',
  'tagged #foo only',
  'Foo in another case',
  'foobar is a different word',
  'myfoo too',
  'foo-bar the dashed page',
  'foo bar with a space',
  'a/b is a namespace',
  'a b c d',
  'I like C++ a lot',
  'c is a letter',
  'say "quoted" here',
  'NOT is a page name',
  'not lowercase either',
  'AND OR NEAR operators',
  'email me at x:y',
  'star*name here',
  'café au lait',
  'cafe without accent',
  'unrelated block',
]

describe('ftsPhrase', () => {
  test('wraps in double quotes and doubles embedded quotes', () => {
    assert.equal(ftsPhrase('foo'), '"foo"')
    assert.equal(ftsPhrase('foo"bar'), '"foo""bar"')
    assert.equal(ftsPhrase('"quoted"'), '"""quoted"""')
  })
})

describe('unsupportedTermReason', () => {
  test('accepts terms with letters or digits, including punctuation and operators', () => {
    for (const t of ['foo', 'c++', 'foo-bar', 'a/b', '"quoted"', 'not', 'and', 'x:y', '2024', 'café']) {
      assert.equal(unsupportedTermReason(t), null, t)
    }
  })

  test('rejects blank and punctuation-only terms', () => {
    assert.equal(unsupportedTermReason(''), 'blank-term')
    assert.equal(unsupportedTermReason('   '), 'blank-term')
    assert.equal(unsupportedTermReason(null), 'blank-term')
    assert.equal(unsupportedTermReason('++'), 'no-token-chars')
    assert.equal(unsupportedTermReason('---'), 'no-token-chars')
    assert.equal(unsupportedTermReason('🚀'), 'no-token-chars')
  })

  test('rejects scripts unicode61 does not segment into words', () => {
    for (const t of ['中文', '日本語', 'カタカナ', 'ひらがな', '한국어', 'ภาษาไทย', 'logseq 笔记']) {
      assert.equal(unsupportedTermReason(t), 'unsegmented-script', t)
    }
  })
})

describe('buildUnlinkedMatchQuery', () => {
  test('ORs one quoted phrase per distinct term', () => {
    assert.deepEqual(buildUnlinkedMatchQuery(['foo', 'bar', 'foo']), { match: '"foo" OR "bar"' })
  })

  test('falls back when any term is unsupported or there are no terms', () => {
    assert.equal(buildUnlinkedMatchQuery([]).fallback, true)
    assert.equal(buildUnlinkedMatchQuery(undefined).fallback, true)
    assert.deepEqual(buildUnlinkedMatchQuery(['foo', '中文']), { fallback: true, reason: 'unsegmented-script' })
  })
})

describe('searchUnlinkedCandidates', () => {
  let db
  before(() => {
    db = createSearchDb()
    insertBlocks(db, CORPUS.map((content, i) => ({ id: 100 + i, content, page: OTHER_PAGE })))
    insertBlocks(db, [{ id: 500, content: 'foo on its own page', page: SELF_PAGE }])
  })

  const run = (terms, extra = {}) =>
    searchUnlinkedCandidates(db, terms.map(normalize), SELF_PAGE, extra.limit)

  const regexMatches = (terms) =>
    CORPUS.map((content, i) => ({ id: 100 + i, content }))
      .filter(({ content }) => terms.some((t) => pattern(t).test(content)))
      .map(({ id }) => id)

  const PAGE_NAMES = [
    ['foo'], ['Foo'], ['foo-bar'], ['foo bar'], ['a/b'], ['c++'], ['"quoted"'], ['NOT'], ['not'],
    ['AND'], ['OR'], ['NEAR'], ['x:y'], ['star*name'], ['café'], ['cafe'], ['(foo)'], ['foo', 'NOT'],
    ['nothing-matches-this'],
  ]

  for (const terms of PAGE_NAMES) {
    test(`candidates are a superset of regex matches for ${JSON.stringify(terms)}`, () => {
      const result = run(terms)
      assert.equal(result.fallback, undefined, JSON.stringify(result))
      const candidates = new Set(result.eids)
      for (const id of regexMatches(terms)) {
        assert.ok(candidates.has(id), `missing ${id}: ${CORPUS[id - 100]}`)
      }
    })
  }

  test('narrows the candidate set (does not return the whole table)', () => {
    const { eids } = run(['foo'])
    assert.ok(eids.length < CORPUS.length / 2, `too many candidates: ${eids.length}`)
    assert.ok(!eids.includes(100 + CORPUS.indexOf('unrelated block')))
  })

  test('excludes blocks of the page itself, and returns ids ascending', () => {
    const { eids } = run(['foo'])
    assert.ok(!eids.includes(500))
    assert.deepEqual([...eids].sort((a, b) => a - b), eids)
    const withoutExclusion = searchUnlinkedCandidates(db, ['foo'])
    assert.ok(withoutExclusion.eids.includes(500))
  })

  test('never throws on FTS5 syntax characters', () => {
    for (const t of ['"', '""foo', 'foo"', 'a AND', 'OR b', 'NEAR(a b)', '^foo', 'col:val', 'a*', '(', ')', '{a}', '-x', '+y']) {
      const result = run([t])
      assert.notEqual(result.reason, 'error', `${t}: ${result.error}`)
    }
  })

  test('falls back on CJK terms', () => {
    assert.deepEqual(run(['中文']), { fallback: true, reason: 'unsegmented-script' })
  })

  test('falls back when the candidate cap is exceeded', () => {
    assert.deepEqual(run(['a'], { limit: 1 }), { fallback: true, reason: 'limit' })
    assert.equal(run(['a'], { limit: 50 }).fallback, undefined)
    assert.ok(UNLINKED_CANDIDATE_LIMIT >= 1000)
  })

  test('falls back without a database or with an empty index', () => {
    assert.deepEqual(searchUnlinkedCandidates(null, ['foo']), { fallback: true, reason: 'no-search-db' })
    assert.deepEqual(searchUnlinkedCandidates(createSearchDb(), ['foo']), { fallback: true, reason: 'empty-index' })
  })

  test('reports SQLite errors as a fallback instead of throwing', () => {
    const broken = new DatabaseSync(':memory:')
    const result = searchUnlinkedCandidates(broken, ['foo'])
    assert.equal(result.fallback, true)
    assert.equal(result.reason, 'error')
  })
})
