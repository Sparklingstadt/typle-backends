// Playwright config that runs typle-r's own E2E (TYPLE_R/tests/e2e) against one backend:
//   browser -> proxy :3101 -> /api/* to the backend under test (its port in backends.cjs), everything else to `next start` (:3102).
// workers, timeout, expect and retries are the same as typle-r's playwright.config.ts.
const path = require('node:path')
const TYPLE_R = process.env.TYPLE_R
if (!TYPLE_R) throw new Error('TYPLE_R (the typle-r checkout) is required')
const { defineConfig } = require(path.join(TYPLE_R, 'node_modules/@playwright/test'))
const backends = require('./backends.cjs')

const name = process.env.TYPLE_E2E_BACKEND || 'go'
const backend = backends[name]
if (!backend) throw new Error(`unknown backend ${name}; known: ${Object.keys(backends).join(', ')}`)
if (!process.env.DATABASE_URL) throw new Error('DATABASE_URL is required')

/** Playwright takes a number of workers or a share of the cores ('50%'); the variable is a string either way. */
function e2eWorkers(value) {
  if (!value) return 6
  if (/^\d+%$/.test(value)) return value
  const count = Number(value)
  if (!Number.isInteger(count) || count < 1) throw new Error(`TYPLE_E2E_WORKERS must be a whole number or a share such as 50%, got ${value}`)
  return count
}

// typle-r's playwright.config.ts env, as it is.
const appEnv = {
  BETTER_AUTH_SECRET: 'typle-e2e-only-better-auth-secret-32-bytes',
  AUTH_URL: 'http://127.0.0.1:3101',
  COOKIE_CACHE_SECONDS: '3',
  AUTH_GITHUB_ID: 'e2e',
  AUTH_GITHUB_SECRET: 'e2e',
  DEMO_LOGIN: '1',
  CRON_SECRET: 'e2e-cron',
  // The email login and the weekly report, whose mails go to typle-r's fake Resend below. Each run counts its own mails.
  RESEND_API_KEY: 'e2e',
  TYPLE_MAIL_FROM: 'Typle <typle@example.test>',
  TYPLE_RESEND_URL: 'http://127.0.0.1:3198/emails',
  TYPLE_MAIL_CAP_SCOPE: `e2e-${Date.now()}`,
  DATABASE_URL: process.env.DATABASE_URL,
}

module.exports = defineConfig({
  globalTeardown: require.resolve('./teardown.cjs'),
  testDir: path.join(TYPLE_R, 'tests/e2e'),
  fullyParallel: true,
  workers: e2eWorkers(process.env.TYPLE_E2E_WORKERS),
  timeout: 60000,
  expect: { timeout: 15000 },
  retries: process.env.CI ? 1 : 0,
  use: { baseURL: 'http://127.0.0.1:3101', trace: 'retain-on-failure' },
  reporter: [['list']],
  webServer: [
    {
      command: 'node tests/e2e/fakeResend.cjs',
      cwd: TYPLE_R,
      url: 'http://127.0.0.1:3198/emails',
      reuseExistingServer: false,
      timeout: 10000,
    },
    {
      env: appEnv,
      command: 'node node_modules/next/dist/bin/next start -p 3102 -H 127.0.0.1',
      cwd: TYPLE_R,
      url: 'http://127.0.0.1:3102',
      reuseExistingServer: false,
      timeout: 60000,
    },
    {
      // NODE_ENV=production as `next start` runs with, so that Better Auth's rate limit counts in the backend too.
      env: { ...appEnv, NODE_ENV: 'production' },
      command: backend.command,
      cwd: backend.cwd,
      url: `http://127.0.0.1:${backend.port}/api/health`,
      reuseExistingServer: false,
      timeout: backend.startTimeout || 120000,
      // SIGTERM first (the Kotlin container is run by `exec docker run`, which forwards it), SIGKILL after 10 s.
      gracefulShutdown: { signal: 'SIGTERM', timeout: 10000 },
    },
    {
      env: { PORT: '3101', TYPLE_E2E_BACKEND_URL: `http://127.0.0.1:${backend.port}`, TYPLE_E2E_NEXT_URL: 'http://127.0.0.1:3102' },
      command: 'node e2e/proxy.cjs',
      cwd: path.resolve(__dirname, '..'),
      url: 'http://127.0.0.1:3101/api/health',
      reuseExistingServer: false,
      timeout: 30000,
    },
  ],
})
