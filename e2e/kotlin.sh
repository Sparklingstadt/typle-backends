#!/bin/sh
# Starts the Kotlin backend in Docker for the E2E (there is no JDK on the host): builds kotlin/Dockerfile, then runs it
# in the foreground as typle-e2e-kotlin on 127.0.0.1:$TYPLE_E2E_KOTLIN_PORT (default 3111). The env is what playwright.config.cjs gives the backend.
# Playwright ends the webServer command with SIGTERM (gracefulShutdown in playwright.config.cjs); exec lets docker run
# forward it and --rm remove the container. `e2e/kotlin.sh stop` removes the container for whoever cannot rely on that
# (globalTeardown, the EXIT trap of run.sh).
set -eu
name=typle-e2e-kotlin
if [ "${1:-}" = stop ]; then docker rm -f "$name" >/dev/null 2>&1 || true; exit 0; fi
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
port=${TYPLE_E2E_KOTLIN_PORT:-3111}
docker build -q -f kotlin/Dockerfile -t typle-kotlin-e2e . >/dev/null
docker rm -f "$name" >/dev/null 2>&1 || true
: "${DATABASE_URL:?DATABASE_URL is required}"

# The backend must reach the host's PostgreSQL.
if [ "$(uname -s)" = Linux ] && ! docker info --format '{{.OperatingSystem}}' 2>/dev/null | grep -q 'Docker Desktop'; then
  # Docker on Linux itself (GitHub's runners): the container shares the host's network, so 127.0.0.1 is the host's
  # loopback for the database, and the backend listens on $port directly.
  network="--network host -e PORT=$port"
  db=$DATABASE_URL
  resend=${TYPLE_RESEND_URL:-}
else
  # Docker Desktop: its VM cannot share the host's loopback (--network host is the VM's), so the container gets its own
  # network with the backend's 8080 published on 127.0.0.1:$port, and reaches the host as host.docker.internal
  # (--add-host defines the name where Docker does not, and changes nothing where it does). The database's URL is turned
  # to that name.
  network="-p 127.0.0.1:$port:8080 --add-host=host.docker.internal:host-gateway"
  db=$(printf '%s' "$DATABASE_URL" | sed -e 's#@127\.0\.0\.1#@host.docker.internal#' -e 's#@localhost#@host.docker.internal#')
  # The fake Resend is on the host too.
  resend=$(printf '%s' "${TYPLE_RESEND_URL:-}" | sed -e 's#//127\.0\.0\.1#//host.docker.internal#')
  # host.docker.internal is not this machine to the backend, which verifies TLS on such a host unless the URL says
  # otherwise (kotlin/README.md, "DB の接続"); the host's database has none, as it had none on 127.0.0.1.
  case "$db" in
    "$DATABASE_URL" | *sslmode=*) ;;
    *\?*) db="$db&sslmode=disable" ;;
    *) db="$db?sslmode=disable" ;;
  esac
fi

# shellcheck disable=SC2086 # $network is a list of words.
exec docker run --rm --init --name "$name" $network \
  -e TYPLE_BACKEND_COMPARE=1 -e NODE_ENV \
  -e BETTER_AUTH_SECRET -e AUTH_URL -e COOKIE_CACHE_SECONDS -e AUTH_GITHUB_ID -e AUTH_GITHUB_SECRET \
  -e DEMO_LOGIN -e CRON_SECRET \
  -e RESEND_API_KEY -e TYPLE_MAIL_FROM -e "TYPLE_RESEND_URL=$resend" -e TYPLE_MAIL_CAP_SCOPE \
  -e "DATABASE_URL=$db" typle-kotlin-e2e
