// Playwright's globalTeardown: a backend that lives outside the webServer's process tree (the Kotlin container) is
// stopped here, because Playwright ends the webServer command with SIGKILL and `docker run` cannot clean up after that.
const { execSync } = require('node:child_process')
const backends = require('./backends.cjs')

module.exports = async () => {
  const backend = backends[process.env.TYPLE_E2E_BACKEND || 'go']
  if (backend && backend.stop) execSync(backend.stop, { cwd: backend.cwd, stdio: 'ignore' })
}
