# AGENTS.md — `logseq-og` Fork

Guidance for AI coding agents working in this forked `logseq-og` repository (`origin` → `robbiep/logseq-og`, default branch `logseq-og-fast`).

---

## 1. Fork Mission & Non-Negotiable Invariants

This fork is an **in-place performance and scaling refactor** of Logseq OG (Markdown/Org-first PKMS) targeting **10k–100k pages** without crashing and with low interactive latency.

Every change MUST preserve these invariants:
1. **Markdown/Org files on disk are the ONLY source of truth.** Any index or cache (SQLite, `.transit`, etc.) must be strictly derived, rebuildable, and stored *outside* the user's vault. Never adopt Logseq DB's SQLite-as-source-of-truth model.
2. **Zero Marketplace plugin regressions.** Preserve:
   - OG's DataScript schema attributes (`:block/name`, `:block/original-name`, `:block/page`, `:block/parent`, `:block/left`, `:block/content`, `:block/refs`, `:block/path-refs`, `:block/properties`, `:block/marker`, `:block/priority`, `:block/scheduled`, `:block/deadline`, `:block/journal?`, `:block/journal-day`, `:block/uuid`, `:block/tags`, `:block/alias`, `:block/_refs`, `:file/path`) and numeric `:db/id` compatibility.
   - Full-graph visibility for `logseq.DB.datascriptQuery` and `logseq.DB.q`.
   - `logseq.DB.onChanged` payload shape (`{blocks, txData: [[e, unnamespacedAttr, v, tx, added]], txMeta}`).
   - Same-origin `lsp://logseq.com` policy for `effect: true` plugins, `logseq.Experiments` (`top.React`), and `App.getStateFromStore`.
3. **Zero theme / DOM selector regressions.** Preserve core outliner DOM structure, classes, attributes, and CSS variables on mounted blocks (`.ls-block`, `.block-content`, `[blockid]`, `[data-refs-self]`, `#main-content-container`, `#left-sidebar`, `#right-sidebar`, `--ls-*`). Any block virtualization must keep mounted block markup identical.
4. **Schema changes require a cache migration.** When modifying `deps/db/src/logseq/db/schema.cljs` (including adding/removing `:db/index true`), bump `db-schema/version` and add a `do-migration` method in `src/main/frontend/db/migrate.cljs` (e.g., via `d/with-schema`) so existing `.transit` caches upgrade automatically on startup.
5. **Respect Electron 43 / V8 hard limits:**
   - Stock Electron 43.8.13 hard-clamps V8 JS heap to **4 GiB shared per OS process** (~3.5–3.9 GiB usable). Raising `--max-old-space-size` past 4 GiB is silently clamped; Web Workers and Node `worker_threads` share their parent process's 4 GiB cage. Only a separate OS process (`utilityProcess` / child process) or off-heap native memory (`better-sqlite3` / `node:sqlite` / `ArrayBuffer` / WASM) escapes it.
   - Never use `ipcRenderer.sendSync` for high-frequency DB/storage reads or `Atomics.wait` on the renderer main thread (`TypeError` by spec).

---

## 2. Worktree Workflow (Mandatory)

Default branch is `logseq-og-fast`, always branch from there. Never develop directly on `master` or `logseq-og-fast` in the main checkout. Always isolate each task in a git worktree under `.worktrees/<slug>` (gitignored).

### Creating a Worktree
Use branch prefixes `perf/<slug>`, `fix/<slug>`, `feat/<slug>`, or `chore/<slug>`:
```bash
git worktree add -b perf/<slug> .worktrees/<slug> logseq-og-fast
cd .worktrees/<slug>
```

