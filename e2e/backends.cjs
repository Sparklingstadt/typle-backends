// How to start each backend under test. Each row's port is what the proxy gets as TYPLE_E2E_BACKEND_URL (playwright.config.cjs).
const path = require('node:path')
const root = path.resolve(__dirname, '..')

module.exports = {
  go: { port: 3110, command: 'go run ./server/cmd/typle-web -addr 127.0.0.1:3110', cwd: root },
  // Kotlin has no JDK on the host: kotlin.sh builds kotlin/Dockerfile and runs it as a container; `stop` removes it.
  kotlin: { port: Number(process.env.TYPLE_E2E_KOTLIN_PORT || 3111), command: 'e2e/kotlin.sh', cwd: root, startTimeout: 600000, stop: 'e2e/kotlin.sh stop' },
  // Rails runs on the host's Ruby (rails/.ruby-version, gems in rails/vendor/bundle) as its container does: production,
  // with the comparison's gate open. Port 3112 keeps clear of Go's 3110 and Kotlin's 3111.
  rails: {
    port: Number(process.env.TYPLE_E2E_RAILS_PORT || 3112),
    command: `env TYPLE_BACKEND_COMPARE=1 RAILS_ENV=production SECRET_KEY_BASE_DUMMY=1 TYPLE_APP_DATA=${root} bin/rails server -b 127.0.0.1 -p ${Number(process.env.TYPLE_E2E_RAILS_PORT || 3112)} -P ${path.join(root, 'rails/tmp/pids/e2e.pid')}`,
    cwd: path.join(root, 'rails'),
  },
  // Laravel is added by its own plan.
}
