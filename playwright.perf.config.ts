import { PlaywrightTestConfig } from '@playwright/test'

// BENCH-04: real Electron performance suite. Kept separate from
// playwright.config.ts so `yarn e2e-test` never runs these heavy benchmarks.
// Run with `yarn bench:e2e` (see e2e-tests/perf/perf.spec.ts for env vars).
const config: PlaywrightTestConfig = {
  testDir: './e2e-tests/perf',
  workers: 1,
  retries: 0,
  // 50k/100k vaults take minutes to index on a cold start.
  timeout: Number(process.env.BENCH_TIMEOUT_MS) || 5 * 60 * 1000,
  reporter: 'list',
  use: {
    screenshot: 'only-on-failure',
  },
}

export default config
