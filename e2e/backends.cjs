// How to start each backend under test. Port 3110 is where the proxy expects it (TYPLE_E2E_BACKEND_URL).
const path = require('node:path')
const root = path.resolve(__dirname, '..')

module.exports = {
  go: { port: 3110, command: 'go run ./server/cmd/typle-web -addr 127.0.0.1:3110', cwd: root },
  // Rails runs on the host's Ruby (rails/.ruby-version, gems in rails/vendor/bundle) as its container does: production,
  // with the comparison's gate open. Port 3112 keeps clear of Go's 3110 and Kotlin's 3111.
  rails: {
    port: Number(process.env.TYPLE_E2E_RAILS_PORT || 3112),
    command: `env TYPLE_BACKEND_COMPARE=1 RAILS_ENV=production SECRET_KEY_BASE_DUMMY=1 TYPLE_APP_DATA=${root} bin/rails server -b 127.0.0.1 -p ${Number(process.env.TYPLE_E2E_RAILS_PORT || 3112)} -P ${path.join(root, 'rails/tmp/pids/e2e.pid')}`,
    cwd: path.join(root, 'rails'),
  },
  // Kotlin and Laravel are added by their own plans.
}
