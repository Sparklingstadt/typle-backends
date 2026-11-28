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
docker build -q -f kotlin/Dockerfile -t typle-kotlin-e2e . >/dev/null
docker rm -f "$name" >/dev/null 2>&1 || true
# The container reaches the host's PostgreSQL as host.docker.internal.
db=$(printf '%s' "${DATABASE_URL:?DATABASE_URL is required}" | sed -e 's#@127\.0\.0\.1#@host.docker.internal#' -e 's#@localhost#@host.docker.internal#')
# AUTH_SID_ISSUER (the fake Sparklingstadt ID on the host's 127.0.0.1:3197) is passed as is: from the container it is not
# reachable yet. The task that adds the Sparklingstadt ID login has to solve that (--add-host / a different issuer URL).
exec docker run --rm --init --name "$name" -p "127.0.0.1:${TYPLE_E2E_KOTLIN_PORT:-3111}:8080" \
  -e TYPLE_BACKEND_COMPARE=1 -e NODE_ENV \
  -e BETTER_AUTH_SECRET -e AUTH_URL -e COOKIE_CACHE_SECONDS -e AUTH_GITHUB_ID -e AUTH_GITHUB_SECRET \
  -e AUTH_SID_ISSUER -e AUTH_SID_ID -e AUTH_SID_SECRET -e DEMO_LOGIN -e CRON_SECRET \
  -e "DATABASE_URL=$db" typle-kotlin-e2e
