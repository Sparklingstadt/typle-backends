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

# AUTH_SID_ISSUER (the fake Sparklingstadt ID, http://127.0.0.1:3197) is the host's loopback, and the browser and Next.js
# use the same URL, so it is passed as it is. Docker Desktop's VM cannot share the host's loopback (--network host is the
# VM's), so inside the container a forwarder (e2e/Forward.java) listens on 127.0.0.1:<its port> and passes each
# connection to host.docker.internal:<its port>: the backend fetches the issuer's discovery, token, key set and user info
# at the very URLs the ID server names. It is compiled with the JDK of the build image (the runtime image has only a JRE)
# into the volume typle-e2e-forward, and started before the backend under the container's init.
start=/app/bin/typle-kotlin
sid_port=$(printf '%s' "${AUTH_SID_ISSUER:-}" | sed -E -n 's#^http://(127\.0\.0\.1|localhost):([0-9]+)(/.*)?$#\2#p')
forward=
if [ -n "$sid_port" ]; then
  docker run --rm -v "$root/e2e/Forward.java:/src/Forward.java:ro" -v typle-e2e-forward:/out gradle:8.14-jdk21 \
    javac -d /out /src/Forward.java
  forward="-v typle-e2e-forward:/forward:ro"
  start="java -Xmx32m -cp /forward Forward $sid_port host.docker.internal $sid_port & exec $start"
fi

# shellcheck disable=SC2086 # $forward is either empty or two words.
exec docker run --rm --init --name "$name" -p "127.0.0.1:${TYPLE_E2E_KOTLIN_PORT:-3111}:8080" $forward \
  -e TYPLE_BACKEND_COMPARE=1 -e NODE_ENV \
  -e BETTER_AUTH_SECRET -e AUTH_URL -e COOKIE_CACHE_SECONDS -e AUTH_GITHUB_ID -e AUTH_GITHUB_SECRET \
  -e AUTH_SID_ISSUER -e AUTH_SID_ID -e AUTH_SID_SECRET -e DEMO_LOGIN -e CRON_SECRET \
  -e "DATABASE_URL=$db" --entrypoint sh typle-kotlin-e2e -c "$start"
