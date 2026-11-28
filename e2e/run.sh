#!/bin/sh
# Runs typle-r's E2E against one backend behind the proxy (see e2e/README.md).
# Usage: DATABASE_URL=... e2e/run.sh <backend> <typle-r checkout> [playwright args...]
set -eu
backend=${1:?usage: e2e/run.sh <backend> <typle-r> [playwright args]}
typle_r=${2:-${TYPLE_R:-}}
[ -n "$typle_r" ] || { echo "typle-r checkout is required" >&2; exit 2; }
typle_r=$(cd "$typle_r" && pwd)
: "${DATABASE_URL:?DATABASE_URL is required}"
here=$(cd "$(dirname "$0")" && pwd)
shift 2 || shift $#

# next.config.mjs puts a production build in .next-production (.next on Vercel).
if [ ! -f "$typle_r/.next-production/BUILD_ID" ] && [ ! -f "$typle_r/.next/BUILD_ID" ]; then
  (cd "$typle_r" && npm run build)
fi

export TYPLE_R="$typle_r" TYPLE_E2E_BACKEND="$backend" DATABASE_URL
# typle-r's specs read files relative to their own checkout (package.json), so run from there.
cd "$typle_r"
exec node node_modules/@playwright/test/cli.js test --config "$here/playwright.config.cjs" "$@"
