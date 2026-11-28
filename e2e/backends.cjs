// How to start each backend under test. Port 3110 is where the proxy expects it (TYPLE_E2E_BACKEND_URL).
const path = require('node:path')
const root = path.resolve(__dirname, '..')

module.exports = {
  go: { port: 3110, command: 'go run ./server/cmd/typle-web -addr 127.0.0.1:3110', cwd: root },
  // Kotlin, Rails and Laravel are added by their own plans.
}