### Bootstrapping JS Dependencies (`node_modules`)
Symlink `node_modules` (and gitignored build artifacts if running Electron) from the main checkout by default (fast, avoids duplicating multi-GB Electron/native builds):
```bash
# Run from inside .worktrees/<slug>
ln -s ../../node_modules ./node_modules
[ -d ../../static/node_modules ] && mkdir -p static && ln -s ../../../static/node_modules ./static/node_modules
[ -d ../../tldraw/node_modules ] && ln -s ../../../tldraw/node_modules ./tldraw/node_modules
[ -d ../../packages/amplify/node_modules ] && ln -s ../../../../packages/amplify/node_modules ./packages/amplify/node_modules
[ -d ../../packages/amplify/dist ] && ln -s ../../../../packages/amplify/dist ./packages/amplify/dist
[ -f ../../src/main/frontend/tldraw-logseq.js ] && ln -s ../../../../../src/main/frontend/tldraw-logseq.js ./src/main/frontend/tldraw-logseq.js
```
- **Only run a local `yarn install` inside the worktree if your task modifies `package.json`, `yarn.lock`, or native addons** (remove the symlink first so you do not mutate the main checkout's `node_modules`).
- Clojure/CLJS dependencies resolve from the shared `~/.m2` and `~/.gitlibs` caches automatically — no symlinking needed.
- Note: `static/node_modules/electron/dist` must exist (or symlink to `../../../node_modules/electron/dist`) for `electron-deeplink` to launch Electron in dev mode.

### Parallel Worktree Gotchas
- **Scope all commands to your worktree directory** (`cd .worktrees/<slug>`). Do not run `clj-kondo`, `gulp`, or grep from the main repo root over `.worktrees/`.
- **`yarn test` is parallel-safe** across worktrees (each compiles its own `static/tests.js` and runs via Node).
- **`shadow-cljs watch` collides on fixed ports** (`nrepl: 8701`, `dev-http: 3001`, shadow UI `9630` in `shadow-cljs.edn`). Do not run multiple `watch` servers concurrently unless overriding ports via `--config-merge`.
- Never delete a worktree that has uncommitted changes, and never remove a worktree unless explicitly requested.

---

## 3. Codebase Map

| Path | Role |
|---|---|
| `deps/db/src/logseq/db/` | DataScript schema (`schema.cljs`), Datalog query rules (`rules.cljc`), defaults (`default.cljs`). |
| `deps/graph-parser/` | Markdown/Org parser (`mldoc` wrapper, `extract.cljc`, `block.cljs`, `graph_parser.cljs`). |
| `deps/common/` | Shared CLJS/nbb utilities (path, graph file filtering, config). |
| `deps/publishing/` | Static HTML publishing (`datascript.transit` export). |
| `src/main/frontend/db/` | DataScript connection (`conn.cljs`), queries (`model.cljs`, `query_dsl.cljs`, `query_custom.cljs`, `query_react.cljs`), reactivity (`react.cljs`), cache persistence (`persist.cljs`, `utils.cljs`), migrations (`migrate.cljs`). |
| `src/main/frontend/handler/` | Graph loading/indexing (`repo.cljs`, `web/nfs.cljs`), editor (`editor.cljs`), Graph View (`graph.cljs`), pages/events. |
| `src/main/frontend/modules/outliner/` | Outliner transactions (`datascript.cljc`, `pipeline.cljs`), block tree & file writes (`file.cljs`, `tree.cljs`). |
| `src/main/frontend/components/` | Rum/React UI components (`block.cljs`, `page.cljs`, `journals.cljs`). |
| `src/main/logseq/api.cljs` & `libs/` | Plugin RPC host API (`@logseq/libs`). |
| `src/electron/electron/` | Electron 43 main process (`core.cljs`, `window.cljs`, `handler.cljs`, `search.cljs` w/ `better-sqlite3` FTS5). |
| `resources/js/preload.js` | Electron `contextBridge` preload script (`sandbox: false`, `contextIsolation: true`). |
| `src/test/` & `test/electron-js/` | CLJS unit tests (Node runner) and Electron JS tests (`node --test`). |

---

## 4. Build, Test, Lint & Benchmark Commands

Run these from inside your active `.worktrees/<slug>` directory. **Set `JAVA_HOME` first** if Clojure fails to locate Java in a non-login shell:
```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk
```

| Check | Command | When Required |
|---|---|---|
| **Core unit tests (CLJS + Electron JS)** | `yarn test` | **Always** before completing a task |
| **CLJS static analysis (`clj-kondo`)** | `yarn cljs:lint` | **Always** before completing a task |
| **`deps/graph-parser` tests** | `(cd deps/graph-parser && clojure -M:test)` | Whenever `deps/graph-parser/` or `deps/db/` changes |
| **`deps/common` tests** | `(cd deps/common && clojure -M:test)` | Whenever `deps/common/` changes |
| **CSS lint** | `yarn style:lint` | Whenever `.css` files change |
| **Headless Node benchmarks** | `yarn bench:build && yarn bench:run --profile 5k --out tmp/head-5k.json` | Whenever a `perf/*` story changes queries, reactivity, indexing, or DB code |
| **Benchmark regression diff** | `yarn bench:compare docs/perf/baselines/00-initial-node-5k.json tmp/head-5k.json --fail-on-regression 15` | Alongside headless Node benchmarks |
| **Electron E2E perf suite** | `BENCH_PROFILE=5k BENCH_TIMEOUT_MS=600000 BENCH_OUT_JSON=tmp/e2e-head-5k.json yarn bench:e2e` | For Phase 1–2 storage, Electron/IPC, or UI virtualization stories (or when requested) |
| **Playwright E2E** | `yarn e2e-test` | Only for UI/routing/Electron changes or when requested |

### Benchmark Fixture & Baseline Storage Policy
- **Shared fixtures (read-only):** Synthetic vaults live outside git in `~/.cache/logseq-og-bench/` (generated once via `node scripts/gen-bench-graph.mjs --profile <1k|5k|10k|50k|100k|adversarial>`). Never commit generated vaults or mutate them.
- **Per-story runs:** Write per-story results to `tmp/head-5k.json` (gitignored), compare against the latest baseline in `docs/perf/baselines/` (e.g., `00-initial-node-5k.json`), and **paste the `yarn bench:compare` Markdown table into your handoff summary / PR description**. Do **not** commit `tmp/*.json` or update `docs/perf/baselines/` on individual story branches (avoids merge conflicts across parallel worktrees).
- **Milestone baselines:** Only commit new `docs/perf/baselines/<NN>-<milestone>-<runner>-<profile>.json` snapshots on `logseq-og-fast` when explicitly asked after a wave/milestone merges.

### ClojureScript / DataScript Pitfalls to Watch
- DataScript's `d/q` evaluates `:where` clauses **strictly left-to-right** (no cost-based planner). Always place selective unique/indexed lookups (`:block/name`, `:block/uuid`, `:file/path`, `:avet` ref joins) *before* broad scans.
- Only add `:db/index true` to **sparse** attributes; never index dense attributes like `:block/content` or `:block/properties` in `:avet`.
- Avoid `O(N^2)` linear scans (`some`/`filter` inside loops over pages/blocks/files) and lazy `concat` chains inside tight loops (prefer `into` / transients).
- Do not store raw JS objects or `cljs-bean` views in DataScript datoms — they break `datascript-transit` serialization.

---

## 5. Git, Commit & Handoff Policy

- **Branching:** Always work on your worktree branch (`perf/*`, `fix/*`, `feat/*`, `chore/*`). **Never commit or push directly to `master` or `logseq-og-fast`.**
- **Commits:** Use **Conventional Commits** (`perf: ...`, `fix: ...`, `feat: ...`, `test: ...`, `chore: ...`). Keep commits small, focused, and passing all required checks.
- **Push / PR / Cleanup:** Commit your verified changes locally on the worktree branch and **stop**. Do **not** `git push`, open a PR, merge to `master` or `logseq-og-fast`, or `git worktree remove` unless the user explicitly asks you to. Open PRs against `logseq-og-fast`
- **Handoff summary:** Report the worktree path, branch name, commit SHA(s), exact commands run with pass/fail results, the `yarn bench:compare` Markdown delta table (for `perf/*` stories), and any remaining follow-ups or risks.
- **Communication:** Always create session names and branch/worktree names prefixed with the story's task ID