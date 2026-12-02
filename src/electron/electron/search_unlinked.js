// T2-07: candidate lookup for a page's "Unlinked References" via the existing
// `blocks_fts` FTS5 index (see src/electron/electron/search.cljs).
//
// The renderer used to scan every `:block/content` datom in the graph and run
// `drawer/remove-logbook` + one regex per page name/alias on each of them. Here we
// ask FTS5 for a *superset* of the blocks that can possibly match, and the
// renderer then runs the exact same regex verification
// (`frontend.db.model/filter-unlinked-block-ids`) over just those candidates, so
// no false positives can be introduced by this step.
//
// Whenever FTS5 cannot reliably produce a superset we answer `{fallback: true}`
// and the renderer does the old full scan:
//   - a term with no letter/number at all (FTS5 would get an empty phrase),
//   - a term containing a script that unicode61 does not segment into words
//     (CJK, kana, Hangul, Thai, Lao, Khmer, Myanmar, Tibetan): these are written
//     without spaces or with attached particles, so the page name is usually a
//     substring of a larger token and a phrase query would miss it,
//   - the index has no rows at all (never built / being rebuilt),
//   - more candidates than `limit` (the result would be truncated),
//   - any SQLite error.
//
// The module is pure (it takes the database handle as an argument) so that it
// can be exercised under bare `node --test` with `node:sqlite`
// (test/electron-js/search-unlinked.test.mjs). better-sqlite3 and node:sqlite
// share the `prepare(sql).all(...params)` API used here.
//
// Arguments are positional and the result is read from CLJS through `^js`
// property access (which makes shadow-cljs emit externs), so the contract
// survives the `:advanced` release build of the Electron main process.

export const UNLINKED_CANDIDATE_LIMIT = 2000

// Built with `new RegExp` so the Closure compiler never has to parse or
// transpile the unicode property escapes.
const TOKEN_CHAR_RE = new RegExp('[\\p{L}\\p{N}]', 'u')
const UNSEGMENTED_SCRIPT_RE = new RegExp(
  '[\\p{Script=Han}\\p{Script=Hiragana}\\p{Script=Katakana}\\p{Script=Hangul}' +
    '\\p{Script=Thai}\\p{Script=Lao}\\p{Script=Khmer}\\p{Script=Myanmar}\\p{Script=Tibetan}]',
  'u'
)

/**
 * Quote `term` as a single FTS5 string/phrase. Inside an FTS5 string the only
 * special character is `"`, which is escaped by doubling it. Everything else
 * (`-`, `:`, `/`, `*`, `(`, `^`, `AND`, `OR`, `NOT`, `NEAR`, ...) is then plain
 * text handed to the tokenizer, so this can never produce a syntax error.
 */
export function ftsPhrase (term) {
  return '"' + String(term).replace(/"/g, '""') + '"'
}

/**
 * Why `term` cannot be looked up with an FTS5 phrase query, or null when it can.
 */
export function unsupportedTermReason (term) {
  if (typeof term !== 'string' || term.trim() === '') return 'blank-term'
  if (!TOKEN_CHAR_RE.test(term)) return 'no-token-chars'
  if (UNSEGMENTED_SCRIPT_RE.test(term)) return 'unsegmented-script'
  return null
}

/**
 * Build the FTS5 MATCH expression for a set of already search-normalized terms
 * (page name + aliases): `"t1" OR "t2" ...`.
 *
 * Returns `{match}` or `{fallback: true, reason}`.
 */
export function buildUnlinkedMatchQuery (terms) {
  const list = Array.from(terms || [])
  if (list.length === 0) return { fallback: true, reason: 'no-terms' }
  const seen = new Set()
  const phrases = []
  for (const term of list) {
    const reason = unsupportedTermReason(term)
    if (reason) return { fallback: true, reason }
    if (seen.has(term)) continue
    seen.add(term)
    phrases.push(ftsPhrase(term))
  }
  return { match: phrases.join(' OR ') }
}

/**
 * Query `blocks_fts` for candidate block ids (`rowid` = DataScript `:db/id`).
 *
 * @param db              better-sqlite3 / node:sqlite database handle
 * @param terms           search-normalized page name and aliases
 * @param excludePageId   page whose own blocks are skipped (optional)
 * @param limit           safety cap; exceeding it answers `fallback`
 * @returns {{eids: number[]} | {fallback: true, reason: string}}
 */
export function searchUnlinkedCandidates (db, terms, excludePageId, limit) {
  if (!db) return { fallback: true, reason: 'no-search-db' }
  const plan = buildUnlinkedMatchQuery(terms)
  if (plan.fallback) return plan
  const cap = Number.isInteger(limit) && limit > 0 ? limit : UNLINKED_CANDIDATE_LIMIT
  try {
    const anyRow = db.prepare('SELECT 1 AS one FROM blocks LIMIT 1').all()
    if (anyRow.length === 0) return { fallback: true, reason: 'empty-index' }

    const excludePage = Number.isInteger(excludePageId)
    const sql =
      'SELECT rowid FROM blocks_fts WHERE content MATCH ?' +
      (excludePage ? ' AND (page IS NULL OR page != ?)' : '') +
      ' LIMIT ?'
    const params = excludePage ? [plan.match, excludePageId, cap + 1] : [plan.match, cap + 1]
    const rows = db.prepare(sql).all(...params)
    if (rows.length > cap) return { fallback: true, reason: 'limit' }
    // Quoted key: SQLite row objects come from native code, and the :advanced
    // release build would rename a dotted `row.rowid` access (yielding NaN ids).
    const eids = rows.map((row) => Number(row['rowid']))
    eids.sort((a, b) => a - b)
    return { eids }
  } catch (e) {
    return { fallback: true, reason: 'error', error: String(e) }
  }
}
