// How to start each backend under test. Each row's port is what the proxy gets as TYPLE_E2E_BACKEND_URL (playwright.config.cjs).
const path = require('node:path')
const root = path.resolve(__dirname, '..')

module.exports = {
  go: { port: 3110, command: 'go run ./server/cmd/typle-web -addr 127.0.0.1:3110', cwd: root },
  // Kotlin has no JDK on the host: kotlin.sh builds kotlin/Dockerfile and runs it as the container typle-e2e-kotlin.
  kotlin: { port: Number(process.env.TYPLE_E2E_KOTLIN_PORT || 3111), command: 'e2e/kotlin.sh', cwd: root, startTimeout: 600000, stop: 'docker rm -f typle-e2e-kotlin' },
  // Rails and Laravel are added by their own plans.
}
