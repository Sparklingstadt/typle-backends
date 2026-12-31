#!/bin/sh
# Copies, from a typle-r checkout, the files the backends' tests and builds read in place (README.md, "typle-r からの写し"):
# the database migrations, the shared fixtures, the official word lists, the texts of the mails (with the units they name
# times in, and the base language's device name), the records API's definition and the rollback script. They keep typle-r's relative paths, so nothing here needs to know that they are copies.
set -eu
src=${1:?usage: scripts/sync-from-typle-r.sh <typle-r checkout>}
root=$(cd "$(dirname "$0")/.." && pwd)

rm -rf "$root/tests/fixtures" "$root/src/lib/packs" "$root/src/messages" "$root/db/migrations" "$root/server/internal/mail/messages"
mkdir -p "$root/db" "$root/tests" "$root/src/lib/packs/commands" "$root/docs/api" "$root/server/internal/mail/messages"
cp -R "$src/tests/fixtures" "$root/tests/"
# The migrations make the tables the Go tests run against (scripts/migrate-test-db.sh).
cp -R "$src/db/migrations" "$root/db/"
cp "$src/src/lib/packs/samples.json" "$src/src/lib/packs/countries.json" "$root/src/lib/packs/"
cp "$src"/src/lib/packs/commands/*.json "$root/src/lib/packs/commands/"
for messages in "$src"/src/messages/*/; do
  locale=$(basename "$messages")
  mkdir -p "$root/src/messages/$locale"
  cp "$messages/format.json" "$messages/mail.json" "$messages/weeklyReport.json" "$root/src/messages/$locale/"
done
cp "$src/docs/api/workspace-records.openapi.json" "$root/docs/api/"
cp "$src/scripts/records-rollback.sql" "$root/scripts/"
# Go embeds its own copies of the texts of the mails and of the official word lists.
cp -R "$root"/src/messages/. "$root/server/internal/mail/messages/"
cp "$root"/src/lib/packs/samples.json "$root"/src/lib/packs/countries.json "$root/server/internal/workspace/packs/"
cp "$root"/src/lib/packs/commands/*.json "$root/server/internal/workspace/packs/commands/"

# The version of the next Release (scripts/release.sh).
version=$(sed -n 's/^  "version": "\(.*\)",$/v\1/p' "$src/package.json")
echo "$version" > "$root/TYPLE_VERSION"

echo "Copied from typle-r $version ($(git -C "$src" rev-parse HEAD)). Name this commit in .github/workflows/ci.yml (three times) and README.md, and run the tests."
