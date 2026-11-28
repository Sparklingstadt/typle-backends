// Stops a backend that lives outside the webServer's process tree (the Kotlin container) with the row's `stop` command.
// Used as Playwright's globalTeardown and by the EXIT trap of run.sh (globalTeardown does not run when a webServer fails
// to start, and the container is the thing most likely to be left holding its port then).
const { execSync } = require('node:child_process')
const backends = require('./backends.cjs')

module.exports = async () => {
  const backend = backends[process.env.TYPLE_E2E_BACKEND || 'go']
  if (!backend || !backend.stop) return
  try {
    execSync(backend.stop, { cwd: backend.cwd, stdio: 'ignore' })
  } catch (error) {
    console.warn(`could not stop the backend (${backend.stop}): ${error.message}`)
  }
}
